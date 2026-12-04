// JPEG XL for CameraView: libjxl's decoder behind the JNI methods of JxlCodec.
//
// A picture is decoded straight into a locked Bitmap, one row at a time as libjxl finishes it,
// upright, in the colour space and pixel format JxlCodec chose, with its alpha premultiplied as
// Android draws it. A sample size above 1 keeps every nth pixel of every nth row, so a picture
// decoded smaller never needs the memory of its full size.
//
// A tile of a DNG's linear raw is developed the same way: decoded as floats in the codestream's
// own colour encoding, which for raw data is only a label, and developed pixel by pixel into an
// sRGB bitmap by the recipe JxlCodec passes in. At a sample size above 1 each developed pixel is
// the mean of the block it stands for.
//
// A DNG's CFA raw, or any part of it, is developed a row of tiles at a time: each tile's stored
// integers go through a table per CFA site (linearization, black and white levels,
// MapPolynomial, white balance) into a band of 16-bit samples, Malvar-He-Cutler demosaicing
// reads that band across tile edges, and the colour matrix and tone table finish each pixel.
// Only the tiles under the part developed are decoded, and only the rows that demosaicing still
// needs are held. At a sample size above 1 each pixel averages each colour's samples in its
// block instead of demosaicing.

#include <android/bitmap.h>
#include <android/log.h>
#include <brotli/decode.h>
#include <jni.h>
#include <jxl/cms.h>
#include <jxl/decode.h>
#include <jxl/decode_cxx.h>
#include <jxl/resizable_parallel_runner.h>
#include <jxl/resizable_parallel_runner_cxx.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <new>
#include <thread>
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

// How many locks guard a linear development's sums, each over every kSumLocks-th row of them.
constexpr size_t kSumLocks = 64;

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
  // The codestream's width and height.
  size_t sourceWidth;
  size_t sourceHeight;
  // At a sample size above 1, the sum of each developed pixel's linear values, three a pixel.
  // libjxl's threads may deliver one block's rows apart, so each row of sums has a lock.
  std::vector<double> sums;
  std::mutex locks[kSumLocks];
};

// A MapPolynomial of kPolynomialTerms coefficients, the constant first, at x.
float Polynomial(const float* terms, float x) {
  float y = terms[kPolynomialTerms - 1];
  for (int k = static_cast<int>(kPolynomialTerms) - 2; k >= 0; k--) y = y * x + terms[k];
  return y;
}

// Finishes one pixel from its three linear camera values: through the colour matrix, and each
// colour through the tone table, which ends in sRGB's encoding, into ARGB_8888.
void Render(const float* m, const float* tone, size_t toneSize, const float* linear,
            uint8_t* pixel) {
  float last = static_cast<float>(toneSize - 1);
  for (int c = 0; c < 3; c++) {
    float x = Clamp01(m[c * 3] * linear[0] + m[c * 3 + 1] * linear[1] + m[c * 3 + 2] * linear[2]);
    float at = x * last;
    size_t i = static_cast<size_t>(at);
    if (i > toneSize - 2) i = toneSize - 2;
    float y = tone[i] + (tone[i + 1] - tone[i]) * (at - static_cast<float>(i));
    pixel[c] = static_cast<uint8_t>(Clamp01(y) * 255.f + 0.5f);
  }
  pixel[3] = 255;
}

// One pixel of linear raw samples as linear camera values: each plane through its black and
// white levels and its MapPolynomial.
void Linearize(const Development& d, const float* in, float* linear) {
  const float* r = d.recipe;
  for (int plane = 0; plane < 3; plane++) {
    float x = Clamp01(in[plane] * r[kRecipeScale + plane] + r[kRecipeOffset + plane]);
    linear[plane] = Clamp01(Polynomial(r + kRecipePolynomials + plane * kPolynomialTerms, x));
  }
}

// Develops one pixel of linear raw samples: linearized, then the colour matrix and the tone
// table.
void DevelopPixel(const Development& d, const float* in, uint8_t* pixel) {
  float linear[3];
  Linearize(d, in, linear);
  Render(d.recipe + kRecipeMatrix, d.recipe + kRecipeTone, d.toneSize, linear, pixel);
}

void OnLinearPixels(void* opaque, size_t x, size_t y, size_t count, const void* pixels) {
  Development& d = *static_cast<Development*>(opaque);
  const float* in = static_cast<const float*>(pixels);
  size_t row = y / d.sample;
  if (row >= d.height) return;
  if (d.sample > 1) {
    std::lock_guard<std::mutex> lock(d.locks[row % kSumLocks]);
    double* sums = d.sums.data() + row * d.width * 3;
    float linear[3];
    for (size_t i = 0; i < count && (x + i) / d.sample < d.width; i++) {
      Linearize(d, in + i * 3, linear);
      double* sum = sums + (x + i) / d.sample * 3;
      sum[0] += linear[0];
      sum[1] += linear[1];
      sum[2] += linear[2];
    }
    return;
  }
  uint8_t* destination = d.pixels + row * d.stride;
  for (size_t i = 0; i < count && x + i < d.width; i++) {
    DevelopPixel(d, in + i * 3, destination + (x + i) * 4);
  }
}

// Finishes a development at a sample size above 1: each pixel's sums, over the samples its
// block holds, through the colour matrix and the tone table.
void FinishAveraged(const Development& d) {
  float linear[3];
  for (size_t row = 0; row < d.height; row++) {
    size_t rows = std::min(d.sample, d.sourceHeight - row * d.sample);
    for (size_t column = 0; column < d.width; column++) {
      size_t count = rows * std::min(d.sample, d.sourceWidth - column * d.sample);
      const double* sum = d.sums.data() + (row * d.width + column) * 3;
      for (int plane = 0; plane < 3; plane++) {
        linear[plane] = static_cast<float>(sum[plane] / static_cast<double>(count));
      }
      Render(d.recipe + kRecipeMatrix, d.recipe + kRecipeTone, d.toneSize, linear,
             d.pixels + row * d.stride + column * 4);
    }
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

// Asks for a raw's samples in the codestream's own colour encoding, with no colour management,
// since they are camera data whatever the codestream calls them. A lossy codestream is decoded
// from XYB into the encoding it was given, which libjxl does exactly without a colour management
// system. One that an ICC profile alone describes could only come out converted, so it is not
// developed.
bool KeepOwnEncoding(JxlDecoder* decoder, const JxlBasicInfo& info) {
  JxlColorEncoding original;
  if (JxlDecoderGetColorAsEncodedProfile(decoder, JXL_COLOR_PROFILE_TARGET_ORIGINAL, &original) ==
      JXL_DEC_SUCCESS) {
    return info.uses_original_profile ||
           JxlDecoderSetPreferredColorProfile(decoder, &original) == JXL_DEC_SUCCESS;
  }
  if (!info.uses_original_profile) {
    __android_log_print(ANDROID_LOG_WARN, kTag, "A raw in XYB with an ICC profile");
    return false;
  }
  return true;
}

// Decodes a codestream of three colour channels as floats, in its own colour encoding. Calls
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
      case JXL_DEC_COLOR_ENCODING:
        if (!KeepOwnEncoding(decoder.get(), info)) return false;
        break;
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

// Where each value of a CFA development's layout is, as JxlCodec lays it out: the image's width
// and height; each tile's width and height (for strips, the width and the rows in each); the
// ActiveArea's top, left, bottom and right; the part shown, as top, left, bottom and right in
// the image, inside the active area; the colour plane at each site of the 2x2 pattern, from the
// active area's top left, row by row; and the LinearizationTable, as long as it is, or nothing.
constexpr size_t kLayoutWidth = 0;
constexpr size_t kLayoutHeight = 1;
constexpr size_t kLayoutTileWidth = 2;
constexpr size_t kLayoutTileHeight = 3;
constexpr size_t kLayoutActive = 4;
constexpr size_t kLayoutCrop = 8;
constexpr size_t kLayoutPlanes = 12;
constexpr size_t kLayoutTable = 16;

// Where each part of a CFA development's recipe starts: the black level at each site, in the
// linearized samples' units; 1 / (WhiteLevel - the largest black level); the white balance gain
// at each site; MapPolynomial's coefficients for the one plane; the matrix from white-balanced
// camera colours to linear sRGB, by rows; and the tone table, which fills the rest.
constexpr size_t kCfaBlack = 0;
constexpr size_t kCfaScale = 4;
constexpr size_t kCfaGains = 5;
constexpr size_t kCfaPolynomial = 9;
constexpr size_t kCfaMatrix = kCfaPolynomial + kPolynomialTerms;
constexpr size_t kCfaTone = kCfaMatrix + 9;

// The plane demosaicing treats as green: the one on the pattern's diagonal, sampled twice.
constexpr int kGreen = 1;

// How many values a stored sample of up to 16 bits can take, so each site's table has an entry
// for every one.
constexpr size_t kSampleValues = 65536;

// The most threads a CFA development decodes and demosaics on.
constexpr unsigned kMaxThreads = 8;

// How many developed rows each task develops.
constexpr size_t kRowsPerTask = 8;

// A CFA raw's development: its layout, its tables, and where its pixels go.
struct CfaDevelopment {
  size_t width;
  size_t height;
  size_t tileWidth;
  size_t tileHeight;
  size_t across;
  size_t activeTop;
  size_t activeLeft;
  size_t activeBottom;
  size_t activeRight;
  size_t activeWidth;
  size_t activeHeight;
  // The first developed pixel's row and column, in the active area.
  size_t cropRow;
  size_t cropColumn;
  size_t sample;
  // How many active rows and columns each developed pixel averages: 1 at a sample size of 1,
  // which demosaics; otherwise the sample size, or the active area where that is smaller.
  size_t blockRows;
  size_t blockColumns;
  // The active columns the band holds, from bandLeft up to bandRight: every one a developed
  // pixel reads.
  size_t bandLeft;
  size_t bandRight;
  // The plane at each site of the 2x2 pattern.
  int planes[4];
  // Each site's table, from a stored integer to a white-balanced 16-bit sample.
  std::vector<uint16_t> tables;
  const float* matrix;
  const float* tone;
  size_t toneSize;
  uint8_t* pixels;
  size_t stride;
  size_t outWidth;
  size_t outHeight;
};

// The rows of white-balanced samples demosaicing still needs, of the band's columns, each with
// two samples either side reflected from inside the active area where the band meets its edge,
// so a 5x5 neighbourhood never leaves its row.
struct Band {
  std::vector<uint16_t> samples;
  size_t stride;
  // The active row of the first row held, and how many are held.
  size_t top;
  size_t rows;
};

// One tile being decoded into a band, for the callback libjxl calls from its threads.
struct CfaTile {
  const CfaDevelopment* development;
  Band* band;
  // The image's column and row at the tile's top left.
  size_t left;
  size_t top;
  // The active rows the band takes from it, from firstRow up to endRow.
  size_t firstRow;
  size_t endRow;
};

void OnCfaSamples(void* opaque, size_t x, size_t y, size_t count, const void* pixels) {
  const CfaTile& tile = *static_cast<const CfaTile*>(opaque);
  const CfaDevelopment& d = *tile.development;
  size_t imageRow = tile.top + y;
  if (imageRow < d.activeTop + tile.firstRow || imageRow >= d.activeTop + tile.endRow) return;
  size_t begin = std::max(tile.left + x, d.activeLeft + d.bandLeft);
  size_t end = std::min(tile.left + x + count, d.activeLeft + d.bandRight);
  if (begin >= end) return;
  size_t row = imageRow - d.activeTop;
  size_t column = begin - d.activeLeft;
  const uint16_t* in = static_cast<const uint16_t*>(pixels) + (begin - tile.left - x);
  uint16_t* out = tile.band->samples.data() + (row - tile.band->top) * tile.band->stride + 2 +
                  (column - d.bandLeft);
  const uint16_t* tables = d.tables.data() + ((row & 1) << 1) * kSampleValues;
  for (size_t i = 0; i < end - begin; i++) {
    out[i] = tables[((column + i) & 1) * kSampleValues + in[i]];
  }
}

// Decodes one tile of a CFA raw, a codestream of one channel, as the integers it stores and as
// they are stored, into its band. With a runner it is decoded on the runner's threads; without,
// on the calling thread.
bool DecodeCfaTile(const std::vector<uint8_t>& bytes, void* runner, CfaTile* tile) {
  const CfaDevelopment& d = *tile->development;
  JxlDecoderPtr decoder = JxlDecoderMake(nullptr);
  if (!decoder ||
      (runner != nullptr &&
       JxlDecoderSetParallelRunner(decoder.get(), JxlResizableParallelRunner, runner) !=
           JXL_DEC_SUCCESS) ||
      JxlDecoderSubscribeEvents(decoder.get(), JXL_DEC_BASIC_INFO | JXL_DEC_COLOR_ENCODING |
                                                    JXL_DEC_FULL_IMAGE) != JXL_DEC_SUCCESS ||
      JxlDecoderSetKeepOrientation(decoder.get(), JXL_TRUE) != JXL_DEC_SUCCESS ||
      JxlDecoderSetInput(decoder.get(), bytes.data(), bytes.size()) != JXL_DEC_SUCCESS) {
    return false;
  }
  JxlDecoderCloseInput(decoder.get());
  JxlBasicInfo info;
  JxlPixelFormat format = {1, JXL_TYPE_UINT16, JXL_NATIVE_ENDIAN, 0};
  // The integers as stored, not scaled to 16 bits, since the levels are in their units.
  JxlBitDepth depth = {JXL_BIT_DEPTH_FROM_CODESTREAM, 0, 0};
  for (;;) {
    JxlDecoderStatus status = JxlDecoderProcessInput(decoder.get());
    switch (status) {
      case JXL_DEC_BASIC_INFO: {
        // A tile covers its part of the image, and may be padded past it, but not past the
        // tile, which would reach into its neighbour's columns.
        size_t width = std::min(d.tileWidth, d.width - tile->left);
        size_t height = std::min(d.tileHeight, d.height - tile->top);
        if (JxlDecoderGetBasicInfo(decoder.get(), &info) != JXL_DEC_SUCCESS ||
            info.num_color_channels != 1 || info.exponent_bits_per_sample != 0 ||
            info.bits_per_sample > 16 || info.xsize < width || info.xsize > d.tileWidth ||
            info.ysize < height || info.ysize > d.tileHeight) {
          __android_log_print(ANDROID_LOG_WARN, kTag, "Not a CFA tile this develops");
          return false;
        }
        break;
      }
      case JXL_DEC_COLOR_ENCODING:
        if (!KeepOwnEncoding(decoder.get(), info)) return false;
        break;
      case JXL_DEC_NEED_IMAGE_OUT_BUFFER:
        if (JxlDecoderSetImageOutCallback(decoder.get(), &format, OnCfaSamples, tile) !=
                JXL_DEC_SUCCESS ||
            JxlDecoderSetImageOutBitDepth(decoder.get(), &depth) != JXL_DEC_SUCCESS) {
          return false;
        }
        break;
      case JXL_DEC_FULL_IMAGE:
        return true;
      default:
        __android_log_print(ANDROID_LOG_DEBUG, kTag, "Unable to decode a CFA tile: %d", status);
        return false;
    }
  }
}

// Demosaics one pixel by Malvar, He and Cutler's linear filters (2004): each missing colour from
// the 5x5 neighbourhood, corrected by the gradient of the colour that is there. Their weights
// are in sixteenths here, so the sums of 16-bit samples stay whole. Each of the five rows points
// at the pixel's column.
void Demosaic(const uint16_t* const* rows, int plane, int beside, float* out) {
  const int32_t c = rows[2][0];
  const int32_t n1 = rows[1][0], s1 = rows[3][0], w1 = rows[2][-1], e1 = rows[2][1];
  const int32_t n2 = rows[0][0], s2 = rows[4][0], w2 = rows[2][-2], e2 = rows[2][2];
  const int32_t diagonal = rows[1][-1] + rows[1][1] + rows[3][-1] + rows[3][1];
  int32_t rgb[3];
  rgb[plane] = 16 * c;
  if (plane == kGreen) {
    // The colour beside it across, from its row; the other, from above and below.
    rgb[beside] = 10 * c + 8 * (w1 + e1) - 2 * (w2 + e2) - 2 * diagonal + (n2 + s2);
    rgb[2 - beside] = 10 * c + 8 * (n1 + s1) - 2 * (n2 + s2) - 2 * diagonal + (w2 + e2);
  } else {
    rgb[kGreen] = 8 * c + 4 * (n1 + s1 + w1 + e1) - 2 * (n2 + s2 + w2 + e2);
    rgb[2 - plane] = 12 * c + 4 * diagonal - 3 * (n2 + s2 + w2 + e2);
  }
  constexpr float kScale = 1.f / (16.f * 65535.f);
  for (int i = 0; i < 3; i++) out[i] = Clamp01(static_cast<float>(rgb[i]) * kScale);
}

// The active row of developed row i: the pixel demosaiced, or the first row of the block
// averaged, moved up where the block would run past the active area's last row.
size_t RowOf(const CfaDevelopment& d, size_t i) {
  return std::min(d.cropRow + i * d.sample, d.activeHeight - d.blockRows);
}

// The active column of developed column j, as RowOf.
size_t ColumnOf(const CfaDevelopment& d, size_t j) {
  return std::min(d.cropColumn + j * d.sample, d.activeWidth - d.blockColumns);
}

// The first active row developed row i reads: two above the pixel demosaiced, or the block's.
size_t FirstRowRead(const CfaDevelopment& d, size_t i) {
  size_t y = RowOf(d, i);
  return d.sample > 1 ? y : y >= 2 ? y - 2 : 0;
}

// The last active row developed row i reads.
size_t LastRowRead(const CfaDevelopment& d, size_t i) {
  size_t y = RowOf(d, i);
  return d.sample > 1 ? y + d.blockRows - 1 : std::min(y + 2, d.activeHeight - 1);
}

// Develops one row of pixels from the band, which holds every row it reads. Above the active
// area's first row and below its last, rows are reflected about it, which keeps the CFA phase.
void DevelopCfaRow(const CfaDevelopment& d, const Band& band, size_t i) {
  size_t y = RowOf(d, i);
  ptrdiff_t last = static_cast<ptrdiff_t>(d.activeHeight) - 1;
  const uint16_t* rows[5];
  for (int k = 0; k < 5; k++) {
    ptrdiff_t r = static_cast<ptrdiff_t>(y) + k - 2;
    if (r < 0) r = -r;
    if (r > last) r = 2 * last - r;
    rows[k] = band.samples.data() + (static_cast<size_t>(r) - band.top) * band.stride + 2;
  }
  const int* sites = d.planes + ((y & 1) << 1);
  uint8_t* out = d.pixels + i * d.stride;
  float linear[3];
  for (size_t j = 0; j < d.outWidth; j++) {
    size_t x = ColumnOf(d, j);
    size_t at = x - d.bandLeft;
    const uint16_t* around[5] = {rows[0] + at, rows[1] + at, rows[2] + at, rows[3] + at,
                                 rows[4] + at};
    Demosaic(around, sites[x & 1], sites[(x + 1) & 1], linear);
    Render(d.matrix, d.tone, d.toneSize, linear, out + j * 4);
  }
}

// Develops one row of pixels at a sample size above 1: each is the mean of each colour's
// white-balanced samples in its block. That needs no demosaicing, and unlike keeping every nth
// pixel it leaves no aliasing and averages the noise away, as a smaller picture should.
void AverageCfaRow(const CfaDevelopment& d, const Band& band, size_t i) {
  size_t y = RowOf(d, i);
  uint8_t* out = d.pixels + i * d.stride;
  float linear[3];
  for (size_t j = 0; j < d.outWidth; j++) {
    size_t x = ColumnOf(d, j);
    uint64_t sums[3] = {0, 0, 0};
    uint64_t counts[3] = {0, 0, 0};
    for (size_t r = y; r < y + d.blockRows; r++) {
      const uint16_t* row =
          band.samples.data() + (r - band.top) * band.stride + 2 + (x - d.bandLeft);
      const int* sites = d.planes + ((r & 1) << 1);
      for (size_t c = 0; c < d.blockColumns; c++) {
        int plane = sites[(x + c) & 1];
        sums[plane] += row[c];
        counts[plane]++;
      }
    }
    // A block of at least 2x2 holds every colour of a Bayer pattern.
    for (int p = 0; p < 3; p++) {
      linear[p] = static_cast<float>(static_cast<double>(sums[p]) /
                                     static_cast<double>(counts[p]) / 65535.0);
    }
    Render(d.matrix, d.tone, d.toneSize, linear, out + j * 4);
  }
}

// Calls task(i) for each i below count, on the runner's threads and the calling one.
template <typename Task>
void RunInParallel(void* runner, uint32_t count, Task* task) {
  if (count == 0) return;
  JxlParallelRunInit init = [](void*, size_t) -> JxlParallelRetCode { return 0; };
  JxlParallelRunFunction run = [](void* opaque, uint32_t i, size_t) {
    (*static_cast<Task*>(opaque))(i);
  };
  JxlResizableParallelRunner(runner, task, init, run, 0, count);
}

// Whether the 2x2 pattern is Bayer's: the green plane on one diagonal, and the other two planes
// once each on the other.
bool IsBayer(const int* planes) {
  for (int i = 0; i < 4; i++) {
    if (planes[i] < 0 || planes[i] > 2) return false;
  }
  if (planes[0] == kGreen && planes[3] == kGreen) {
    return planes[1] != kGreen && planes[2] != kGreen && planes[1] != planes[2];
  }
  return planes[1] == kGreen && planes[2] == kGreen && planes[0] != kGreen &&
         planes[3] != kGreen && planes[0] != planes[3];
}

long long MillisSince(std::chrono::steady_clock::time_point start) {
  return std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() -
                                                               start)
      .count();
}

// Develops the part of a CFA raw its layout shows into the bitmap: see JxlCodec.developCfaRaw.
bool DevelopCfa(JNIEnv* env, jobject tiles, jintArray layoutArray, jfloatArray recipeArray,
                jobject bitmap, jint sampleSize) {
  auto started = std::chrono::steady_clock::now();
  jsize layoutSize = env->GetArrayLength(layoutArray);
  jsize recipeSize = env->GetArrayLength(recipeArray);
  if (sampleSize < 1 || layoutSize < static_cast<jsize>(kLayoutTable) ||
      layoutSize > static_cast<jsize>(kLayoutTable + kSampleValues) ||
      recipeSize < static_cast<jsize>(kCfaTone + 2)) {
    __android_log_print(ANDROID_LOG_WARN, kTag, "The layout or recipe does not suit a CFA raw");
    return false;
  }
  std::vector<jint> layout(static_cast<size_t>(layoutSize));
  env->GetIntArrayRegion(layoutArray, 0, layoutSize, layout.data());
  std::vector<float> recipe(static_cast<size_t>(recipeSize));
  env->GetFloatArrayRegion(recipeArray, 0, recipeSize, recipe.data());
  for (jint value : layout) {
    if (value < 0) return false;
  }
  CfaDevelopment d{};
  d.width = static_cast<size_t>(layout[kLayoutWidth]);
  d.height = static_cast<size_t>(layout[kLayoutHeight]);
  d.tileWidth = static_cast<size_t>(layout[kLayoutTileWidth]);
  d.tileHeight = static_cast<size_t>(layout[kLayoutTileHeight]);
  d.activeTop = static_cast<size_t>(layout[kLayoutActive]);
  d.activeLeft = static_cast<size_t>(layout[kLayoutActive + 1]);
  d.activeBottom = static_cast<size_t>(layout[kLayoutActive + 2]);
  d.activeRight = static_cast<size_t>(layout[kLayoutActive + 3]);
  size_t cropTop = static_cast<size_t>(layout[kLayoutCrop]);
  size_t cropLeft = static_cast<size_t>(layout[kLayoutCrop + 1]);
  size_t cropBottom = static_cast<size_t>(layout[kLayoutCrop + 2]);
  size_t cropRight = static_cast<size_t>(layout[kLayoutCrop + 3]);
  for (int i = 0; i < 4; i++) d.planes[i] = layout[kLayoutPlanes + i];
  // Demosaicing reflects two pixels in from each edge, so the active area is at least 4 a side.
  if (d.width == 0 || d.height == 0 || d.tileWidth == 0 || d.tileHeight == 0 ||
      d.activeBottom > d.height || d.activeRight > d.width ||
      d.activeTop + 4 > d.activeBottom || d.activeLeft + 4 > d.activeRight ||
      cropTop < d.activeTop || cropLeft < d.activeLeft || cropBottom > d.activeBottom ||
      cropRight > d.activeRight || cropTop >= cropBottom || cropLeft >= cropRight ||
      !IsBayer(d.planes)) {
    __android_log_print(ANDROID_LOG_WARN, kTag, "Not a CFA layout this develops");
    return false;
  }
  d.across = (d.width + d.tileWidth - 1) / d.tileWidth;
  size_t down = (d.height + d.tileHeight - 1) / d.tileHeight;
  d.activeWidth = d.activeRight - d.activeLeft;
  d.activeHeight = d.activeBottom - d.activeTop;
  d.cropRow = cropTop - d.activeTop;
  d.cropColumn = cropLeft - d.activeLeft;
  d.sample = static_cast<size_t>(sampleSize);
  d.blockRows = d.sample > 1 ? std::min(d.sample, d.activeHeight) : 1;
  d.blockColumns = d.sample > 1 ? std::min(d.sample, d.activeWidth) : 1;
  d.outWidth = (cropRight - cropLeft + d.sample - 1) / d.sample;
  d.outHeight = (cropBottom - cropTop + d.sample - 1) / d.sample;
  // The active columns any developed pixel reads, as rows are read; a column reflected past
  // the active area's edge is one of these.
  size_t lastColumn = ColumnOf(d, d.outWidth - 1);
  d.bandLeft = d.sample > 1 ? ColumnOf(d, 0) : d.cropColumn >= 2 ? d.cropColumn - 2 : 0;
  d.bandRight = d.sample > 1 ? lastColumn + d.blockColumns
                             : std::min(lastColumn + 3, d.activeWidth);

  jclass listClass = env->FindClass("java/util/List");
  jclass bytesClass = env->FindClass("[B");
  if (listClass == nullptr || bytesClass == nullptr) return false;
  jmethodID get = env->GetMethodID(listClass, "get", "(I)Ljava/lang/Object;");
  jmethodID size = env->GetMethodID(listClass, "size", "()I");
  if (get == nullptr || size == nullptr) return false;
  jint count = env->CallIntMethod(tiles, size);
  if (env->ExceptionCheck() || count < 0 || static_cast<size_t>(count) != d.across * down) {
    __android_log_print(ANDROID_LOG_WARN, kTag, "The tiles do not cover the CFA raw");
    return false;
  }

  LockedBitmap locked(env, bitmap);
  if (!locked.ok() || locked.info().format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
      locked.info().width != d.outWidth || locked.info().height != d.outHeight) {
    __android_log_print(ANDROID_LOG_WARN, kTag, "The bitmap does not suit the CFA raw");
    return false;
  }
  d.pixels = locked.pixels();
  d.stride = locked.info().stride;
  d.matrix = recipe.data() + kCfaMatrix;
  d.tone = recipe.data() + kCfaTone;
  d.toneSize = recipe.size() - kCfaTone;

  // Each site's table: the linearization table, the black and white levels, MapPolynomial and
  // white balance, clipped at 1 as the camera's white, as a 16-bit sample.
  const float* black = recipe.data() + kCfaBlack;
  const float* gains = recipe.data() + kCfaGains;
  const float* polynomial = recipe.data() + kCfaPolynomial;
  float scale = recipe[kCfaScale];
  size_t tableSize = layout.size() - kLayoutTable;
  const jint* table = layout.data() + kLayoutTable;
  d.tables.resize(4 * kSampleValues);
  for (size_t site = 0; site < 4; site++) {
    uint16_t* out = d.tables.data() + site * kSampleValues;
    for (size_t x = 0; x < kSampleValues; x++) {
      float v = static_cast<float>(tableSize == 0 ? x : table[std::min(x, tableSize - 1)]);
      v = Clamp01((v - black[site]) * scale);
      v = std::min(Clamp01(Polynomial(polynomial, v)) * gains[site], 1.f);
      out[x] = static_cast<uint16_t>(v * 65535.f + 0.5f);
    }
  }

  JxlResizableParallelRunnerPtr runner = JxlResizableParallelRunnerMake(nullptr);
  if (!runner) return false;
  unsigned threads = std::min(kMaxThreads, std::max(1u, std::thread::hardware_concurrency()));
  JxlResizableParallelRunnerSetThreads(runner.get(), threads);

  // The active rows any developed pixel reads, and the rows of tiles and tiles across that hold
  // them.
  size_t firstNeeded = FirstRowRead(d, 0);
  size_t endNeeded = LastRowRead(d, d.outHeight - 1) + 1;
  size_t firstBand = (d.activeTop + firstNeeded) / d.tileHeight;
  size_t lastBand = (d.activeTop + endNeeded - 1) / d.tileHeight;
  size_t firstTile = (d.activeLeft + d.bandLeft) / d.tileWidth;
  size_t lastTile = (d.activeLeft + d.bandRight - 1) / d.tileWidth;

  Band band{};
  band.stride = d.bandRight - d.bandLeft + 4;
  band.top = firstNeeded;
  size_t next = 0;
  size_t decodedTiles = 0;
  long long decodeMillis = 0;
  long long developMillis = 0;
  std::vector<std::vector<uint8_t>> bytes;
  std::vector<CfaTile> targets;
  for (size_t b = firstBand; b <= lastBand; b++) {
    auto bandStarted = std::chrono::steady_clock::now();
    size_t bandFirst = std::max(b * d.tileHeight, d.activeTop + firstNeeded) - d.activeTop;
    size_t bandEnd = std::min((b + 1) * d.tileHeight, d.activeTop + endNeeded) - d.activeTop;
    // The rows no pixel still to develop reads go.
    if (next < d.outHeight && band.rows > 0) {
      size_t keep = FirstRowRead(d, next);
      if (keep > band.top) {
        size_t drop = std::min(keep - band.top, band.rows);
        std::memmove(band.samples.data(), band.samples.data() + drop * band.stride,
                     (band.rows - drop) * band.stride * sizeof(uint16_t));
        band.top += drop;
        band.rows -= drop;
      }
    }
    if (band.rows == 0) band.top = bandFirst;
    if (band.top + band.rows != bandFirst) return false;
    band.samples.resize((bandEnd - band.top) * band.stride);

    bytes.clear();
    targets.clear();
    for (size_t t = firstTile; t <= lastTile; t++) {
      jobject element = env->CallObjectMethod(tiles, get, static_cast<jint>(b * d.across + t));
      if (env->ExceptionCheck()) return false;
      if (element == nullptr || !env->IsInstanceOf(element, bytesClass)) {
        __android_log_print(ANDROID_LOG_WARN, kTag, "A CFA tile is missing");
        return false;
      }
      jbyteArray array = static_cast<jbyteArray>(element);
      jsize length = env->GetArrayLength(array);
      bytes.emplace_back(static_cast<size_t>(length));
      env->GetByteArrayRegion(array, 0, length, reinterpret_cast<jbyte*>(bytes.back().data()));
      env->DeleteLocalRef(element);
      targets.push_back(CfaTile{&d, &band, t * d.tileWidth, b * d.tileHeight, bandFirst, bandEnd});
    }
    decodedTiles += targets.size();
    // Tiles side by side decode at once, each on one thread; a band of one tile decodes on
    // libjxl's threads.
    std::atomic<bool> failed(false);
    if (targets.size() == 1) {
      failed = !DecodeCfaTile(bytes[0], runner.get(), &targets[0]);
    } else {
      auto decode = [&](uint32_t i) {
        if (!failed && !DecodeCfaTile(bytes[i], nullptr, &targets[i])) failed = true;
      };
      RunInParallel(runner.get(), static_cast<uint32_t>(targets.size()), &decode);
    }
    if (failed) return false;
    band.rows = bandEnd - band.top;
    if (d.sample == 1) {
      // Two columns reflected past each edge of the active area the band reaches.
      size_t w = d.bandRight - d.bandLeft;
      for (size_t r = bandFirst; r < bandEnd; r++) {
        uint16_t* row = band.samples.data() + (r - band.top) * band.stride + 2;
        if (d.bandLeft == 0) {
          row[-2] = row[2];
          row[-1] = row[1];
        }
        if (d.bandRight == d.activeWidth) {
          row[w] = row[w - 2];
          row[w + 1] = row[w - 3];
        }
      }
    }
    auto decoded = std::chrono::steady_clock::now();
    decodeMillis += std::chrono::duration_cast<std::chrono::milliseconds>(decoded - bandStarted)
                        .count();

    // Every row whose neighbourhood is now held develops.
    size_t ready = next;
    while (ready < d.outHeight && LastRowRead(d, ready) < band.top + band.rows) {
      ready++;
    }
    size_t first = next;
    auto develop = [&](uint32_t task) {
      size_t from = first + task * kRowsPerTask;
      size_t to = std::min(ready, from + kRowsPerTask);
      for (size_t i = from; i < to; i++) {
        if (d.sample > 1) {
          AverageCfaRow(d, band, i);
        } else {
          DevelopCfaRow(d, band, i);
        }
      }
    };
    RunInParallel(runner.get(),
                  static_cast<uint32_t>((ready - first + kRowsPerTask - 1) / kRowsPerTask),
                  &develop);
    next = ready;
    developMillis += MillisSince(decoded);
  }
  if (next != d.outHeight) return false;
  __android_log_print(ANDROID_LOG_DEBUG, kTag,
                      "Developed a %zux%zu CFA raw at 1/%zu from %zu tiles on %u threads: "
                      "%lld ms decoding, %lld ms demosaicing, %lld ms in all",
                      d.outWidth, d.outHeight, d.sample, decodedTiles, threads, decodeMillis,
                      developMillis, MillisSince(started));
  return true;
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
    development.sourceWidth = width;
    development.sourceHeight = height;
    if (development.sample > 1) {
      development.sums.assign(development.width * development.height * 3, 0.0);
    }
    return true;
  };
  try {
    if (!DecodeLinear(bytes, fits, OnLinearPixels, &development)) return JNI_FALSE;
  } catch (const std::bad_alloc&) {
    __android_log_print(ANDROID_LOG_WARN, kTag, "Out of memory developing a linear raw");
    return JNI_FALSE;
  }
  if (development.sample > 1) FinishAveraged(development);
  return JNI_TRUE;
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

JNIEXPORT jboolean JNICALL Java_com_xlythe_view_camera_jxl_JxlCodec_nativeDevelopCfa(
    JNIEnv* env, jclass, jobject tiles, jintArray layout, jfloatArray recipe, jobject bitmap,
    jint sampleSize) {
  try {
    return DevelopCfa(env, tiles, layout, recipe, bitmap, sampleSize) ? JNI_TRUE : JNI_FALSE;
  } catch (const std::bad_alloc&) {
    // As Java's own, so the library tries again at a smaller size.
    if (!env->ExceptionCheck()) {
      jclass error = env->FindClass("java/lang/OutOfMemoryError");
      if (error != nullptr) env->ThrowNew(error, "Out of memory developing a CFA raw");
    }
    return JNI_FALSE;
  }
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
