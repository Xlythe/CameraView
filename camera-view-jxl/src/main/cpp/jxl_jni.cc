// JPEG XL for CameraView: libjxl's decoder behind the JNI methods of JxlCodec.
//
// A picture is decoded straight into a locked Bitmap, one row at a time as libjxl finishes it,
// upright, in the colour space and pixel format JxlCodec chose, with its alpha premultiplied as
// Android draws it. A sample size above 1 keeps every nth pixel of every nth row, so a picture
// decoded smaller never needs the memory of its full size.
//
// A tile of a DNG's linear raw is developed the same way: decoded as floats in the codestream's
// own colour encoding, which for raw data is only a label, and developed pixel by pixel into an
// sRGB bitmap by the recipe JxlCodec passes in.

#include <android/bitmap.h>
#include <android/log.h>
#include <brotli/decode.h>
#include <jni.h>
#include <jxl/cms.h>
#include <jxl/decode.h>
#include <jxl/decode_cxx.h>
#include <jxl/resizable_parallel_runner.h>
#include <jxl/resizable_parallel_runner_cxx.h>

#include <cmath>
#include <cstdint>
#include <cstring>
#include <utility>
#include <vector>

namespace {

constexpr const char* kTag = "CameraViewJxl";

// How the pixels are written, as JxlCodec names them.
constexpr int kTargetSrgb8 = 0;
constexpr int kTargetDisplayP3_8 = 1;
constexpr int kTargetLinearF16 = 2;
constexpr int kTargetPq1010102 = 3;
constexpr int kTargetHlg1010102 = 4;

// What nativeInfo says of a picture, as JxlCodec reads it.
constexpr int kFlagAlpha = 1;
constexpr int kFlagPq = 2;
constexpr int kFlagHlg = 4;
constexpr int kFlagHighPrecision = 8;
constexpr int kFlagWideGamut = 16;
constexpr int kFlagAnimated = 32;

// The peak brightness, in nits, an HDR picture is tone mapped to for an SDR bitmap.
constexpr float kSdrPeakNits = 255.f;

// A Java byte array's contents, held for as long as this is.
class ByteArray {
 public:
  ByteArray(JNIEnv* env, jbyteArray array)
      : env_(env), array_(array),
        bytes_(env->GetByteArrayElements(array, nullptr)),
        size_(static_cast<size_t>(env->GetArrayLength(array))) {}
  ~ByteArray() {
    if (bytes_ != nullptr) env_->ReleaseByteArrayElements(array_, bytes_, JNI_ABORT);
  }
  ByteArray(const ByteArray&) = delete;
  ByteArray& operator=(const ByteArray&) = delete;

  const uint8_t* data() const { return reinterpret_cast<const uint8_t*>(bytes_); }
  size_t size() const { return size_; }
  bool ok() const { return bytes_ != nullptr; }

 private:
  JNIEnv* env_;
  jbyteArray array_;
  jbyte* bytes_;
  size_t size_;
};

// A bitmap's pixels, locked for as long as this is.
class LockedBitmap {
 public:
  LockedBitmap(JNIEnv* env, jobject bitmap) : env_(env), bitmap_(bitmap) {
    if (AndroidBitmap_getInfo(env, bitmap, &info_) == ANDROID_BITMAP_RESULT_SUCCESS &&
        AndroidBitmap_lockPixels(env, bitmap, &pixels_) == ANDROID_BITMAP_RESULT_SUCCESS) {
      locked_ = true;
    }
  }
  ~LockedBitmap() {
    if (locked_) AndroidBitmap_unlockPixels(env_, bitmap_);
  }
  LockedBitmap(const LockedBitmap&) = delete;
  LockedBitmap& operator=(const LockedBitmap&) = delete;

  bool ok() const { return locked_; }
  const AndroidBitmapInfo& info() const { return info_; }
  uint8_t* pixels() const { return static_cast<uint8_t*>(pixels_); }

 private:
  JNIEnv* env_;
  jobject bitmap_;
  AndroidBitmapInfo info_{};
  void* pixels_ = nullptr;
  bool locked_ = false;
};

// Where decoded rows go, for the callback libjxl calls from its threads with rows of its own.
struct Output {
  uint8_t* pixels;
  size_t stride;
  size_t width;
  size_t height;
  size_t sample;
  int target;
  bool alpha;
};

// A float as a half float, as an RGBA_F16 bitmap holds it: rounded to the nearest, and held
// to the largest finite half beyond that, since a linear HDR value may be large.
uint16_t ToHalf(float value) {
  uint32_t bits;
  std::memcpy(&bits, &value, sizeof(bits));
  uint16_t sign = static_cast<uint16_t>((bits >> 16) & 0x8000);
  float magnitude = std::fabs(value);
  if (!(magnitude == magnitude)) return sign | 0x7E00;  // NaN
  if (magnitude >= 65504.f) return sign | 0x7BFF;
  if (magnitude < 6.103515625e-05f) {
    // Subnormal: in units of 2^-24.
    return sign | static_cast<uint16_t>(std::lrint(magnitude * 16777216.f));
  }
  std::memcpy(&bits, &magnitude, sizeof(bits));
  uint32_t exponent = ((bits >> 23) & 0xFF) - 127 + 15;
  uint32_t mantissa = bits & 0x7FFFFF;
  uint32_t half = (exponent << 10) | (mantissa >> 13);
  // Round to nearest, ties to even; a carry into the exponent is still correct.
  uint32_t rest = mantissa & 0x1FFF;
  if (rest > 0x1000 || (rest == 0x1000 && (half & 1))) half++;
  return sign | static_cast<uint16_t>(half);
}

uint8_t Premultiply8(uint8_t value, uint8_t alpha) {
  return static_cast<uint8_t>((value * alpha + 127) / 255);
}

uint32_t To10(uint16_t value, uint32_t alpha) {
  uint32_t premultiplied = (static_cast<uint32_t>(value) * alpha + 32767) / 65535;
  return (premultiplied * 1023 + 32767) / 65535;
}

void OnPixels(void* opaque, size_t x, size_t y, size_t count, const void* pixels) {
  const Output& out = *static_cast<const Output*>(opaque);
  if (y % out.sample != 0) return;
  size_t row = y / out.sample;
  if (row >= out.height) return;
  uint8_t* destination = out.pixels + row * out.stride;
  for (size_t column = (x + out.sample - 1) / out.sample;
       column < out.width && column * out.sample < x + count; column++) {
    size_t i = column * out.sample - x;
    switch (out.target) {
      case kTargetSrgb8:
      case kTargetDisplayP3_8: {
        const uint8_t* in = static_cast<const uint8_t*>(pixels) + i * 4;
        uint8_t* pixel = destination + column * 4;
        uint8_t alpha = out.alpha ? in[3] : 255;
        pixel[0] = Premultiply8(in[0], alpha);
        pixel[1] = Premultiply8(in[1], alpha);
        pixel[2] = Premultiply8(in[2], alpha);
        pixel[3] = alpha;
        break;
      }
      case kTargetLinearF16: {
        const float* in = static_cast<const float*>(pixels) + i * 4;
        uint16_t* pixel = reinterpret_cast<uint16_t*>(destination + column * 8);
        float alpha = out.alpha ? in[3] : 1.f;
        pixel[0] = ToHalf(in[0] * alpha);
        pixel[1] = ToHalf(in[1] * alpha);
        pixel[2] = ToHalf(in[2] * alpha);
        pixel[3] = ToHalf(alpha);
        break;
      }
      default: {
        const uint16_t* in = static_cast<const uint16_t*>(pixels) + i * 4;
        uint32_t alpha = out.alpha ? in[3] : 65535;
        uint32_t packed = To10(in[0], alpha) | To10(in[1], alpha) << 10 |
                          To10(in[2], alpha) << 20 | ((alpha * 3 + 32767) / 65535) << 30;
        std::memcpy(destination + column * 4, &packed, 4);
        break;
      }
    }
  }
}

// The colour encoding a target is written in.
JxlColorEncoding EncodingFor(int target, bool gray) {
  // sRGB, or grey with sRGB's curve, which every target starts from.
  JxlColorEncoding encoding{};
  encoding.color_space = gray ? JXL_COLOR_SPACE_GRAY : JXL_COLOR_SPACE_RGB;
  encoding.white_point = JXL_WHITE_POINT_D65;
  encoding.primaries = JXL_PRIMARIES_SRGB;
  encoding.transfer_function = JXL_TRANSFER_FUNCTION_SRGB;
  encoding.rendering_intent = JXL_RENDERING_INTENT_RELATIVE;
  switch (target) {
    case kTargetLinearF16:
      encoding.transfer_function = JXL_TRANSFER_FUNCTION_LINEAR;
      break;
    case kTargetDisplayP3_8:
      if (!gray) encoding.primaries = JXL_PRIMARIES_P3;
      break;
    case kTargetPq1010102:
      encoding.primaries = JXL_PRIMARIES_2100;
      encoding.transfer_function = JXL_TRANSFER_FUNCTION_PQ;
      break;
    case kTargetHlg1010102:
      encoding.primaries = JXL_PRIMARIES_2100;
      encoding.transfer_function = JXL_TRANSFER_FUNCTION_HLG;
      break;
    default:
      break;
  }
  return encoding;
}

JxlPixelFormat FormatFor(int target) {
  switch (target) {
    case kTargetLinearF16:
      return {4, JXL_TYPE_FLOAT, JXL_NATIVE_ENDIAN, 0};
    case kTargetPq1010102:
    case kTargetHlg1010102:
      return {4, JXL_TYPE_UINT16, JXL_NATIVE_ENDIAN, 0};
    default:
      return {4, JXL_TYPE_UINT8, JXL_NATIVE_ENDIAN, 0};
  }
}

int AndroidFormatFor(int target) {
  switch (target) {
    case kTargetLinearF16:
      return ANDROID_BITMAP_FORMAT_RGBA_F16;
    case kTargetPq1010102:
    case kTargetHlg1010102:
      return ANDROID_BITMAP_FORMAT_RGBA_1010102;
    default:
      return ANDROID_BITMAP_FORMAT_RGBA_8888;
  }
}

// The flags its original colour encoding gives a picture.
int ColorFlags(JxlDecoder* decoder) {
  JxlColorEncoding encoding;
  if (JxlDecoderGetColorAsEncodedProfile(decoder, JXL_COLOR_PROFILE_TARGET_ORIGINAL,
                                         &encoding) != JXL_DEC_SUCCESS) {
    // Described by an ICC profile alone: kept as wide as Android can show, in case it is.
    return kFlagWideGamut;
  }
  int flags = 0;
  if (encoding.transfer_function == JXL_TRANSFER_FUNCTION_PQ) flags |= kFlagPq;
  if (encoding.transfer_function == JXL_TRANSFER_FUNCTION_HLG) flags |= kFlagHlg;
  if (encoding.color_space == JXL_COLOR_SPACE_RGB &&
      (encoding.primaries != JXL_PRIMARIES_SRGB || encoding.white_point != JXL_WHITE_POINT_D65)) {
    flags |= kFlagWideGamut;
  }
  return flags;
}

// Where each part of a development recipe starts, as JxlCodec lays it out.
constexpr size_t kRecipeScale = 0;
constexpr size_t kRecipeOffset = 3;
constexpr size_t kRecipePolynomials = 6;
constexpr size_t kPolynomialTerms = 9;
constexpr size_t kRecipeMatrix = kRecipePolynomials + 3 * kPolynomialTerms;
constexpr size_t kRecipeTone = kRecipeMatrix + 9;

float Clamp01(float value) {
  return value < 0.f ? 0.f : value > 1.f ? 1.f : value;
}

// Where developed rows go, and the recipe's numbers, for the callback libjxl calls from its
// threads.
struct Development {
  uint8_t* pixels;
  size_t stride;
  size_t width;
  size_t height;
  size_t sample;
  const float* recipe;
  size_t toneSize;
};

// Develops one pixel of linear raw samples: each plane through its black and white levels and
// its MapPolynomial, the three through the colour matrix, and each colour through the tone
// table, which ends in sRGB's encoding.
void DevelopPixel(const Development& d, const float* in, uint8_t* pixel) {
  const float* r = d.recipe;
  float linear[3];
  for (int plane = 0; plane < 3; plane++) {
    float x = Clamp01(in[plane] * r[kRecipeScale + plane] + r[kRecipeOffset + plane]);
    const float* terms = r + kRecipePolynomials + plane * kPolynomialTerms;
    float y = terms[kPolynomialTerms - 1];
    for (int k = static_cast<int>(kPolynomialTerms) - 2; k >= 0; k--) y = y * x + terms[k];
    linear[plane] = Clamp01(y);
  }
  const float* m = r + kRecipeMatrix;
  const float* tone = r + kRecipeTone;
  float last = static_cast<float>(d.toneSize - 1);
  for (int c = 0; c < 3; c++) {
    float x = Clamp01(m[c * 3] * linear[0] + m[c * 3 + 1] * linear[1] + m[c * 3 + 2] * linear[2]);
    float at = x * last;
    size_t i = static_cast<size_t>(at);
    if (i > d.toneSize - 2) i = d.toneSize - 2;
    float y = tone[i] + (tone[i + 1] - tone[i]) * (at - static_cast<float>(i));
    pixel[c] = static_cast<uint8_t>(Clamp01(y) * 255.f + 0.5f);
  }
  pixel[3] = 255;
}

void OnLinearPixels(void* opaque, size_t x, size_t y, size_t count, const void* pixels) {
  const Development& d = *static_cast<const Development*>(opaque);
  if (y % d.sample != 0) return;
  size_t row = y / d.sample;
  if (row >= d.height) return;
  uint8_t* destination = d.pixels + row * d.stride;
  for (size_t column = (x + d.sample - 1) / d.sample;
       column < d.width && column * d.sample < x + count; column++) {
    size_t i = column * d.sample - x;
    DevelopPixel(d, static_cast<const float*>(pixels) + i * 3, destination + column * 4);
  }
}

// Decoded samples kept as they are, for the test hook.
struct Samples {
  float* values;
  size_t width;
};

void OnSamples(void* opaque, size_t x, size_t y, size_t count, const void* pixels) {
  const Samples& s = *static_cast<const Samples*>(opaque);
  std::memcpy(s.values + (y * s.width + x) * 3, pixels, count * 3 * sizeof(float));
}

// Decodes a codestream of three colour channels as floats, in its own colour encoding: no colour
// management, since a raw's samples are camera data whatever the codestream calls them. Calls
// onInfo with its size, and then the callback with its rows, from libjxl's threads.
template <typename OnInfo>
bool DecodeLinear(const ByteArray& bytes, OnInfo onInfo, JxlImageOutCallback callback,
                  void* opaque) {
  JxlDecoderPtr decoder = JxlDecoderMake(nullptr);
  JxlResizableParallelRunnerPtr runner = JxlResizableParallelRunnerMake(nullptr);
  if (!decoder || !runner ||
      JxlDecoderSetParallelRunner(decoder.get(), JxlResizableParallelRunner, runner.get()) !=
          JXL_DEC_SUCCESS ||
      JxlDecoderSubscribeEvents(decoder.get(), JXL_DEC_BASIC_INFO | JXL_DEC_COLOR_ENCODING |
                                                    JXL_DEC_FULL_IMAGE) != JXL_DEC_SUCCESS ||
      JxlDecoderSetInput(decoder.get(), bytes.data(), bytes.size()) != JXL_DEC_SUCCESS) {
    return false;
  }
  JxlDecoderCloseInput(decoder.get());
  JxlBasicInfo info;
  JxlPixelFormat format = {3, JXL_TYPE_FLOAT, JXL_NATIVE_ENDIAN, 0};
  for (;;) {
    JxlDecoderStatus status = JxlDecoderProcessInput(decoder.get());
    switch (status) {
      case JXL_DEC_BASIC_INFO:
        if (JxlDecoderGetBasicInfo(decoder.get(), &info) != JXL_DEC_SUCCESS ||
            info.num_color_channels != 3 || !onInfo(info.xsize, info.ysize)) {
          __android_log_print(ANDROID_LOG_WARN, kTag, "Not a linear raw this develops");
          return false;
        }
        JxlResizableParallelRunnerSetThreads(
            runner.get(), JxlResizableParallelRunnerSuggestThreads(info.xsize, info.ysize));
        break;
      case JXL_DEC_COLOR_ENCODING: {
        // A lossy codestream is decoded from XYB into the encoding it was given, which libjxl
        // does exactly without a colour management system. One that an ICC profile alone
        // describes could only come out converted, so it is not developed.
        JxlColorEncoding original;
        if (JxlDecoderGetColorAsEncodedProfile(decoder.get(), JXL_COLOR_PROFILE_TARGET_ORIGINAL,
                                               &original) == JXL_DEC_SUCCESS) {
          if (!info.uses_original_profile &&
              JxlDecoderSetPreferredColorProfile(decoder.get(), &original) != JXL_DEC_SUCCESS) {
            return false;
          }
        } else if (!info.uses_original_profile) {
          __android_log_print(ANDROID_LOG_WARN, kTag, "A raw in XYB with an ICC profile");
          return false;
        }
        break;
      }
      case JXL_DEC_NEED_IMAGE_OUT_BUFFER:
        if (JxlDecoderSetImageOutCallback(decoder.get(), &format, callback, opaque) !=
            JXL_DEC_SUCCESS) {
          return false;
        }
        break;
      case JXL_DEC_FULL_IMAGE:
        return true;
      default:
        __android_log_print(ANDROID_LOG_DEBUG, kTag, "Unable to decode a raw: %d", status);
        return false;
    }
  }
}

}  // namespace

extern "C" {

JNIEXPORT jintArray JNICALL Java_com_xlythe_view_camera_jxl_JxlCodec_nativeInfo(
    JNIEnv* env, jclass, jbyteArray file) {
  ByteArray bytes(env, file);
  if (!bytes.ok()) return nullptr;
  JxlDecoderPtr decoder = JxlDecoderMake(nullptr);
  if (!decoder ||
      JxlDecoderSubscribeEvents(decoder.get(), JXL_DEC_BASIC_INFO | JXL_DEC_COLOR_ENCODING) !=
          JXL_DEC_SUCCESS ||
      JxlDecoderSetInput(decoder.get(), bytes.data(), bytes.size()) != JXL_DEC_SUCCESS) {
    return nullptr;
  }
  JxlDecoderCloseInput(decoder.get());
  JxlBasicInfo info;
  bool haveInfo = false;
  int flags = 0;
  for (;;) {
    JxlDecoderStatus status = JxlDecoderProcessInput(decoder.get());
    if (status == JXL_DEC_BASIC_INFO) {
      if (JxlDecoderGetBasicInfo(decoder.get(), &info) != JXL_DEC_SUCCESS) return nullptr;
      haveInfo = true;
    } else if (status == JXL_DEC_COLOR_ENCODING && haveInfo) {
      flags |= ColorFlags(decoder.get());
      break;
    } else {
      __android_log_print(ANDROID_LOG_DEBUG, kTag, "Not a picture libjxl reads: %d", status);
      return nullptr;
    }
  }
  if (info.alpha_bits > 0) flags |= kFlagAlpha;
  if (info.bits_per_sample > 8) flags |= kFlagHighPrecision;
  if (info.have_animation) flags |= kFlagAnimated;
  bool turned = info.orientation >= JXL_ORIENT_TRANSPOSE;
  jint answer[] = {static_cast<jint>(turned ? info.ysize : info.xsize),
                   static_cast<jint>(turned ? info.xsize : info.ysize), flags};
  jintArray result = env->NewIntArray(3);
  if (result != nullptr) env->SetIntArrayRegion(result, 0, 3, answer);
  return result;
}

JNIEXPORT jboolean JNICALL Java_com_xlythe_view_camera_jxl_JxlCodec_nativeDecode(
    JNIEnv* env, jclass, jbyteArray file, jobject bitmap, jint target, jint sampleSize) {
  if (sampleSize < 1) return JNI_FALSE;
  ByteArray bytes(env, file);
  LockedBitmap locked(env, bitmap);
  if (!bytes.ok() || !locked.ok() ||
      locked.info().format != AndroidFormatFor(target)) {
    __android_log_print(ANDROID_LOG_WARN, kTag, "The bitmap does not suit the target %d", target);
    return JNI_FALSE;
  }
  Output out{locked.pixels(), locked.info().stride, locked.info().width, locked.info().height,
             static_cast<size_t>(sampleSize), target, false};
  JxlDecoderPtr decoder = JxlDecoderMake(nullptr);
  JxlResizableParallelRunnerPtr runner = JxlResizableParallelRunnerMake(nullptr);
  if (!decoder || !runner ||
      JxlDecoderSetParallelRunner(decoder.get(), JxlResizableParallelRunner, runner.get()) !=
          JXL_DEC_SUCCESS ||
      JxlDecoderSubscribeEvents(decoder.get(), JXL_DEC_BASIC_INFO | JXL_DEC_COLOR_ENCODING |
                                                    JXL_DEC_FULL_IMAGE) != JXL_DEC_SUCCESS ||
      JxlDecoderSetInput(decoder.get(), bytes.data(), bytes.size()) != JXL_DEC_SUCCESS) {
    return JNI_FALSE;
  }
  JxlDecoderCloseInput(decoder.get());
  JxlBasicInfo info;
  JxlPixelFormat format = FormatFor(target);
  for (;;) {
    JxlDecoderStatus status = JxlDecoderProcessInput(decoder.get());
    switch (status) {
      case JXL_DEC_BASIC_INFO: {
        if (JxlDecoderGetBasicInfo(decoder.get(), &info) != JXL_DEC_SUCCESS) return JNI_FALSE;
        bool turned = info.orientation >= JXL_ORIENT_TRANSPOSE;
        size_t width = turned ? info.ysize : info.xsize;
        size_t height = turned ? info.xsize : info.ysize;
        if ((width + out.sample - 1) / out.sample != out.width ||
            (height + out.sample - 1) / out.sample != out.height) {
          __android_log_print(ANDROID_LOG_WARN, kTag, "The bitmap is the wrong size");
          return JNI_FALSE;
        }
        out.alpha = info.alpha_bits > 0;
        JxlResizableParallelRunnerSetThreads(
            runner.get(), JxlResizableParallelRunnerSuggestThreads(info.xsize, info.ysize));
        break;
      }
      case JXL_DEC_COLOR_ENCODING: {
        bool hdr = (ColorFlags(decoder.get()) & (kFlagPq | kFlagHlg)) != 0;
        if (hdr && target != kTargetPq1010102 && target != kTargetHlg1010102 &&
            JxlDecoderSetDesiredIntensityTarget(decoder.get(), kSdrPeakNits) != JXL_DEC_SUCCESS) {
          return JNI_FALSE;
        }
        JxlColorEncoding encoding = EncodingFor(target, info.num_color_channels == 1);
        if (JxlDecoderSetCms(decoder.get(), *JxlGetDefaultCms()) != JXL_DEC_SUCCESS ||
            JxlDecoderSetOutputColorProfile(decoder.get(), &encoding, nullptr, 0) !=
                JXL_DEC_SUCCESS) {
          __android_log_print(ANDROID_LOG_WARN, kTag, "Unable to convert to the target %d",
                              target);
          return JNI_FALSE;
        }
        break;
      }
      case JXL_DEC_NEED_IMAGE_OUT_BUFFER:
        if (JxlDecoderSetImageOutCallback(decoder.get(), &format, OnPixels, &out) !=
            JXL_DEC_SUCCESS) {
          return JNI_FALSE;
        }
        break;
      case JXL_DEC_FULL_IMAGE:
        // The first frame, which is the picture, or an animation's first.
        return JNI_TRUE;
      default:
        __android_log_print(ANDROID_LOG_DEBUG, kTag, "Unable to decode: %d", status);
        return JNI_FALSE;
    }
  }
}

JNIEXPORT jboolean JNICALL Java_com_xlythe_view_camera_jxl_JxlCodec_nativeDevelopLinear(
    JNIEnv* env, jclass, jbyteArray tile, jfloatArray recipe, jobject bitmap, jint sampleSize) {
  if (sampleSize < 1) return JNI_FALSE;
  ByteArray bytes(env, tile);
  LockedBitmap locked(env, bitmap);
  jsize recipeSize = env->GetArrayLength(recipe);
  if (!bytes.ok() || !locked.ok() || locked.info().format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
      recipeSize < static_cast<jsize>(kRecipeTone + 2)) {
    __android_log_print(ANDROID_LOG_WARN, kTag, "The bitmap or recipe does not suit a develop");
    return JNI_FALSE;
  }
  std::vector<float> numbers(static_cast<size_t>(recipeSize));
  env->GetFloatArrayRegion(recipe, 0, recipeSize, numbers.data());
  Development development{locked.pixels(), locked.info().stride, locked.info().width,
                          locked.info().height, static_cast<size_t>(sampleSize), numbers.data(),
                          numbers.size() - kRecipeTone};
  auto fits = [&development](size_t width, size_t height) {
    if ((width + development.sample - 1) / development.sample != development.width ||
        (height + development.sample - 1) / development.sample != development.height) {
      __android_log_print(ANDROID_LOG_WARN, kTag, "The bitmap is the wrong size");
      return false;
    }
    return true;
  };
  return DecodeLinear(bytes, fits, OnLinearPixels, &development) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jfloatArray JNICALL Java_com_xlythe_view_camera_jxl_JxlCodec_nativeDecodeLinear(
    JNIEnv* env, jclass, jbyteArray tile) {
  ByteArray bytes(env, tile);
  if (!bytes.ok()) return nullptr;
  std::vector<float> values;
  Samples samples{nullptr, 0};
  auto size = [&values, &samples](size_t width, size_t height) {
    values.resize(width * height * 3);
    samples.values = values.data();
    samples.width = width;
    return true;
  };
  if (!DecodeLinear(bytes, size, OnSamples, &samples)) return nullptr;
  jfloatArray answer = env->NewFloatArray(static_cast<jsize>(values.size()));
  if (answer != nullptr) {
    env->SetFloatArrayRegion(answer, 0, static_cast<jsize>(values.size()), values.data());
  }
  return answer;
}

JNIEXPORT jbyteArray JNICALL Java_com_xlythe_view_camera_jxl_JxlCodec_nativeDecompress(
    JNIEnv* env, jclass, jbyteArray compressed, jint maxBytes) {
  ByteArray bytes(env, compressed);
  if (!bytes.ok() || maxBytes <= 0) return nullptr;
  BrotliDecoderState* state = BrotliDecoderCreateInstance(nullptr, nullptr, nullptr);
  if (state == nullptr) return nullptr;
  std::vector<uint8_t> output;
  size_t available_in = bytes.size();
  const uint8_t* next_in = bytes.data();
  BrotliDecoderResult result = BROTLI_DECODER_RESULT_NEEDS_MORE_OUTPUT;
  uint8_t buffer[16384];
  while (result == BROTLI_DECODER_RESULT_NEEDS_MORE_OUTPUT) {
    size_t available_out = sizeof(buffer);
    uint8_t* next_out = buffer;
    result = BrotliDecoderDecompressStream(state, &available_in, &next_in, &available_out,
                                           &next_out, nullptr);
    output.insert(output.end(), buffer, next_out);
    if (output.size() > static_cast<size_t>(maxBytes)) {
      result = BROTLI_DECODER_RESULT_ERROR;
    }
  }
  BrotliDecoderDestroyInstance(state);
  if (result != BROTLI_DECODER_RESULT_SUCCESS) return nullptr;
  jbyteArray answer = env->NewByteArray(static_cast<jsize>(output.size()));
  if (answer != nullptr) {
    env->SetByteArrayRegion(answer, 0, static_cast<jsize>(output.size()),
                            reinterpret_cast<const jbyte*>(output.data()));
  }
  return answer;
}

}  // extern "C"
