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
//
// A raw with corrections (interleaving and the DNG opcode lists) is developed a part at a time
// instead, everything the part reads gathered at once with the margins the corrections reach:
// a CFA raw's stored samples, fixed, linearized, through OpcodeList2, demosaiced or averaged; or
// a linear raw's, linearized, through OpcodeList2, averaged; then either through OpcodeList3's
// vignettes and warp, the matrix and the tone table.
//
// Where JxlCodec passes a camera profile's look, each pixel is rendered as the DNG SDK's
// dng_render renders it instead of by the matrix and tone table: to linear ProPhoto RGB, the
// hue and saturation map, the exposure ramp, the look table, the tone curve, then sRGB.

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
#include <array>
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
  // The LinearizationTable, or none, and the largest integer the codestream stores, which its
  // samples are decoded as a fraction of.
  const float* table;
  size_t tableSize;
  float tableScale;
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

// Where each part of a camera profile's look is, as JxlCodec lays it out: the camera white each
// value is held at; the matrix to linear ProPhoto RGB and the one from it to linear sRGB, by rows;
// the exposure ramp's black, slope, rounding radius and quadratic scale; the hue and saturation
// map's and the look table's hue, saturation and value steps and whether their values are
// sRGB-encoded; the tone table, sRGB's encoding and its decoding, each of kLookTableEntries; and
// the two maps' entries.
constexpr size_t kLookWhite = 0;
constexpr size_t kLookToProPhoto = 3;
constexpr size_t kLookToSrgb = 12;
constexpr size_t kLookRamp = 21;
constexpr size_t kLookHueSatMap = 25;
constexpr size_t kLookTable = 29;
constexpr size_t kLookTone = 33;
constexpr size_t kLookTableSteps = 4096;
constexpr size_t kLookTableEntries = kLookTableSteps + 1;
constexpr size_t kLookGamma = kLookTone + kLookTableEntries;
constexpr size_t kLookDecode = kLookGamma + kLookTableEntries;
constexpr size_t kLookMaps = kLookDecode + kLookTableEntries;

// The most steps a map may have on any side, against a look that lies.
constexpr int kMaxMapSteps = 4096;

// A ProfileHueSatMap or ProfileLookTable: its hue, saturation and value steps (no hues for none),
// whether its values are sRGB-encoded, and its entries, value step by hue step by saturation
// step, each a hue shift in degrees, a saturation scale and a value scale.
struct HueSatMap {
  int hues = 0;
  int saturations = 0;
  int values = 0;
  bool encoded = false;
  const float* entries = nullptr;
};

// A camera profile's look, pointing into the numbers JxlCodec passed.
struct Look {
  const float* white = nullptr;
  const float* toProPhoto = nullptr;
  const float* toSrgb = nullptr;
  float black = 0;
  float slope = 1;
  float radius = 0;
  float scale = 0;
  HueSatMap hueSat;
  HueSatMap table;
  const float* tone = nullptr;
  const float* gamma = nullptr;
  const float* decode = nullptr;
};

// Reads a look, or says it can't be read.
bool ParseLook(const std::vector<float>& v, Look* look) {
  if (v.size() < kLookMaps) return false;
  look->white = v.data() + kLookWhite;
  look->toProPhoto = v.data() + kLookToProPhoto;
  look->toSrgb = v.data() + kLookToSrgb;
  look->black = v[kLookRamp];
  look->slope = v[kLookRamp + 1];
  look->radius = v[kLookRamp + 2];
  look->scale = v[kLookRamp + 3];
  look->tone = v.data() + kLookTone;
  look->gamma = v.data() + kLookGamma;
  look->decode = v.data() + kLookDecode;
  size_t next = kLookMaps;
  auto map = [&v, &next](size_t at, HueSatMap* m) {
    m->hues = static_cast<int>(v[at]);
    m->saturations = static_cast<int>(v[at + 1]);
    m->values = static_cast<int>(v[at + 2]);
    m->encoded = v[at + 3] != 0;
    if (m->hues == 0) return true;
    if (m->hues < 1 || m->saturations < 2 || m->values < 1 || m->hues > kMaxMapSteps ||
        m->saturations > kMaxMapSteps || m->values > kMaxMapSteps) {
      return false;
    }
    size_t count = 3 * static_cast<size_t>(m->hues) * static_cast<size_t>(m->saturations) *
                   static_cast<size_t>(m->values);
    if (count > v.size() - next) return false;
    m->entries = v.data() + next;
    next += count;
    return true;
  };
  if (!map(kLookHueSatMap, &look->hueSat) || !map(kLookTable, &look->table)) return false;
  return next == v.size() && look->slope > 0;
}

// A look's table at x, as the DNG SDK's dng_1d_table: x held to 0..1, then linear between the
// table's entries.
float LookUp(const float* table, float x) {
  float y = Clamp01(x) * static_cast<float>(kLookTableSteps);
  size_t i = static_cast<size_t>(y);
  if (i > kLookTableSteps - 1) i = kLookTableSteps - 1;
  float f = y - static_cast<float>(i);
  return table[i] * (1.f - f) + table[i + 1] * f;
}

// A hue and saturation map on a linear ProPhoto RGB pixel, as the DNG SDK's
// RefBaselineHueSatMap: to hue, saturation and value; the map's shift and scales looked up
// bilinearly in hue and saturation, or with value steps trilinearly, the value sRGB-encoded where
// the map's are; the shift and scales applied; and back to RGB. As the SDK, an encoded map's value
// is decoded even where it has one value step.
void ApplyHueSatMap(const HueSatMap& m, const Look& look, float* rgb) {
  float r = rgb[0], g = rgb[1], b = rgb[2];
  float v = std::max(r, std::max(g, b));
  float gap = v - std::min(r, std::min(g, b));
  float h = 0, s = 0;
  if (gap > 0) {
    if (r == v) {
      h = (g - b) / gap;
      if (h < 0) h += 6;
    } else if (g == v) {
      h = 2 + (b - r) / gap;
    } else {
      h = 4 + (r - g) / gap;
    }
    s = gap / v;
  }
  const float hScale = m.hues < 2 ? 0.f : static_cast<float>(m.hues) * (1.f / 6.f);
  const float sScale = static_cast<float>(m.saturations - 1);
  const int hueStep = m.saturations;
  const int valueStep = m.hues * hueStep;
  float hScaled = h * hScale;
  float sScaled = s * sScale;
  int h0 = static_cast<int>(hScaled);
  int s0 = std::min(static_cast<int>(sScaled), m.saturations - 2);
  int h1 = h0 + 1;
  if (h0 >= m.hues - 1) {
    h0 = m.hues - 1;
    h1 = 0;
  }
  float hf1 = hScaled - static_cast<float>(h0), hf0 = 1.f - hf1;
  float sf1 = sScaled - static_cast<float>(s0), sf0 = 1.f - sf1;
  float vEncoded = v;
  float delta[3];
  if (m.values < 2) {
    const float* e00 = m.entries + 3 * (h0 * hueStep + s0);
    const float* e01 = e00 + 3 * (h1 - h0) * hueStep;
    for (int k = 0; k < 3; k++) {
      float near = hf0 * e00[k] + hf1 * e01[k];
      float far = hf0 * e00[k + 3] + hf1 * e01[k + 3];
      delta[k] = sf0 * near + sf1 * far;
    }
  } else {
    if (m.encoded) vEncoded = LookUp(look.gamma, v);
    float vScaled = vEncoded * static_cast<float>(m.values - 1);
    int v0 = std::min(static_cast<int>(vScaled), m.values - 2);
    float vf1 = vScaled - static_cast<float>(v0), vf0 = 1.f - vf1;
    const float* e00 = m.entries + 3 * (v0 * valueStep + h0 * hueStep + s0);
    const float* e01 = e00 + 3 * (h1 - h0) * hueStep;
    const float* e10 = e00 + 3 * valueStep;
    const float* e11 = e01 + 3 * valueStep;
    for (int k = 0; k < 3; k++) {
      float near = vf0 * (hf0 * e00[k] + hf1 * e01[k]) + vf1 * (hf0 * e10[k] + hf1 * e11[k]);
      float far = vf0 * (hf0 * e00[k + 3] + hf1 * e01[k + 3]) +
                  vf1 * (hf0 * e10[k + 3] + hf1 * e11[k + 3]);
      delta[k] = sf0 * near + sf1 * far;
    }
  }
  h += delta[0] * (6.f / 360.f);
  s = std::min(s * delta[1], 1.f);
  vEncoded = Clamp01(vEncoded * delta[2]);
  v = m.encoded ? LookUp(look.decode, vEncoded) : vEncoded;
  // Back to RGB, as the SDK's DNG_HSVtoRGB.
  if (s > 0 && std::isfinite(h)) {
    h = std::fmod(h, 6.f);
    if (h < 0) h += 6;
    int i = static_cast<int>(h);
    float f = h - static_cast<float>(i);
    float p = v * (1 - s), q = v * (1 - s * f), t = v * (1 - s * (1 - f));
    switch (i) {
      case 0: r = v; g = t; b = p; break;
      case 1: r = q; g = v; b = p; break;
      case 2: r = p; g = v; b = t; break;
      case 3: r = p; g = q; b = v; break;
      case 4: r = t; g = p; b = v; break;
      default: r = v; g = p; b = q; break;
    }
  } else {
    r = g = b = v;
  }
  rgb[0] = r;
  rgb[1] = g;
  rgb[2] = b;
}

// The tone curve on a pixel, as the DNG SDK's RefBaselineRGBTone: the largest and smallest
// values through the table, and the middle one where it lay between them.
void ApplyRgbTone(const float* tone, float* rgb) {
  float in[3] = {Clamp01(rgb[0]), Clamp01(rgb[1]), Clamp01(rgb[2])};
  int hi = 0, lo = 0;
  for (int c = 1; c < 3; c++) {
    if (in[c] > in[hi]) hi = c;
    if (in[c] < in[lo]) lo = c;
  }
  if (in[hi] == in[lo]) {
    for (int c = 0; c < 3; c++) rgb[c] = LookUp(tone, in[c]);
    return;
  }
  int mid = 3 - hi - lo;
  float top = LookUp(tone, in[hi]);
  float bottom = LookUp(tone, in[lo]);
  rgb[hi] = top;
  rgb[lo] = bottom;
  rgb[mid] = bottom + (top - bottom) * (in[mid] - in[lo]) / (in[hi] - in[lo]);
}

// Renders one pixel from its three linear camera values by a look, into ARGB_8888.
void RenderLook(const Look& look, const float* camera, uint8_t* pixel) {
  float a[3];
  for (int c = 0; c < 3; c++) a[c] = std::min(camera[c], look.white[c]);
  float rgb[3];
  const float* m = look.toProPhoto;
  for (int c = 0; c < 3; c++) {
    rgb[c] = Clamp01(m[c * 3] * a[0] + m[c * 3 + 1] * a[1] + m[c * 3 + 2] * a[2]);
  }
  if (look.hueSat.hues > 0) ApplyHueSatMap(look.hueSat, look, rgb);
  // The exposure ramp, as the SDK's dng_function_exposure_ramp.
  for (float& x : rgb) {
    if (x <= look.black - look.radius) {
      x = 0;
    } else if (x >= look.black + look.radius) {
      x = std::min((x - look.black) * look.slope, 1.f);
    } else {
      float y = x - (look.black - look.radius);
      x = look.scale * y * y;
    }
  }
  if (look.table.hues > 0) ApplyHueSatMap(look.table, look, rgb);
  ApplyRgbTone(look.tone, rgb);
  const float* n = look.toSrgb;
  for (int c = 0; c < 3; c++) {
    float x = Clamp01(n[c * 3] * rgb[0] + n[c * 3 + 1] * rgb[1] + n[c * 3 + 2] * rgb[2]);
    pixel[c] = static_cast<uint8_t>(Clamp01(LookUp(look.gamma, x)) * 255.f + 0.5f);
  }
  pixel[3] = 255;
}

// One pixel of linear raw samples as linear camera values: each plane through its black and
// white levels and its MapPolynomial.
void Linearize(const Development& d, const float* in, float* linear) {
  const float* r = d.recipe;
  for (int plane = 0; plane < 3; plane++) {
    float sample = in[plane];
    if (d.tableSize > 0) {
      // The stored integer, through the table.
      float stored = std::min(std::max(sample * d.tableScale + 0.5f, 0.f),
                              static_cast<float>(d.tableSize - 1));
      sample = d.table[static_cast<size_t>(stored)];
    }
    float x = Clamp01(sample * r[kRecipeScale + plane] + r[kRecipeOffset + plane]);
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
  // The profile's look, which renders each pixel in place of the matrix and tone table, or none.
  const Look* look;
  uint8_t* pixels;
  size_t stride;
  size_t outWidth;
  size_t outHeight;
};

// Finishes one pixel of a development from its linear camera values: by the look, or the matrix
// and tone table.
void Finish(const CfaDevelopment& d, const float* linear, uint8_t* pixel) {
  if (d.look != nullptr) {
    RenderLook(*d.look, linear, pixel);
  } else {
    Render(d.matrix, d.tone, d.toneSize, linear, pixel);
  }
}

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
    Finish(d, linear, out + j * 4);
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
    Finish(d, linear, out + j * 4);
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

// Demosaics the pixel at an active row and column from a band holding every row it reads, as
// DevelopCfaRow does.
void DemosaicAt(const CfaDevelopment& d, const Band& band, size_t y, size_t x, float* rgb) {
  ptrdiff_t last = static_cast<ptrdiff_t>(d.activeHeight) - 1;
  const uint16_t* around[5];
  size_t at = x - d.bandLeft;
  for (int k = 0; k < 5; k++) {
    ptrdiff_t r = static_cast<ptrdiff_t>(y) + k - 2;
    if (r < 0) r = -r;
    if (r > last) r = 2 * last - r;
    around[k] = band.samples.data() + (static_cast<size_t>(r) - band.top) * band.stride + 2 + at;
  }
  const int* sites = d.planes + ((y & 1) << 1);
  Demosaic(around, sites[x & 1], sites[(x + 1) & 1], rgb);
}

// Averages each colour in the block at an active row and column, as AverageCfaRow does.
void AverageAt(const CfaDevelopment& d, const Band& band, size_t y, size_t x, float* rgb) {
  uint64_t sums[3] = {0, 0, 0};
  uint64_t counts[3] = {0, 0, 0};
  for (size_t r = y; r < y + d.blockRows; r++) {
    const uint16_t* row = band.samples.data() + (r - band.top) * band.stride + 2 + (x - d.bandLeft);
    const int* sites = d.planes + ((r & 1) << 1);
    for (size_t c = 0; c < d.blockColumns; c++) {
      int plane = sites[(x + c) & 1];
      sums[plane] += row[c];
      counts[plane]++;
    }
  }
  for (int p = 0; p < 3; p++) {
    rgb[p] = static_cast<float>(static_cast<double>(sums[p]) / static_cast<double>(counts[p]) /
                                65535.0);
  }
}

// What a CFA development's corrections hold, as JxlCodec lays them out: records, each its kind,
// how many numbers follow, and those numbers. OpcodeList2's records are in its order.
constexpr int kCorrectInterleave = 1;
constexpr int kCorrectBadConstant = 2;
constexpr int kCorrectBadList = 3;
constexpr int kCorrectPolynomial = 4;
constexpr int kCorrectGainMap = 5;
constexpr int kCorrectWarp = 6;
constexpr int kCorrectVignette = 7;
constexpr int kCorrectWarp2 = 8;

// The most bad points or rectangles a list may hold, against a corrections array that lies.
constexpr size_t kMaxBadPixels = 1 << 20;

// How far FixBadPixelsList reaches from a bad pixel for good ones: the SDK's clustered sets.
constexpr int kBadReach = 4;

// FixBadPixelsConstant's or FixBadPixelsList's pixels, for OpcodeList1 (stored samples, image
// coordinates) or OpcodeList2 (linearized samples, active area coordinates).
struct BadPixels {
  int list;
  bool constant;
  uint32_t value;
  int phase;
  std::vector<std::pair<int64_t, int64_t>> points;
  std::vector<std::array<int64_t, 4>> rects;
};

// A GainMap opcode: its area, pitch and planes, and the map, in OpcodeList2.
struct GainMap {
  int64_t top, left, bottom, right;
  int64_t plane, planes, rowPitch, columnPitch;
  int64_t pointsV, pointsH;
  double spacingV, spacingH, originV, originH;
  int64_t mapPlanes;
  std::vector<float> gains;
};

// One step of OpcodeList2, in order.
struct Stage2Step {
  int kind;
  float polynomial[kPolynomialTerms];
  // The planes a polynomial maps: a CFA's one, or a linear raw's from plane on.
  int64_t plane = 0;
  int64_t planes = 1;
  GainMap gain;
  BadPixels bad;
};

// How many terms WarpRectilinear2's radial polynomial has: kr0 to kr14, in powers of r.
constexpr int kWarpTerms = 15;

// One plane of a warp: its radial polynomial in r, of which WarpRectilinear's kr0 to kr3 are
// the even terms; its tangential terms; and the squared radii its radial term is held between.
struct WarpPlane {
  double radial[kWarpTerms];
  double kt0;
  double kt1;
  double minR2;
  double maxR2;
};

// WarpRectilinear or WarpRectilinear2: each plane's model and the optical centre, 0 to 1 across
// and down. With reciprocal, the radial term is 1 over the polynomial. Where only its even terms
// are set, as WarpRectilinear's are, it is evaluated in r squared, as before WarpRectilinear2.
struct Warp {
  WarpPlane planes[3];
  bool reciprocal;
  bool even;
  double centreH;
  double centreV;
};

// FixVignetteRadial: k0 to k4 of its gain in r squared, and its optical centre, 0 to 1 across and
// down.
struct Vignette {
  double k[5];
  double centreH;
  double centreV;
};

// What a development corrects beyond the recipe.
struct Corrections {
  size_t rowFactor = 1;
  size_t columnFactor = 1;
  std::vector<BadPixels> list1;
  std::vector<Stage2Step> list2;
  // OpcodeList3: at most one warp, and the vignettes before it, on the cells it samples (or all
  // of them, without a warp, on the cells developed), and after it, on the pixels it gives.
  bool warp = false;
  Warp warpModel{};
  std::vector<Vignette> vignettesBefore;
  std::vector<Vignette> vignettesAfter;
};

// Reads the corrections, or says they can't be read.
bool ParseCorrections(const std::vector<float>& c, Corrections* out) {
  size_t at = 0;
  auto integer = [](float v) { return static_cast<int64_t>(std::llround(v)); };
  while (at < c.size()) {
    if (at + 2 > c.size()) return false;
    int kind = static_cast<int>(integer(c[at]));
    int64_t count = integer(c[at + 1]);
    at += 2;
    if (count < 0 || at + static_cast<size_t>(count) > c.size()) return false;
    const float* v = c.data() + at;
    size_t n = static_cast<size_t>(count);
    switch (kind) {
      case kCorrectInterleave:
        if (n != 2 || v[0] < 1 || v[1] < 1) return false;
        out->rowFactor = static_cast<size_t>(integer(v[0]));
        out->columnFactor = static_cast<size_t>(integer(v[1]));
        break;
      case kCorrectBadConstant: {
        if (n != 3) return false;
        BadPixels bad{};
        bad.list = static_cast<int>(integer(v[0]));
        bad.constant = true;
        bad.value = static_cast<uint32_t>(integer(v[1]));
        bad.phase = static_cast<int>(integer(v[2])) & 3;
        if (bad.list == 1) {
          out->list1.push_back(bad);
        } else {
          Stage2Step step{};
          step.kind = kind;
          step.bad = bad;
          out->list2.push_back(step);
        }
        break;
      }
      case kCorrectBadList: {
        if (n < 4) return false;
        BadPixels bad{};
        bad.list = static_cast<int>(integer(v[0]));
        bad.phase = static_cast<int>(integer(v[1])) & 3;
        int64_t points = integer(v[2]);
        int64_t rects = integer(v[3]);
        if (points < 0 || rects < 0 || static_cast<size_t>(points + rects) > kMaxBadPixels ||
            n != 4 + 2 * static_cast<size_t>(points) + 4 * static_cast<size_t>(rects)) {
          return false;
        }
        for (int64_t i = 0; i < points; i++) {
          bad.points.emplace_back(integer(v[4 + 2 * i]), integer(v[5 + 2 * i]));
        }
        const float* r = v + 4 + 2 * points;
        for (int64_t i = 0; i < rects; i++) {
          bad.rects.push_back({integer(r[4 * i]), integer(r[4 * i + 1]), integer(r[4 * i + 2]),
                               integer(r[4 * i + 3])});
        }
        if (bad.list == 1) {
          out->list1.push_back(bad);
        } else {
          Stage2Step step{};
          step.kind = kind;
          step.bad = bad;
          out->list2.push_back(step);
        }
        break;
      }
      case kCorrectPolynomial: {
        // A CFA's one plane, or a linear raw's planes before the terms.
        if (n != kPolynomialTerms && n != kPolynomialTerms + 2) return false;
        Stage2Step step{};
        step.kind = kind;
        const float* terms = v;
        if (n == kPolynomialTerms + 2) {
          step.plane = integer(v[0]);
          step.planes = integer(v[1]);
          if (step.plane < 0 || step.planes < 1) return false;
          terms = v + 2;
        }
        for (size_t i = 0; i < kPolynomialTerms; i++) step.polynomial[i] = terms[i];
        out->list2.push_back(step);
        break;
      }
      case kCorrectGainMap: {
        if (n < 15) return false;
        Stage2Step step{};
        step.kind = kind;
        GainMap& g = step.gain;
        g.top = integer(v[0]);
        g.left = integer(v[1]);
        g.bottom = integer(v[2]);
        g.right = integer(v[3]);
        g.plane = integer(v[4]);
        g.planes = integer(v[5]);
        g.rowPitch = integer(v[6]);
        g.columnPitch = integer(v[7]);
        g.pointsV = integer(v[8]);
        g.pointsH = integer(v[9]);
        g.spacingV = v[10];
        g.spacingH = v[11];
        g.originV = v[12];
        g.originH = v[13];
        g.mapPlanes = integer(v[14]);
        if (g.planes < 1 || g.rowPitch < 1 || g.columnPitch < 1 || g.pointsV < 1 ||
            g.pointsH < 1 || g.mapPlanes < 1 || !(g.spacingV > 0) || !(g.spacingH > 0) ||
            n != 15 + static_cast<size_t>(g.pointsV * g.pointsH * g.mapPlanes)) {
          return false;
        }
        // As the DNG SDK reads a map of one point a side.
        if (g.pointsV == 1) {
          g.spacingV = 1;
          g.originV = 0;
        }
        if (g.pointsH == 1) {
          g.spacingH = 1;
          g.originH = 0;
        }
        g.gains.assign(v + 15, v + n);
        out->list2.push_back(step);
        break;
      }
      case kCorrectWarp: {
        if (n != 20 || out->warp) return false;
        out->warp = true;
        Warp& w = out->warpModel;
        w = Warp{};
        w.even = true;
        for (int p = 0; p < 3; p++) {
          // kr0 to kr3 multiply r to the 0th, 2nd, 4th and 6th, as the DNG SDK holds them.
          for (int k = 0; k < 4; k++) w.planes[p].radial[2 * k] = v[p * 6 + k];
          w.planes[p].kt0 = v[p * 6 + 4];
          w.planes[p].kt1 = v[p * 6 + 5];
          w.planes[p].minR2 = 0;
          w.planes[p].maxR2 = 1;
        }
        w.centreH = v[18];
        w.centreV = v[19];
        break;
      }
      case kCorrectWarp2: {
        // Each plane's kr0 to kr14, kt0, kt1 and its valid radii, then the centre and whether
        // the radial term is a reciprocal.
        constexpr size_t kPlane = kWarpTerms + 4;
        if (n != 3 * kPlane + 3 || out->warp) return false;
        out->warp = true;
        Warp& w = out->warpModel;
        w = Warp{};
        w.reciprocal = v[3 * kPlane + 2] != 0;
        w.even = !w.reciprocal;
        for (int p = 0; p < 3; p++) {
          const float* q = v + p * kPlane;
          WarpPlane& plane = w.planes[p];
          for (int k = 0; k < kWarpTerms; k++) {
            plane.radial[k] = q[k];
            if (k % 2 == 1 && q[k] != 0) w.even = false;
          }
          plane.kt0 = q[kWarpTerms];
          plane.kt1 = q[kWarpTerms + 1];
          double minR = q[kWarpTerms + 2], maxR = q[kWarpTerms + 3];
          if (!(minR >= 0 && minR < maxR && maxR <= 1)) return false;
          plane.minR2 = minR * minR;
          plane.maxR2 = maxR * maxR;
        }
        w.centreH = v[3 * kPlane];
        w.centreV = v[3 * kPlane + 1];
        break;
      }
      case kCorrectVignette: {
        if (n != 7) return false;
        Vignette vignette{};
        for (int k = 0; k < 5; k++) vignette.k[k] = v[k];
        vignette.centreH = v[5];
        vignette.centreV = v[6];
        (out->warp ? out->vignettesAfter : out->vignettesBefore).push_back(vignette);
        break;
      }
      default:
        return false;
    }
    at += n;
  }
  return true;
}

// The stored index of image row (or column) i, with the image's rows stored interleaved in
// fields of every factor-th row, over the whole stored image, as the DNG SDK lays them.
size_t StoredIndex(size_t size, size_t factor, size_t i) {
  if (factor <= 1 || factor >= size) return i;
  size_t field = i % factor;
  return field * (size / factor) + std::min(field, size % factor) + i / factor;
}

// A rectangle of rows top..bottom and columns left..right, half open.
struct Area {
  int64_t top, left, bottom, right;
  bool Empty() const { return top >= bottom || left >= right; }
  int64_t Height() const { return bottom - top; }
  int64_t Width() const { return right - left; }
};

Area Grow(const Area& r, int64_t by) {
  return {r.top - by, r.left - by, r.bottom + by, r.right + by};
}

Area Intersect(const Area& a, const Area& b) {
  return {std::max(a.top, b.top), std::max(a.left, b.left), std::min(a.bottom, b.bottom),
          std::min(a.right, b.right)};
}

Area Union(const Area& a, const Area& b) {
  return {std::min(a.top, b.top), std::min(a.left, b.left), std::max(a.bottom, b.bottom),
          std::max(a.right, b.right)};
}

// Grows a rectangle by the reach of its bad pixels: kBadReach around it, and every bad
// rectangle near it whole, with kBadReach around that, since a rectangle is fixed in raster
// order from pixels fixed before.
Area GrowForBadPixels(Area r, const std::vector<const BadPixels*>& bad) {
  if (bad.empty()) return r;
  r = Grow(r, kBadReach);
  for (const BadPixels* b : bad) {
    for (const auto& q : b->rects) {
      Area rect{q[0], q[1], q[2], q[3]};
      if (!Intersect(Grow(rect, kBadReach), r).Empty()) r = Union(r, Grow(rect, kBadReach));
    }
  }
  return r;
}

// A buffer of 16-bit samples over a rectangle.
struct Plane16 {
  Area rect;
  std::vector<uint16_t> samples;
  uint16_t& At(int64_t row, int64_t column) {
    return samples[static_cast<size_t>((row - rect.top) * rect.Width() + column - rect.left)];
  }
  bool Holds(int64_t row, int64_t column) const {
    return row >= rect.top && row < rect.bottom && column >= rect.left && column < rect.right;
  }
};

bool IsGreenSite(int64_t row, int64_t column, int phase) {
  return ((row + column + phase + (phase >> 1)) & 1) == 0;
}

// FixBadPixelsConstant, as the DNG SDK does it: a sample equal to the constant takes the
// rounded mean of its good neighbours, the four diagonals for green and the four same-colour
// samples two away along rows and columns for red and blue. Past the image's edges the image
// repeats with a period of two, which keeps the CFA phase. The image is bounds.
void FixBadConstant(Plane16* p, const BadPixels& bad, const Area& fix, const Area& bounds) {
  static const int kGreen[4][2] = {{-1, -1}, {-1, 1}, {1, -1}, {1, 1}};
  static const int kOther[4][2] = {{-2, 0}, {2, 0}, {0, -2}, {0, 2}};
  std::vector<std::pair<int64_t, int64_t>> found;
  for (int64_t row = fix.top; row < fix.bottom; row++) {
    for (int64_t column = fix.left; column < fix.right; column++) {
      if (p->At(row, column) == bad.value) found.emplace_back(row, column);
    }
  }
  std::vector<uint16_t> fixed(found.size());
  for (size_t i = 0; i < found.size(); i++) {
    int64_t row = found[i].first, column = found[i].second;
    const int(*offsets)[2] = IsGreenSite(row, column, bad.phase) ? kGreen : kOther;
    uint32_t total = 0, count = 0;
    for (int k = 0; k < 4; k++) {
      int64_t r = row + offsets[k][0], c = column + offsets[k][1];
      while (r < bounds.top) r += 2;
      while (r >= bounds.bottom) r -= 2;
      while (c < bounds.left) c += 2;
      while (c >= bounds.right) c -= 2;
      if (!p->Holds(r, c)) continue;
      uint16_t value = p->At(r, c);
      if (value != bad.value) {
        total += value;
        count++;
      }
    }
    uint16_t original = p->At(row, column);
    fixed[i] = count == 0 ? original
               : count == 4 ? static_cast<uint16_t>((total + 2) >> 2)
                            : static_cast<uint16_t>((total + count / 2) / count);
  }
  // Each from the samples as they were, as the SDK reads from its source buffer.
  for (size_t i = 0; i < found.size(); i++) p->At(found[i].first, found[i].second) = fixed[i];
}

// FixBadPixelsList by the DNG SDK's clustered rule: each point, then each rectangle's pixels in
// raster order, takes the rounded mean of the good neighbours in the first of the SDK's offset
// sets that has any. A neighbour is good inside the image, not in a rectangle, and for a point,
// not listed. Red and blue skip the sets that start on an odd row offset. Only pixels in fix
// are fixed.
void FixBadList(Plane16* p, const BadPixels& bad, const Area& fix, const Area& bounds) {
  static const int kSets[8][8][2] = {
      {{-1, -1}, {-1, 1}, {1, -1}, {1, 1}},
      {{-2, 0}, {2, 0}, {0, -2}, {0, 2}},
      {{-2, -2}, {-2, 2}, {2, -2}, {2, 2}},
      {{-1, -3}, {-1, 3}, {1, -3}, {1, 3}, {-3, -1}, {-3, 1}, {3, -1}, {3, 1}},
      {{-4, 0}, {4, 0}, {0, -4}, {0, 4}},
      {{-3, -3}, {-3, 3}, {3, -3}, {3, 3}},
      {{-2, -4}, {-2, 4}, {2, -4}, {2, 4}, {-4, -2}, {-4, 2}, {4, -2}, {4, 2}},
      {{-4, -4}, {-4, 4}, {4, -4}, {4, 4}}};
  static const int kSizes[8] = {4, 4, 4, 8, 4, 4, 8, 4};
  auto inRect = [&bad](int64_t r, int64_t c) {
    for (const auto& q : bad.rects) {
      if (r >= q[0] && r < q[2] && c >= q[1] && c < q[3]) return true;
    }
    return false;
  };
  std::vector<std::pair<int64_t, int64_t>> listed(bad.points.begin(), bad.points.end());
  std::sort(listed.begin(), listed.end());
  auto isListed = [&listed](int64_t r, int64_t c) {
    return std::binary_search(listed.begin(), listed.end(), std::make_pair(r, c));
  };
  auto fixOne = [&](int64_t row, int64_t column, int sets, bool rect) {
    bool green = IsGreenSite(row, column, bad.phase);
    for (int s = 0; s < sets; s++) {
      if (!green && (kSets[s][0][0] & 1) != 0) continue;
      uint32_t total = 0, count = 0;
      for (int k = 0; k < kSizes[s]; k++) {
        int64_t r = row + kSets[s][k][0], c = column + kSets[s][k][1];
        if (r < bounds.top || r >= bounds.bottom || c < bounds.left || c >= bounds.right ||
            !p->Holds(r, c) || inRect(r, c) || (!rect && isListed(r, c))) {
          continue;
        }
        total += p->At(r, c);
        count++;
      }
      if (count > 0) {
        p->At(row, column) = static_cast<uint16_t>((total + count / 2) / count);
        return;
      }
    }
  };
  for (const auto& point : bad.points) {
    if (point.first >= fix.top && point.first < fix.bottom && point.second >= fix.left &&
        point.second < fix.right) {
      fixOne(point.first, point.second, 3, false);
    }
  }
  for (const auto& q : bad.rects) {
    for (int64_t r = std::max(q[0], fix.top); r < std::min(q[2], fix.bottom); r++) {
      for (int64_t c = std::max(q[1], fix.left); c < std::min(q[3], fix.right); c++) {
        fixOne(r, c, 8, true);
      }
    }
  }
}

void FixBad(Plane16* p, const BadPixels& bad, const Area& fix, const Area& bounds) {
  if (bad.constant) {
    FixBadConstant(p, bad, fix, bounds);
  } else {
    FixBadList(p, bad, fix, bounds);
  }
}

// The gain a GainMap gives at an active row and column: the map's points spaced across the
// active area, interpolated bilinearly at the pixel's centre and clamped to the map, as the DNG
// SDK's dng_gain_map_interpolator.
float GainAt(const GainMap& g, size_t activeHeight, size_t activeWidth, int64_t row,
             int64_t column, int64_t mapPlane) {
  auto locate = [](double f, int64_t points, int64_t* i0, int64_t* i1, double* fraction) {
    if (f <= 0) {
      *i0 = *i1 = 0;
      *fraction = 0;
    } else if (f >= static_cast<double>(points - 1)) {
      *i0 = *i1 = points - 1;
      *fraction = 0;
    } else {
      *i0 = static_cast<int64_t>(f);
      *i1 = *i0 + 1;
      *fraction = f - static_cast<double>(*i0);
    }
  };
  int64_t r0, r1, c0, c1;
  double fr, fc;
  locate(((row + 0.5) / static_cast<double>(activeHeight) - g.originV) / g.spacingV, g.pointsV,
         &r0, &r1, &fr);
  locate(((column + 0.5) / static_cast<double>(activeWidth) - g.originH) / g.spacingH,
         g.pointsH, &c0, &c1, &fc);
  auto at = [&g, mapPlane](int64_t r, int64_t c) {
    return static_cast<double>(g.gains[static_cast<size_t>((r * g.pointsH + c) * g.mapPlanes +
                                                           mapPlane)]);
  };
  double top = at(r0, c0) * (1 - fc) + at(r0, c1) * fc;
  double bottom = at(r1, c0) * (1 - fc) + at(r1, c1) * fc;
  return static_cast<float>(top * (1 - fr) + bottom * fr);
}

// Bicubic weights, Keys' kernel with a = -0.75, as the DNG SDK resamples a warp.
double Cubic(double t) {
  constexpr double a = -0.75;
  t = std::fabs(t);
  if (t <= 1) return ((a + 2) * t - (a + 3)) * t * t + 1;
  if (t < 2) return ((a * t - 5 * a) * t + 8 * a) * t - 4 * a;
  return 0;
}

// A warp plane's radial ratio at a squared radius, as the DNG SDK's EvaluateRatio: the radius
// held to its valid range, then the polynomial in r, or its reciprocal.
double WarpRatio(const Warp& w, const WarpPlane& p, double r2) {
  r2 = std::min(std::max(r2, p.minR2), p.maxR2);
  double poly = p.radial[kWarpTerms - 1];
  if (w.even) {
    for (int k = kWarpTerms - 3; k >= 0; k -= 2) poly = poly * r2 + p.radial[k];
  } else {
    double r = std::sqrt(r2);
    for (int k = kWarpTerms - 2; k >= 0; k--) poly = poly * r + p.radial[k];
  }
  return w.reciprocal ? 1 / poly : poly;
}

// FixVignetteRadial's gain at an active row and column, a pixel's or a block's: from the optical
// centre over the active area, at the pixel's centre, r normalized by the farthest corner, as
// the DNG SDK's FixVignetteRadial maps it; 1 + k0 r^2 + k1 r^4 + ... + k4 r^10.
float VignetteGain(const Vignette& v, int64_t activeHeight, int64_t activeWidth, double row,
                   double column) {
  double cx = static_cast<double>(activeWidth) * v.centreH;
  double cy = static_cast<double>(activeHeight) * v.centreV;
  double radius = std::hypot(std::max(cy, static_cast<double>(activeHeight) - cy),
                             std::max(cx, static_cast<double>(activeWidth) - cx));
  double y = (row + 0.5 - cy) / radius, x = (column + 0.5 - cx) / radius;
  double r2 = std::min(x * x + y * y, 1.0);
  double sum = 0;
  for (int k = 4; k >= 0; k--) sum = r2 * (v.k[k] + sum);
  return static_cast<float>(1 + sum);
}

// Each vignette in turn on a cell or pixel at an active row and column, each value held at 1 as
// the DNG SDK holds it.
void ApplyVignettes(const std::vector<Vignette>& vignettes, int64_t activeHeight,
                    int64_t activeWidth, double row, double column, float* rgb) {
  for (const Vignette& v : vignettes) {
    float gain = VignetteGain(v, activeHeight, activeWidth, row, column);
    for (int p = 0; p < 3; p++) rgb[p] = std::min(rgb[p] * gain, 1.f);
  }
}

// One stored tile being decoded into a gathered plane, for the callback libjxl calls from its
// threads: each sample goes to its image row and column, if the plane holds them.
struct GatherTile {
  Plane16* plane;
  // The image row of each stored row, and column of each stored column.
  const std::vector<int64_t>* imageRows;
  const std::vector<int64_t>* imageColumns;
  // The stored column and row at the tile's top left.
  size_t left;
  size_t top;
};

void OnGatherSamples(void* opaque, size_t x, size_t y, size_t count, const void* pixels) {
  const GatherTile& t = *static_cast<const GatherTile*>(opaque);
  size_t storedRow = t.top + y;
  if (storedRow >= t.imageRows->size()) return;
  int64_t row = (*t.imageRows)[storedRow];
  if (row < t.plane->rect.top || row >= t.plane->rect.bottom) return;
  const uint16_t* in = static_cast<const uint16_t*>(pixels);
  for (size_t i = 0; i < count; i++) {
    size_t storedColumn = t.left + x + i;
    if (storedColumn >= t.imageColumns->size()) break;
    int64_t column = (*t.imageColumns)[storedColumn];
    if (column >= t.plane->rect.left && column < t.plane->rect.right) {
      t.plane->At(row, column) = in[i];
    }
  }
}

// Decodes one stored tile, as DecodeCfaTile checks it, into a gathered plane.
bool DecodeGatherTile(const std::vector<uint8_t>& bytes, void* runner, const CfaDevelopment& d,
                      GatherTile* tile) {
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
  JxlBitDepth depth = {JXL_BIT_DEPTH_FROM_CODESTREAM, 0, 0};
  for (;;) {
    JxlDecoderStatus status = JxlDecoderProcessInput(decoder.get());
    switch (status) {
      case JXL_DEC_BASIC_INFO: {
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
        if (JxlDecoderSetImageOutCallback(decoder.get(), &format, OnGatherSamples, tile) !=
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

// A corrected part's stage 3, in active coordinates: the grid of cells, each a pixel at a sample
// size of 1 or a block from the crop's corner above it; the cells inside the active area, which
// a warp's samples are held to; and the cells the part reads, its own pixels without a warp and
// with one every cell its samples' taps reach. Then the warp's centre and radius.
struct Stage3Plan {
  Area valid;
  Area grid;
  double cx = 0;
  double cy = 0;
  double radius = 1;
};

// Where a plane samples for output pixel (i, j), in grid cells, as the DNG SDK maps a warp:
// from the pixel's position, or its block's centre, by the radial ratio and tangential terms.
void WarpSource(const CfaDevelopment& d, const Warp& w, const Stage3Plan& plan, int64_t i,
                int64_t j, int plane, double* u, double* v) {
  const int64_t s = static_cast<int64_t>(d.sample);
  double half = (static_cast<double>(s) - 1) / 2;
  double row = static_cast<double>(static_cast<int64_t>(d.cropRow) + i * s) + half;
  double column = static_cast<double>(static_cast<int64_t>(d.cropColumn) + j * s) + half;
  double x = (column - plan.cx) / plan.radius, y = (row - plan.cy) / plan.radius;
  double r2 = std::min(x * x + y * y, 1.0);
  const WarpPlane& p = w.planes[plane];
  double f = WarpRatio(w, p, r2);
  double xs = plan.cx + plan.radius * (x * f + p.kt1 * (r2 + 2 * x * x) + 2 * p.kt0 * x * y);
  double ys = plan.cy + plan.radius * (y * f + p.kt0 * (r2 + 2 * y * y) + 2 * p.kt1 * x * y);
  if (s == 1) {
    // As DNG SDK 1.7, a position past the image is held to its edge.
    xs = std::min(std::max(xs, 0.0), static_cast<double>(d.activeWidth - 1));
    ys = std::min(std::max(ys, 0.0), static_cast<double>(d.activeHeight - 1));
  }
  *u = (ys - static_cast<double>(d.cropRow) - half) / static_cast<double>(s);
  *v = (xs - static_cast<double>(d.cropColumn) - half) / static_cast<double>(s);
}

// Plans a corrected part's stage 3, or says its warp reads nothing inside the active area.
bool PlanStage3(const CfaDevelopment& d, const Corrections& fix, Stage3Plan* plan) {
  const int64_t aH = static_cast<int64_t>(d.activeHeight);
  const int64_t aW = static_cast<int64_t>(d.activeWidth);
  const int64_t s = static_cast<int64_t>(d.sample);
  const int64_t outH = static_cast<int64_t>(d.outHeight);
  const int64_t outW = static_cast<int64_t>(d.outWidth);
  const int64_t cropRow = static_cast<int64_t>(d.cropRow);
  const int64_t cropColumn = static_cast<int64_t>(d.cropColumn);
  // Without a warp, the output pixels themselves.
  plan->grid = Area{0, 0, outH, outW};
  auto floorDivide = [](int64_t a, int64_t b) { return a >= 0 ? a / b : -((-a + b - 1) / b); };
  plan->valid = s > 1 ? Area{-(cropRow / s), -(cropColumn / s),
                             floorDivide(aH - s - cropRow, s) + 1,
                             floorDivide(aW - s - cropColumn, s) + 1}
                      : Area{-cropRow, -cropColumn, aH - cropRow, aW - cropColumn};
  if (!fix.warp) return true;
  plan->cx = static_cast<double>(aW) * fix.warpModel.centreH;
  plan->cy = static_cast<double>(aH) * fix.warpModel.centreV;
  plan->radius = 0;
  for (double x : {0.0, static_cast<double>(aW)}) {
    for (double y : {0.0, static_cast<double>(aH)}) {
      plan->radius = std::max(plan->radius, std::hypot(x - plan->cx, y - plan->cy));
    }
  }
  // The warp is smooth, so the cells its edge samples reach hold all it samples inside: the
  // edge every few pixels, each plane, and the four taps of each sample.
  double minU = 1e300, maxU = -1e300, minV = 1e300, maxV = -1e300;
  auto reach = [&](int64_t i, int64_t j) {
    for (int p = 0; p < 3; p++) {
      double u, v;
      WarpSource(d, fix.warpModel, *plan, i, j, p, &u, &v);
      minU = std::min(minU, u);
      maxU = std::max(maxU, u);
      minV = std::min(minV, v);
      maxV = std::max(maxV, v);
    }
  };
  constexpr int64_t kEdgeStep = 4;
  for (int64_t j = 0; j < outW; j += kEdgeStep) {
    reach(0, j);
    reach(outH - 1, j);
  }
  for (int64_t i = 0; i < outH; i += kEdgeStep) {
    reach(i, 0);
    reach(i, outW - 1);
  }
  reach(0, outW - 1);
  reach(outH - 1, 0);
  reach(outH - 1, outW - 1);
  plan->grid = Intersect(Area{static_cast<int64_t>(std::floor(minU)) - 3,
                              static_cast<int64_t>(std::floor(minV)) - 3,
                              static_cast<int64_t>(std::floor(maxU)) + 4,
                              static_cast<int64_t>(std::floor(maxV)) + 4},
                         plan->valid);
  return !plan->grid.Empty();
}

// Finishes a corrected part from its stage-3 cells, cell(row, column, rgb) at a cell's active
// row and column: OpcodeList3's vignettes and warp, and finish(rgb, pixel) for each pixel of the
// bitmap. Without a warp, each output pixel is its own cell, a block moved back inside the active
// area at its edge. rows(count, task) runs task(r) for every r below count, in parallel.
template <typename Cell, typename Rows, typename Finish>
void RenderStage3(const CfaDevelopment& d, const Corrections& fix, const Stage3Plan& plan,
                  Cell cell, Rows rows, Finish finish) {
  const int64_t aH = static_cast<int64_t>(d.activeHeight);
  const int64_t aW = static_cast<int64_t>(d.activeWidth);
  const int64_t s = static_cast<int64_t>(d.sample);
  const int64_t outH = static_cast<int64_t>(d.outHeight);
  const int64_t outW = static_cast<int64_t>(d.outWidth);
  const int64_t cropRow = static_cast<int64_t>(d.cropRow);
  const int64_t cropColumn = static_cast<int64_t>(d.cropColumn);
  const double half = (static_cast<double>(s) - 1) / 2;
  if (!fix.warp) {
    const double blockHalfRows = (static_cast<double>(d.blockRows) - 1) / 2;
    const double blockHalfColumns = (static_cast<double>(d.blockColumns) - 1) / 2;
    rows(outH, [&](int64_t i) {
      uint8_t* out = d.pixels + i * d.stride;
      float rgb[3];
      int64_t row = static_cast<int64_t>(RowOf(d, static_cast<size_t>(i)));
      for (int64_t j = 0; j < outW; j++) {
        int64_t column = static_cast<int64_t>(ColumnOf(d, static_cast<size_t>(j)));
        cell(row, column, rgb);
        if (!fix.vignettesBefore.empty()) {
          ApplyVignettes(fix.vignettesBefore, aH, aW, static_cast<double>(row) + blockHalfRows,
                         static_cast<double>(column) + blockHalfColumns, rgb);
        }
        finish(rgb, out + j * 4);
      }
    });
    return;
  }
  const Area& grid = plan.grid;
  const Area& valid = plan.valid;
  const int64_t gw = grid.Width();
  std::vector<float> stage3(static_cast<size_t>(grid.Height() * gw * 3));
  rows(grid.Height(), [&](int64_t r) {
    float* out = stage3.data() + r * gw * 3;
    int64_t row = cropRow + (grid.top + r) * s;
    for (int64_t c = 0; c < gw; c++) {
      int64_t column = cropColumn + (grid.left + c) * s;
      cell(row, column, out + c * 3);
      if (!fix.vignettesBefore.empty()) {
        ApplyVignettes(fix.vignettesBefore, aH, aW, static_cast<double>(row) + half,
                       static_cast<double>(column) + half, out + c * 3);
      }
    }
  });
  rows(outH, [&](int64_t i) {
    uint8_t* out = d.pixels + i * d.stride;
    float rgb[3];
    for (int64_t j = 0; j < outW; j++) {
      for (int p = 0; p < 3; p++) {
        double u, v;
        WarpSource(d, fix.warpModel, plan, i, j, p, &u, &v);
        int64_t u0 = static_cast<int64_t>(std::floor(u));
        int64_t v0 = static_cast<int64_t>(std::floor(v));
        double total = 0;
        for (int a = -1; a <= 2; a++) {
          double wu = Cubic(u - static_cast<double>(u0 + a));
          int64_t gu = std::min(std::max(u0 + a, valid.top), valid.bottom - 1);
          gu = std::min(std::max(gu, grid.top), grid.bottom - 1);
          for (int b = -1; b <= 2; b++) {
            double wv = Cubic(v - static_cast<double>(v0 + b));
            int64_t gv = std::min(std::max(v0 + b, valid.left), valid.right - 1);
            gv = std::min(std::max(gv, grid.left), grid.right - 1);
            total += wu * wv * stage3[static_cast<size_t>(((gu - grid.top) * gw +
                                                           (gv - grid.left)) * 3 + p)];
          }
        }
        rgb[p] = Clamp01(static_cast<float>(total));
      }
      if (!fix.vignettesAfter.empty()) {
        ApplyVignettes(fix.vignettesAfter, aH, aW,
                       static_cast<double>(cropRow + i * s) + half,
                       static_cast<double>(cropColumn + j * s) + half, rgb);
      }
      finish(rgb, out + j * 4);
    }
  });
}

// Develops the part of a CFA raw its layout shows with corrections, gathering everything it
// reads at once rather than a row of tiles at a time: the stored tiles under it, through the
// interleave, with the margins OpcodeList1's and OpcodeList2's bad pixels, demosaicing and
// OpcodeList3's warp reach. So the part developed is kept small: JxlCodec's caller develops a
// large one a piece at a time. The development's tables are not used; the recipe's numbers are.
bool DevelopCfaGathered(JNIEnv* env, jobject tiles, jmethodID get, jclass bytesClass,
                        CfaDevelopment& d, const std::vector<jint>& layout,
                        const std::vector<float>& recipe, const Corrections& fix, void* runner,
                        std::chrono::steady_clock::time_point started) {
  const int64_t aH = static_cast<int64_t>(d.activeHeight);
  const int64_t aW = static_cast<int64_t>(d.activeWidth);
  const int64_t s = static_cast<int64_t>(d.sample);
  const Area active{0, 0, aH, aW};
  const int64_t cropRow = static_cast<int64_t>(d.cropRow);
  const int64_t cropColumn = static_cast<int64_t>(d.cropColumn);
  Stage3Plan plan;
  if (!PlanStage3(d, fix, &plan)) return false;
  const Area& grid = plan.grid;
  // The stage-2 samples the grid reads, white balanced: two around each pixel demosaiced, or
  // each block's samples; for the output pixels at the crop's edge, blocks moved back inside.
  Area quantized;
  if (s == 1) {
    quantized = Intersect(Grow(Area{cropRow + grid.top, cropColumn + grid.left,
                                    cropRow + grid.bottom, cropColumn + grid.right}, 2),
                          active);
  } else if (fix.warp) {
    quantized = Area{cropRow + grid.top * s, cropColumn + grid.left * s,
                     cropRow + grid.bottom * s, cropColumn + grid.right * s};
  } else {
    quantized = Area{static_cast<int64_t>(RowOf(d, 0)), static_cast<int64_t>(ColumnOf(d, 0)),
                     static_cast<int64_t>(RowOf(d, d.outHeight - 1) + d.blockRows),
                     static_cast<int64_t>(ColumnOf(d, d.outWidth - 1) + d.blockColumns)};
  }
  // OpcodeList2's bad pixels read around the samples they fix.
  std::vector<const BadPixels*> bad2;
  for (const Stage2Step& step : fix.list2) {
    if (step.kind == kCorrectBadConstant || step.kind == kCorrectBadList) bad2.push_back(&step.bad);
  }
  Area linear = Intersect(GrowForBadPixels(quantized, bad2), active);
  // OpcodeList1's, in the image's coordinates, which the stored samples are in.
  std::vector<const BadPixels*> bad1;
  for (const BadPixels& b : fix.list1) bad1.push_back(&b);
  const int64_t aTop = static_cast<int64_t>(d.activeTop);
  const int64_t aLeft = static_cast<int64_t>(d.activeLeft);
  const Area image{0, 0, static_cast<int64_t>(d.height), static_cast<int64_t>(d.width)};
  Area stored = Intersect(GrowForBadPixels(Area{linear.top + aTop, linear.left + aLeft,
                                                linear.bottom + aTop, linear.right + aLeft},
                                           bad1),
                          image);

  // The stored samples, gathered from every tile under them through the interleave.
  Plane16 raw{stored, std::vector<uint16_t>(static_cast<size_t>(stored.Height() * stored.Width()))};
  std::vector<int64_t> imageRows(d.height), imageColumns(d.width);
  for (size_t y = 0; y < d.height; y++) imageRows[StoredIndex(d.height, fix.rowFactor, y)] = y;
  for (size_t x = 0; x < d.width; x++) {
    imageColumns[StoredIndex(d.width, fix.columnFactor, x)] = x;
  }
  std::vector<char> rowTiles((d.height + d.tileHeight - 1) / d.tileHeight);
  std::vector<char> columnTiles(d.across);
  for (int64_t y = stored.top; y < stored.bottom; y++) {
    rowTiles[StoredIndex(d.height, fix.rowFactor, static_cast<size_t>(y)) / d.tileHeight] = 1;
  }
  for (int64_t x = stored.left; x < stored.right; x++) {
    columnTiles[StoredIndex(d.width, fix.columnFactor, static_cast<size_t>(x)) / d.tileWidth] =
        1;
  }
  std::vector<std::vector<uint8_t>> bytes;
  std::vector<GatherTile> targets;
  for (size_t b = 0; b < rowTiles.size(); b++) {
    if (!rowTiles[b]) continue;
    for (size_t t = 0; t < d.across; t++) {
      if (!columnTiles[t]) continue;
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
      targets.push_back(GatherTile{&raw, &imageRows, &imageColumns, t * d.tileWidth,
                                   b * d.tileHeight});
    }
  }
  std::atomic<bool> failed(false);
  if (targets.size() == 1) {
    failed = !DecodeGatherTile(bytes[0], runner, d, &targets[0]);
  } else {
    auto decode = [&](uint32_t i) {
      if (!failed && !DecodeGatherTile(bytes[i], nullptr, d, &targets[i])) failed = true;
    };
    RunInParallel(runner, static_cast<uint32_t>(targets.size()), &decode);
  }
  if (failed) return false;
  auto decoded = std::chrono::steady_clock::now();

  // OpcodeList1, on the stored samples.
  Area fixedRaw = Area{linear.top + aTop, linear.left + aLeft, linear.bottom + aTop,
                       linear.right + aLeft};
  for (const BadPixels& b : fix.list1) FixBad(&raw, b, fixedRaw, image);

  // Stage 2: linearized, black-subtracted and scaled, then OpcodeList2 in its order.
  const float* black = recipe.data() + kCfaBlack;
  const float* gains = recipe.data() + kCfaGains;
  const float* polynomial = recipe.data() + kCfaPolynomial;
  const float scale = recipe[kCfaScale];
  const size_t tableSize = layout.size() - kLayoutTable;
  const jint* table = layout.data() + kLayoutTable;
  const int64_t lw = linear.Width();
  std::vector<float> values(static_cast<size_t>(linear.Height() * lw));
  auto rows = [&](int64_t count, auto task) {
    auto run = [&](uint32_t k) {
      int64_t from = static_cast<int64_t>(k) * kRowsPerTask;
      for (int64_t r = from; r < std::min(count, from + static_cast<int64_t>(kRowsPerTask)); r++) {
        task(r);
      }
    };
    RunInParallel(runner, static_cast<uint32_t>((count + kRowsPerTask - 1) / kRowsPerTask), &run);
  };
  rows(linear.Height(), [&](int64_t r) {
    int64_t row = linear.top + r;
    for (int64_t c = 0; c < lw; c++) {
      int64_t column = linear.left + c;
      size_t x = raw.At(row + aTop, column + aLeft);
      float v = static_cast<float>(tableSize == 0 ? x : table[std::min(x, tableSize - 1)]);
      size_t site = static_cast<size_t>(((row & 1) << 1) | (column & 1));
      values[static_cast<size_t>(r * lw + c)] = Clamp01((v - black[site]) * scale);
    }
  });
  for (const Stage2Step& step : fix.list2) {
    if (step.kind == kCorrectPolynomial) {
      // A CFA's one plane.
      if (step.plane != 0) continue;
      rows(linear.Height(), [&](int64_t r) {
        float* row = values.data() + r * lw;
        for (int64_t c = 0; c < lw; c++) row[c] = Clamp01(Polynomial(step.polynomial, row[c]));
      });
    } else if (step.kind == kCorrectGainMap) {
      const GainMap& g = step.gain;
      // One plane, a CFA's; a map of more planes gives it its first.
      if (g.plane != 0) continue;
      int64_t top = std::max(g.top, linear.top);
      int64_t left = std::max(g.left, linear.left);
      // The area's rows and columns at its pitch, from its own top left.
      top = g.top + ((top - g.top + g.rowPitch - 1) / g.rowPitch) * g.rowPitch;
      left = g.left + ((left - g.left + g.columnPitch - 1) / g.columnPitch) * g.columnPitch;
      int64_t bottom = std::min(g.bottom, linear.bottom);
      int64_t right = std::min(g.right, linear.right);
      if (top >= bottom || left >= right) continue;
      int64_t count = (bottom - top + g.rowPitch - 1) / g.rowPitch;
      rows(count, [&](int64_t k) {
        int64_t row = top + k * g.rowPitch;
        float* out = values.data() + (row - linear.top) * lw;
        for (int64_t column = left; column < right; column += g.columnPitch) {
          float gain = GainAt(g, d.activeHeight, d.activeWidth, row, column, 0);
          float& v = out[column - linear.left];
          v = std::min(v * gain, 1.f);
        }
      });
    } else {
      // Bad pixels at this stage are fixed in 16 bits, as the DNG SDK holds stage 2.
      Plane16 q{linear, std::vector<uint16_t>(values.size())};
      for (size_t i = 0; i < values.size(); i++) {
        q.samples[i] = static_cast<uint16_t>(values[i] * 65535.f + 0.5f);
      }
      FixBad(&q, step.bad, quantized, active);
      for (size_t i = 0; i < values.size(); i++) values[i] = q.samples[i] / 65535.f;
    }
  }

  // White balanced, clipped at the camera's white, in 16 bits, as the band holds them, with
  // two columns reflected where the active area's edge is reached.
  Band band{};
  d.bandLeft = static_cast<size_t>(quantized.left);
  d.bandRight = static_cast<size_t>(quantized.right);
  band.stride = d.bandRight - d.bandLeft + 4;
  band.top = static_cast<size_t>(quantized.top);
  band.rows = static_cast<size_t>(quantized.Height());
  band.samples.assign(band.rows * band.stride, 0);
  rows(quantized.Height(), [&](int64_t r) {
    int64_t row = quantized.top + r;
    uint16_t* out = band.samples.data() + r * band.stride + 2;
    const float* in = values.data() + (row - linear.top) * lw + (quantized.left - linear.left);
    for (int64_t c = 0; c < quantized.Width(); c++) {
      int64_t column = quantized.left + c;
      size_t site = static_cast<size_t>(((row & 1) << 1) | (column & 1));
      float v = std::min(Clamp01(Polynomial(polynomial, in[c])) * gains[site], 1.f);
      out[c] = static_cast<uint16_t>(v * 65535.f + 0.5f);
    }
    if (s == 1) {
      size_t w = d.bandRight - d.bandLeft;
      if (d.bandLeft == 0) {
        out[-2] = out[2];
        out[-1] = out[1];
      }
      if (d.bandRight == d.activeWidth) {
        out[w] = out[w - 2];
        out[w + 1] = out[w - 3];
      }
    }
  });
  values = std::vector<float>();

  // The grid's cells, demosaiced or averaged; without a warp, the output itself.
  auto cell = [&](int64_t row, int64_t column, float* rgb) {
    if (s == 1) {
      DemosaicAt(d, band, static_cast<size_t>(row), static_cast<size_t>(column), rgb);
    } else {
      AverageAt(d, band, static_cast<size_t>(row), static_cast<size_t>(column), rgb);
    }
  };
  RenderStage3(d, fix, plan, cell, rows, [&d](const float* rgb, uint8_t* pixel) {
    Finish(d, rgb, pixel);
  });
  __android_log_print(ANDROID_LOG_DEBUG, kTag,
                      "Developed a %zux%zu CFA raw at 1/%zu with corrections from %zu tiles: "
                      "%lld ms decoding, %lld ms in all",
                      d.outWidth, d.outHeight, d.sample, targets.size(),
                      static_cast<long long>(std::chrono::duration_cast<std::chrono::milliseconds>(
                          decoded - started).count()),
                      MillisSince(started));
  return true;
}

// One stored tile of a linear raw being decoded into a gathered buffer of three floats a pixel,
// for the callback libjxl calls from its threads: each pixel goes to its image row and column,
// if the buffer holds them.
struct LinearGatherTile {
  float* values;
  Area rect;
  // The image row of each stored row, and column of each stored column.
  const std::vector<int64_t>* imageRows;
  const std::vector<int64_t>* imageColumns;
  // The stored column and row at the tile's top left.
  size_t left;
  size_t top;
};

void OnLinearGatherSamples(void* opaque, size_t x, size_t y, size_t count, const void* pixels) {
  const LinearGatherTile& t = *static_cast<const LinearGatherTile*>(opaque);
  size_t storedRow = t.top + y;
  if (storedRow >= t.imageRows->size()) return;
  int64_t row = (*t.imageRows)[storedRow];
  if (row < t.rect.top || row >= t.rect.bottom) return;
  const float* in = static_cast<const float*>(pixels);
  float* out = t.values + static_cast<size_t>((row - t.rect.top) * t.rect.Width() * 3);
  for (size_t i = 0; i < count; i++) {
    size_t storedColumn = t.left + x + i;
    if (storedColumn >= t.imageColumns->size()) break;
    int64_t column = (*t.imageColumns)[storedColumn];
    if (column >= t.rect.left && column < t.rect.right) {
      std::memcpy(out + (column - t.rect.left) * 3, in + i * 3, 3 * sizeof(float));
    }
  }
}

// Decodes one stored tile of a linear raw into a gathered buffer, as floats in the codestream's
// own colour encoding as DecodeLinear decodes one, and as stored, whatever orientation the
// codestream gives. A tile covers its part of the image, and may be padded past it, but not past
// the tile. With a runner it is decoded on the runner's threads; without, on the calling thread.
bool DecodeLinearGatherTile(const std::vector<uint8_t>& bytes, void* runner,
                            const CfaDevelopment& d, LinearGatherTile* tile) {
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
  JxlPixelFormat format = {3, JXL_TYPE_FLOAT, JXL_NATIVE_ENDIAN, 0};
  for (;;) {
    JxlDecoderStatus status = JxlDecoderProcessInput(decoder.get());
    switch (status) {
      case JXL_DEC_BASIC_INFO: {
        size_t width = std::min(d.tileWidth, d.width - tile->left);
        size_t height = std::min(d.tileHeight, d.height - tile->top);
        if (JxlDecoderGetBasicInfo(decoder.get(), &info) != JXL_DEC_SUCCESS ||
            info.num_color_channels != 3 || info.xsize < width || info.xsize > d.tileWidth ||
            info.ysize < height || info.ysize > d.tileHeight) {
          __android_log_print(ANDROID_LOG_WARN, kTag, "Not a linear raw tile this develops");
          return false;
        }
        break;
      }
      case JXL_DEC_COLOR_ENCODING:
        if (!KeepOwnEncoding(decoder.get(), info)) return false;
        break;
      case JXL_DEC_NEED_IMAGE_OUT_BUFFER:
        if (JxlDecoderSetImageOutCallback(decoder.get(), &format, OnLinearGatherSamples, tile) !=
            JXL_DEC_SUCCESS) {
          return false;
        }
        break;
      case JXL_DEC_FULL_IMAGE:
        return true;
      default:
        __android_log_print(ANDROID_LOG_DEBUG, kTag, "Unable to decode a linear raw tile: %d",
                            status);
        return false;
    }
  }
}

// Develops the part of a linear raw its layout shows with corrections, gathering everything it
// reads at once, as DevelopCfaGathered does a CFA raw's: the stored tiles under it, through the
// interleave; linearized as DevelopPixel linearizes, and put through OpcodeList2 in its order;
// each pixel, or at a sample size above 1 each block's mean, through OpcodeList3; and the colour
// matrix and tone table. The development's geometry is d's; its recipe and table, linear's.
bool DevelopLinearGathered(JNIEnv* env, jobject tiles, jmethodID get, jclass bytesClass,
                           CfaDevelopment& d, const Development& linear, const Corrections& fix,
                           void* runner, std::chrono::steady_clock::time_point started) {
  const int64_t aH = static_cast<int64_t>(d.activeHeight);
  const int64_t aW = static_cast<int64_t>(d.activeWidth);
  const int64_t s = static_cast<int64_t>(d.sample);
  const Area active{0, 0, aH, aW};
  const int64_t cropRow = static_cast<int64_t>(d.cropRow);
  const int64_t cropColumn = static_cast<int64_t>(d.cropColumn);
  if (!fix.list1.empty()) return false;
  Stage3Plan plan;
  if (!PlanStage3(d, fix, &plan)) return false;
  const Area& grid = plan.grid;
  // The stage-2 values the grid's cells read: each one's pixel or block; for the output pixels
  // at the crop's edge, blocks moved back inside.
  Area quantized;
  if (s == 1) {
    quantized = Intersect(Area{cropRow + grid.top, cropColumn + grid.left,
                               cropRow + grid.bottom, cropColumn + grid.right},
                          active);
  } else if (fix.warp) {
    quantized = Area{cropRow + grid.top * s, cropColumn + grid.left * s,
                     cropRow + grid.bottom * s, cropColumn + grid.right * s};
  } else {
    quantized = Area{static_cast<int64_t>(RowOf(d, 0)), static_cast<int64_t>(ColumnOf(d, 0)),
                     static_cast<int64_t>(RowOf(d, d.outHeight - 1) + d.blockRows),
                     static_cast<int64_t>(ColumnOf(d, d.outWidth - 1) + d.blockColumns)};
  }
  if (quantized.Empty()) return false;
  const int64_t aTop = static_cast<int64_t>(d.activeTop);
  const int64_t aLeft = static_cast<int64_t>(d.activeLeft);
  const Area stored{quantized.top + aTop, quantized.left + aLeft, quantized.bottom + aTop,
                    quantized.right + aLeft};
  const int64_t qw = quantized.Width();

  // The stored samples, gathered from every tile under them through the interleave, three
  // floats a pixel, then worked on where they are.
  std::vector<float> values(static_cast<size_t>(quantized.Height() * qw * 3));
  std::vector<int64_t> imageRows(d.height), imageColumns(d.width);
  for (size_t y = 0; y < d.height; y++) imageRows[StoredIndex(d.height, fix.rowFactor, y)] = y;
  for (size_t x = 0; x < d.width; x++) {
    imageColumns[StoredIndex(d.width, fix.columnFactor, x)] = x;
  }
  std::vector<char> rowTiles((d.height + d.tileHeight - 1) / d.tileHeight);
  std::vector<char> columnTiles(d.across);
  for (int64_t y = stored.top; y < stored.bottom; y++) {
    rowTiles[StoredIndex(d.height, fix.rowFactor, static_cast<size_t>(y)) / d.tileHeight] = 1;
  }
  for (int64_t x = stored.left; x < stored.right; x++) {
    columnTiles[StoredIndex(d.width, fix.columnFactor, static_cast<size_t>(x)) / d.tileWidth] =
        1;
  }
  std::vector<std::vector<uint8_t>> bytes;
  std::vector<LinearGatherTile> targets;
  for (size_t b = 0; b < rowTiles.size(); b++) {
    if (!rowTiles[b]) continue;
    for (size_t t = 0; t < d.across; t++) {
      if (!columnTiles[t]) continue;
      jobject element = env->CallObjectMethod(tiles, get, static_cast<jint>(b * d.across + t));
      if (env->ExceptionCheck()) return false;
      if (element == nullptr || !env->IsInstanceOf(element, bytesClass)) {
        __android_log_print(ANDROID_LOG_WARN, kTag, "A linear raw tile is missing");
        return false;
      }
      jbyteArray array = static_cast<jbyteArray>(element);
      jsize length = env->GetArrayLength(array);
      bytes.emplace_back(static_cast<size_t>(length));
      env->GetByteArrayRegion(array, 0, length, reinterpret_cast<jbyte*>(bytes.back().data()));
      env->DeleteLocalRef(element);
      targets.push_back(LinearGatherTile{values.data(), stored, &imageRows, &imageColumns,
                                         t * d.tileWidth, b * d.tileHeight});
    }
  }
  std::atomic<bool> failed(false);
  if (targets.size() == 1) {
    failed = !DecodeLinearGatherTile(bytes[0], runner, d, &targets[0]);
  } else {
    auto decode = [&](uint32_t i) {
      if (!failed && !DecodeLinearGatherTile(bytes[i], nullptr, d, &targets[i])) failed = true;
    };
    RunInParallel(runner, static_cast<uint32_t>(targets.size()), &decode);
  }
  if (failed) return false;
  bytes.clear();
  auto decoded = std::chrono::steady_clock::now();

  auto rows = [&](int64_t count, auto task) {
    auto run = [&](uint32_t k) {
      int64_t from = static_cast<int64_t>(k) * kRowsPerTask;
      for (int64_t r = from; r < std::min(count, from + static_cast<int64_t>(kRowsPerTask)); r++) {
        task(r);
      }
    };
    RunInParallel(runner, static_cast<uint32_t>((count + kRowsPerTask - 1) / kRowsPerTask), &run);
  };
  // Stage 2: each plane through the table, its levels and the recipe's polynomial.
  rows(quantized.Height(), [&](int64_t r) {
    float* row = values.data() + r * qw * 3;
    float out[3];
    for (int64_t c = 0; c < qw; c++) {
      Linearize(linear, row + c * 3, out);
      std::memcpy(row + c * 3, out, sizeof(out));
    }
  });
  // OpcodeList2, in its order, each step on its planes.
  for (const Stage2Step& step : fix.list2) {
    if (step.kind == kCorrectPolynomial) {
      int64_t first = step.plane, end = std::min<int64_t>(step.plane + step.planes, 3);
      rows(quantized.Height(), [&](int64_t r) {
        float* row = values.data() + r * qw * 3;
        for (int64_t c = 0; c < qw; c++) {
          for (int64_t p = first; p < end; p++) {
            row[c * 3 + p] = Clamp01(Polynomial(step.polynomial, row[c * 3 + p]));
          }
        }
      });
    } else if (step.kind == kCorrectGainMap) {
      const GainMap& g = step.gain;
      int64_t first = std::max<int64_t>(g.plane, 0), end = std::min<int64_t>(g.plane + g.planes, 3);
      if (first >= end) continue;
      int64_t top = std::max(g.top, quantized.top);
      int64_t left = std::max(g.left, quantized.left);
      // The area's rows and columns at its pitch, from its own top left.
      top = g.top + ((top - g.top + g.rowPitch - 1) / g.rowPitch) * g.rowPitch;
      left = g.left + ((left - g.left + g.columnPitch - 1) / g.columnPitch) * g.columnPitch;
      int64_t bottom = std::min(g.bottom, quantized.bottom);
      int64_t right = std::min(g.right, quantized.right);
      if (top >= bottom || left >= right) continue;
      int64_t count = (bottom - top + g.rowPitch - 1) / g.rowPitch;
      rows(count, [&](int64_t k) {
        int64_t row = top + k * g.rowPitch;
        float* out = values.data() + (row - quantized.top) * qw * 3;
        for (int64_t column = left; column < right; column += g.columnPitch) {
          for (int64_t p = first; p < end; p++) {
            // As the DNG SDK, plane p takes the map's plane p, or its last.
            float gain = GainAt(g, d.activeHeight, d.activeWidth, row, column,
                                std::min(p, g.mapPlanes - 1));
            float& v = out[(column - quantized.left) * 3 + p];
            v = std::min(v * gain, 1.f);
          }
        }
      });
    } else {
      // Bad pixels are fixed on a Bayer CFA alone.
      return false;
    }
  }

  // The grid's cells: a pixel, or a block's mean.
  auto cell = [&](int64_t row, int64_t column, float* rgb) {
    if (s == 1) {
      std::memcpy(rgb, values.data() + ((row - quantized.top) * qw + column - quantized.left) * 3,
                  3 * sizeof(float));
      return;
    }
    double sums[3] = {0, 0, 0};
    for (int64_t r = row; r < row + static_cast<int64_t>(d.blockRows); r++) {
      const float* in = values.data() + ((r - quantized.top) * qw + column - quantized.left) * 3;
      for (size_t c = 0; c < d.blockColumns; c++) {
        sums[0] += in[c * 3];
        sums[1] += in[c * 3 + 1];
        sums[2] += in[c * 3 + 2];
      }
    }
    double count = static_cast<double>(d.blockRows * d.blockColumns);
    for (int p = 0; p < 3; p++) rgb[p] = static_cast<float>(sums[p] / count);
  };
  d.matrix = linear.recipe + kRecipeMatrix;
  d.tone = linear.recipe + kRecipeTone;
  d.toneSize = linear.toneSize;
  RenderStage3(d, fix, plan, cell, rows, [&d](const float* rgb, uint8_t* pixel) {
    Finish(d, rgb, pixel);
  });
  __android_log_print(ANDROID_LOG_DEBUG, kTag,
                      "Developed a %zux%zu linear raw at 1/%zu with corrections from %zu tiles: "
                      "%lld ms decoding, %lld ms in all",
                      d.outWidth, d.outHeight, d.sample, targets.size(),
                      static_cast<long long>(std::chrono::duration_cast<std::chrono::milliseconds>(
                          decoded - started).count()),
                      MillisSince(started));
  return true;
}

// Where each value of a corrected linear development's layout is, as JxlCodec lays it out: the
// first twelve of a CFA development's, from the image's size to the part shown.
constexpr size_t kLinearLayoutSize = kLayoutPlanes;

// Develops the part of a linear raw its layout shows into the bitmap with corrections: see
// JxlCodec.developLinearRaw.
bool DevelopLinearCorrected(JNIEnv* env, jobject tiles, jintArray layoutArray,
                            jfloatArray recipeArray, jfloatArray linearizationArray,
                            jfloatArray correctionsArray, jfloatArray lookArray, jobject bitmap,
                            jint sampleSize) {
  auto started = std::chrono::steady_clock::now();
  jsize layoutSize = env->GetArrayLength(layoutArray);
  jsize recipeSize = env->GetArrayLength(recipeArray);
  if (sampleSize < 1 || layoutSize != static_cast<jsize>(kLinearLayoutSize) ||
      recipeSize < static_cast<jsize>(kRecipeTone + 2)) {
    __android_log_print(ANDROID_LOG_WARN, kTag, "The layout or recipe does not suit a linear raw");
    return false;
  }
  std::vector<jint> layout(static_cast<size_t>(layoutSize));
  env->GetIntArrayRegion(layoutArray, 0, layoutSize, layout.data());
  for (jint value : layout) {
    if (value < 0) return false;
  }
  std::vector<float> recipe(static_cast<size_t>(recipeSize));
  env->GetFloatArrayRegion(recipeArray, 0, recipeSize, recipe.data());
  Development linear{};
  linear.recipe = recipe.data();
  linear.toneSize = recipe.size() - kRecipeTone;
  std::vector<float> table;
  if (linearizationArray != nullptr) {
    jsize size = env->GetArrayLength(linearizationArray);
    if (size < 2 || size > static_cast<jsize>(kSampleValues + 1)) return false;
    table.resize(static_cast<size_t>(size));
    env->GetFloatArrayRegion(linearizationArray, 0, size, table.data());
    linear.tableScale = table[0];
    linear.table = table.data() + 1;
    linear.tableSize = table.size() - 1;
  }
  Corrections corrections;
  std::vector<float> numbers(static_cast<size_t>(env->GetArrayLength(correctionsArray)));
  env->GetFloatArrayRegion(correctionsArray, 0, static_cast<jsize>(numbers.size()),
                           numbers.data());
  if (!ParseCorrections(numbers, &corrections)) {
    __android_log_print(ANDROID_LOG_WARN, kTag, "The corrections do not suit a linear raw");
    return false;
  }
  std::vector<float> lookNumbers;
  Look look;
  if (lookArray != nullptr) {
    lookNumbers.resize(static_cast<size_t>(env->GetArrayLength(lookArray)));
    env->GetFloatArrayRegion(lookArray, 0, static_cast<jsize>(lookNumbers.size()),
                             lookNumbers.data());
    if (!ParseLook(lookNumbers, &look)) {
      __android_log_print(ANDROID_LOG_WARN, kTag, "The look can't be read");
      return false;
    }
  }
  CfaDevelopment d{};
  d.look = lookArray != nullptr ? &look : nullptr;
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
  if (d.width == 0 || d.height == 0 || d.tileWidth == 0 || d.tileHeight == 0 ||
      d.activeBottom > d.height || d.activeRight > d.width || d.activeTop >= d.activeBottom ||
      d.activeLeft >= d.activeRight || cropTop < d.activeTop || cropLeft < d.activeLeft ||
      cropBottom > d.activeBottom || cropRight > d.activeRight || cropTop >= cropBottom ||
      cropLeft >= cropRight) {
    __android_log_print(ANDROID_LOG_WARN, kTag, "Not a linear raw layout this develops");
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

  jclass listClass = env->FindClass("java/util/List");
  jclass bytesClass = env->FindClass("[B");
  if (listClass == nullptr || bytesClass == nullptr) return false;
  jmethodID get = env->GetMethodID(listClass, "get", "(I)Ljava/lang/Object;");
  jmethodID size = env->GetMethodID(listClass, "size", "()I");
  if (get == nullptr || size == nullptr) return false;
  jint count = env->CallIntMethod(tiles, size);
  if (env->ExceptionCheck() || count < 0 || static_cast<size_t>(count) != d.across * down) {
    __android_log_print(ANDROID_LOG_WARN, kTag, "The tiles do not cover the linear raw");
    return false;
  }
  LockedBitmap locked(env, bitmap);
  if (!locked.ok() || locked.info().format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
      locked.info().width != d.outWidth || locked.info().height != d.outHeight) {
    __android_log_print(ANDROID_LOG_WARN, kTag, "The bitmap does not suit the linear raw");
    return false;
  }
  d.pixels = locked.pixels();
  d.stride = locked.info().stride;
  JxlResizableParallelRunnerPtr runner = JxlResizableParallelRunnerMake(nullptr);
  if (!runner) return false;
  unsigned threads = std::min(kMaxThreads, std::max(1u, std::thread::hardware_concurrency()));
  JxlResizableParallelRunnerSetThreads(runner.get(), threads);
  return DevelopLinearGathered(env, tiles, get, bytesClass, d, linear, corrections, runner.get(),
                               started);
}

// Develops the part of a CFA raw its layout shows into the bitmap, with corrections if there
// are any: see JxlCodec.developCfaRaw.
bool DevelopCfa(JNIEnv* env, jobject tiles, jintArray layoutArray, jfloatArray recipeArray,
                jfloatArray correctionsArray, jfloatArray lookArray, jobject bitmap,
                jint sampleSize) {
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
  Corrections corrections;
  bool corrected = false;
  if (correctionsArray != nullptr) {
    std::vector<float> numbers(static_cast<size_t>(env->GetArrayLength(correctionsArray)));
    env->GetFloatArrayRegion(correctionsArray, 0, static_cast<jsize>(numbers.size()),
                             numbers.data());
    if (!ParseCorrections(numbers, &corrections)) {
      __android_log_print(ANDROID_LOG_WARN, kTag, "The corrections do not suit a CFA raw");
      return false;
    }
    corrected = !numbers.empty();
  }
  std::vector<float> lookNumbers;
  Look look;
  if (lookArray != nullptr) {
    lookNumbers.resize(static_cast<size_t>(env->GetArrayLength(lookArray)));
    env->GetFloatArrayRegion(lookArray, 0, static_cast<jsize>(lookNumbers.size()),
                             lookNumbers.data());
    if (!ParseLook(lookNumbers, &look)) {
      __android_log_print(ANDROID_LOG_WARN, kTag, "The look can't be read");
      return false;
    }
  }
  CfaDevelopment d{};
  d.look = lookArray != nullptr ? &look : nullptr;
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

  if (corrected) {
    JxlResizableParallelRunnerPtr runner = JxlResizableParallelRunnerMake(nullptr);
    if (!runner) return false;
    unsigned threads = std::min(kMaxThreads, std::max(1u, std::thread::hardware_concurrency()));
    JxlResizableParallelRunnerSetThreads(runner.get(), threads);
    return DevelopCfaGathered(env, tiles, get, bytesClass, d, layout, recipe, corrections,
                              runner.get(), started);
  }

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
    JNIEnv* env, jclass, jbyteArray tile, jfloatArray recipe, jfloatArray linearization,
    jobject bitmap, jint sampleSize) {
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
  std::vector<float> table;
  if (linearization != nullptr) {
    jsize size = env->GetArrayLength(linearization);
    if (size < 2 || size > static_cast<jsize>(kSampleValues + 1)) return JNI_FALSE;
    table.resize(static_cast<size_t>(size));
    env->GetFloatArrayRegion(linearization, 0, size, table.data());
    development.tableScale = table[0];
    development.table = table.data() + 1;
    development.tableSize = table.size() - 1;
  }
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
    return DevelopCfa(env, tiles, layout, recipe, nullptr, nullptr, bitmap, sampleSize)
               ? JNI_TRUE
               : JNI_FALSE;
  } catch (const std::bad_alloc&) {
    // As Java's own, so the library tries again at a smaller size.
    if (!env->ExceptionCheck()) {
      jclass error = env->FindClass("java/lang/OutOfMemoryError");
      if (error != nullptr) env->ThrowNew(error, "Out of memory developing a CFA raw");
    }
    return JNI_FALSE;
  }
}

JNIEXPORT jboolean JNICALL Java_com_xlythe_view_camera_jxl_JxlCodec_nativeDevelopCorrectedCfa(
    JNIEnv* env, jclass, jobject tiles, jintArray layout, jfloatArray recipe,
    jfloatArray corrections, jobject bitmap, jint sampleSize) {
  try {
    return DevelopCfa(env, tiles, layout, recipe, corrections, nullptr, bitmap, sampleSize)
               ? JNI_TRUE
               : JNI_FALSE;
  } catch (const std::bad_alloc&) {
    if (!env->ExceptionCheck()) {
      jclass error = env->FindClass("java/lang/OutOfMemoryError");
      if (error != nullptr) env->ThrowNew(error, "Out of memory developing a CFA raw");
    }
    return JNI_FALSE;
  }
}

JNIEXPORT jboolean JNICALL Java_com_xlythe_view_camera_jxl_JxlCodec_nativeDevelopCorrectedLinear(
    JNIEnv* env, jclass, jobject tiles, jintArray layout, jfloatArray recipe,
    jfloatArray linearization, jfloatArray corrections, jobject bitmap, jint sampleSize) {
  try {
    return DevelopLinearCorrected(env, tiles, layout, recipe, linearization, corrections,
                                  nullptr, bitmap, sampleSize)
               ? JNI_TRUE
               : JNI_FALSE;
  } catch (const std::bad_alloc&) {
    if (!env->ExceptionCheck()) {
      jclass error = env->FindClass("java/lang/OutOfMemoryError");
      if (error != nullptr) env->ThrowNew(error, "Out of memory developing a linear raw");
    }
    return JNI_FALSE;
  }
}

JNIEXPORT jboolean JNICALL Java_com_xlythe_view_camera_jxl_JxlCodec_nativeDevelopLookLinear(
    JNIEnv* env, jclass, jobject tiles, jintArray layout, jfloatArray recipe,
    jfloatArray linearization, jfloatArray corrections, jfloatArray look, jobject bitmap,
    jint sampleSize) {
  try {
    return DevelopLinearCorrected(env, tiles, layout, recipe, linearization, corrections, look,
                                  bitmap, sampleSize)
               ? JNI_TRUE
               : JNI_FALSE;
  } catch (const std::bad_alloc&) {
    if (!env->ExceptionCheck()) {
      jclass error = env->FindClass("java/lang/OutOfMemoryError");
      if (error != nullptr) env->ThrowNew(error, "Out of memory developing a linear raw");
    }
    return JNI_FALSE;
  }
}

JNIEXPORT jboolean JNICALL Java_com_xlythe_view_camera_jxl_JxlCodec_nativeDevelopLookCfa(
    JNIEnv* env, jclass, jobject tiles, jintArray layout, jfloatArray recipe,
    jfloatArray corrections, jfloatArray look, jobject bitmap, jint sampleSize) {
  try {
    return DevelopCfa(env, tiles, layout, recipe, corrections, look, bitmap, sampleSize)
               ? JNI_TRUE
               : JNI_FALSE;
  } catch (const std::bad_alloc&) {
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
