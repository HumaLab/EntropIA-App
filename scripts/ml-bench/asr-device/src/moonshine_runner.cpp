// T4/S3: Moonshine streaming tiny-es five-graph runner for Android arm64.
//
// Mirrors scripts/ml-bench/asr/moonshine_onnx.py exactly:
//   frontend streaming (chunks of 32000 samples, states carried, whole-clip
//   mode over the padded clip) -> windowed encoder (H=96 past, LOOK=16
//   lookahead withheld as unstable, BLOCK=128 new frames per window;
//   whole-utterance fallback when n <= H+LOOK) -> adapter (pos_offset=0)
//   -> cross_kv -> decoder_kv greedy loop with KV cache (BOS=1, EOS=2,
//   MAX_TOKENS=448).
//
// Outputs one JSON line to stdout with token IDs + timings. The host decodes
// IDs with the same tokenizer.json as the desktop bench (parity = same IDs).
// Only dependency at runtime is libonnxruntime.so (official 1.32.0 Android
// AAR, same ORT version as the desktop bench). No sherpa dependency:
// sherpa-onnx's offline recognizer only supports the classic Moonshine
// layout (preprocessor/encoder/uncached/cached decoder + tokens.txt), not
// this streaming five-graph export, so it cannot drive these exact graphs.

#include <algorithm>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <iostream>
#include <sstream>
#include <string>
#include <vector>

#include "onnxruntime_cxx_api.h"

namespace {

constexpr int kChunkSamples = 32000;  // frontend chunk (multiple of 640)
constexpr int kFrameSamples = 320;    // 1 feature frame = 320 samples @16kHz
constexpr int kMaxPos = 4096;         // adapter positions = 82 s per segment
constexpr int kMaxTokens = 448;
constexpr int kBos = 1;
constexpr int kEos = 2;
// Windowed-encoder recipe from the export README (mirrors moonshine_onnx.py).
constexpr int kH = 96;    // total_left_context: past frames re-fed per window
constexpr int kLook = 16;  // total_lookahead: trailing frames withheld
constexpr int kBlock = 128;  // new frames per window (~2.6 s)

double Now() {
  using namespace std::chrono;
  return duration_cast<duration<double>>(steady_clock::now().time_since_epoch())
      .count();
}

// Minimal WAV reader: PCM16 mono 16 kHz only (all bench inputs are stored so).
bool ReadWavMono16k(const std::string& path, std::vector<float>& out,
                    std::string& err) {
  std::ifstream f(path, std::ios::binary);
  if (!f) {
    err = "cannot open " + path;
    return false;
  }
  char riff[12];
  f.read(riff, 12);
  if (f.gcount() != 12 || std::memcmp(riff, "RIFF", 4) != 0 ||
      std::memcmp(riff + 8, "WAVE", 4) != 0) {
    err = "not a RIFF/WAVE file: " + path;
    return false;
  }
  int audio_format = 0, channels = 0, sample_rate = 0, bits = 0;
  std::vector<int16_t> pcm;
  bool have_fmt = false, have_data = false;
  while (f && !have_data) {
    char chunk[8];
    f.read(chunk, 8);
    if (f.gcount() != 8) break;
    uint32_t size = 0;
    std::memcpy(&size, chunk + 4, 4);
    std::vector<char> buf(size);
    f.read(buf.data(), size);
    if ((size & 1) && f) f.get();  // pad byte
    if (std::memcmp(chunk, "fmt ", 4) == 0 && size >= 16) {
      std::memcpy(&audio_format, buf.data(), 2);
      std::memcpy(&channels, buf.data() + 2, 2);
      std::memcpy(&sample_rate, buf.data() + 4, 4);
      std::memcpy(&bits, buf.data() + 14, 2);
      have_fmt = true;
    } else if (std::memcmp(chunk, "data", 4) == 0) {
      if (!have_fmt) {
        err = "data before fmt in " + path;
        return false;
      }
      if (audio_format != 1 || channels != 1 || sample_rate != 16000 ||
          bits != 16) {
        std::ostringstream os;
        os << "need PCM16 mono 16kHz, got fmt=" << audio_format
           << " ch=" << channels << " sr=" << sample_rate << " bits=" << bits
           << " in " << path;
        err = os.str();
        return false;
      }
      pcm.resize(size / 2);
      std::memcpy(pcm.data(), buf.data(), pcm.size() * 2);
      have_data = true;
    }
  }
  if (!have_data) {
    err = "no data chunk in " + path;
    return false;
  }
  out.resize(pcm.size());
  for (size_t i = 0; i < pcm.size(); ++i) out[i] = pcm[i] / 32768.0f;
  return true;
}

struct Sessions {
  Ort::Env env{ORT_LOGGING_LEVEL_WARNING, "moonshine-device"};
  Ort::SessionOptions opts;
  Ort::Session frontend{nullptr};
  Ort::Session encoder{nullptr};
  Ort::Session adapter{nullptr};
  Ort::Session cross_kv{nullptr};
  Ort::Session decoder{nullptr};
  Ort::MemoryInfo mem{nullptr};

  Sessions(const std::string& dir, int threads, double& load_s) : mem(Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault)) {
    double t0 = Now();
    opts.SetIntraOpNumThreads(threads);
    opts.SetInterOpNumThreads(1);
    auto load = [&](const char* name) {
      return Ort::Session(env, (dir + "/" + name).c_str(), opts);
    };
    frontend = load("frontend.onnx");  // fp32 only by design
    encoder = load("encoder_int8.onnx");
    adapter = load("adapter_int8.onnx");
    cross_kv = load("cross_kv_int8.onnx");
    decoder = load("decoder_kv_int8.onnx");
    load_s = Now() - t0;
  }
};

std::vector<float> EncodeWhole(Sessions& s, const float* feats, int64_t n) {
  std::array<int64_t, 3> shape{1, n, 320};
  Ort::Value in = Ort::Value::CreateTensor<float>(
      s.mem, const_cast<float*>(feats), (size_t)(n * 320), shape.data(), 3);
  const char* in_names[] = {"features"};
  const char* out_names[] = {"encoded"};
  std::vector<Ort::Value> out =
      s.encoder.Run(Ort::RunOptions{nullptr}, in_names, &in, 1, out_names, 1);
  float* p = out[0].GetTensorMutableData<float>();
  return std::vector<float>(p, p + (size_t)(n * 320));
}

// Sliding-window encoder: frame t is emitted once feature frame t+LOOK is
// seen, encoded from features[t-H, t+LOOK). Byte-identical recipe to
// MoonshineStreamingONNX._encode_windowed in moonshine_onnx.py.
std::vector<float> EncodeWindowed(Sessions& s, const std::vector<float>& feats,
                                 int64_t n, int& n_windows) {
  if (n <= kH + kLook) {
    ++n_windows;
    return EncodeWhole(s, feats.data(), n);
  }
  std::vector<float> out((size_t)n * 320);
  int64_t e = 0;
  while (e < n) {
    int64_t target = std::min<int64_t>(n, e + kBlock + kLook);
    int64_t st = e - kH > 0 ? e - kH : 0;
    int64_t wlen = target - st;
    std::vector<float> win((size_t)wlen * 320);
    std::memcpy(win.data(), feats.data() + (size_t)st * 320,
                (size_t)wlen * 320 * sizeof(float));
    std::vector<float> enc = EncodeWhole(s, win.data(), wlen);
    ++n_windows;
    int64_t lo = e - st;
    int64_t hi = (target == n) ? wlen : wlen - kLook;
    if (hi <= lo) break;  // must not happen; guards against stalling
    int64_t cnt = hi - lo;
    std::memcpy(out.data() + (size_t)e * 320, enc.data() + (size_t)lo * 320,
                (size_t)cnt * 320 * sizeof(float));
    e += cnt;
  }
  return out;
}

}  // namespace

int main(int argc, char** argv) {
  std::string model_dir, wav;
  int threads = 1;
  for (int i = 1; i < argc; ++i) {
    std::string a = argv[i];
    auto val = [&](const char* p) { return a.substr(std::strlen(p)); };
    if (a.rfind("--model-dir=", 0) == 0)
      model_dir = val("--model-dir=");
    else if (a.rfind("--wav=", 0) == 0)
      wav = val("--wav=");
    else if (a.rfind("--threads=", 0) == 0)
      threads = std::stoi(val("--threads="));
    else {
      std::cerr << "unknown arg: " << a << "\n";
      return 2;
    }
  }
  if (model_dir.empty() || wav.empty() || threads < 1) {
    std::cerr << "usage: moonshine-runner --model-dir=DIR --wav=FILE "
                 "[--threads=N]\n";
    return 2;
  }
  try {
    double load_s = 0;
    Sessions s(model_dir, threads, load_s);

    std::vector<float> audio;
    std::string err;
    if (!ReadWavMono16k(wav, audio, err)) {
      std::cerr << err << "\n";
      return 1;
    }
    int64_t n = (int64_t)audio.size();
    double audio_s = n / 16000.0;

    // ---- frontend (streaming, states carried over padded clip) ----
    double t0 = Now();
    int64_t padded = ((n + kChunkSamples - 1) / kChunkSamples) * kChunkSamples;
    audio.resize((size_t)padded, 0.0f);
    std::vector<float> sample_buffer(79, 0.0f);
    std::vector<int64_t> sample_len(1, 0);
    std::vector<float> conv1_buffer((size_t)320 * 4, 0.0f);
    std::vector<float> conv2_buffer((size_t)640 * 4, 0.0f);
    std::vector<int64_t> frame_count(1, 0);
    std::vector<float> feats_all;
    const char* fe_in[] = {"audio_chunk", "sample_buffer", "sample_len",
                           "conv1_buffer", "conv2_buffer", "frame_count"};
    const char* fe_out[] = {"features", "sample_buffer_out", "sample_len_out",
                            "conv1_buffer_out", "conv2_buffer_out",
                            "frame_count_out"};
    int64_t want_frames = (n + kFrameSamples - 1) / kFrameSamples;
    for (int64_t off = 0; off < padded; off += kChunkSamples) {
      std::array<int64_t, 2> ashape{1, kChunkSamples};
      std::array<int64_t, 2> sbshape{1, (int64_t)sample_buffer.size()};
      std::array<int64_t, 1> slshape{1};
      std::array<int64_t, 3> c1shape{1, 320, 4};
      std::array<int64_t, 3> c2shape{1, 640, 4};
      std::array<int64_t, 1> fcshape{1};
      Ort::Value inv[6] = {
          Ort::Value::CreateTensor<float>(s.mem, audio.data() + off,
                                          kChunkSamples, ashape.data(), 2),
          Ort::Value::CreateTensor<float>(s.mem, sample_buffer.data(),
                                          sample_buffer.size(), sbshape.data(),
                                          2),
          Ort::Value::CreateTensor<int64_t>(s.mem, sample_len.data(), 1,
                                            slshape.data(), 1),
          Ort::Value::CreateTensor<float>(s.mem, conv1_buffer.data(),
                                          conv1_buffer.size(), c1shape.data(),
                                          3),
          Ort::Value::CreateTensor<float>(s.mem, conv2_buffer.data(),
                                          conv2_buffer.size(), c2shape.data(),
                                          3),
          Ort::Value::CreateTensor<int64_t>(s.mem, frame_count.data(), 1,
                                            fcshape.data(), 1)};
      std::vector<Ort::Value> out = s.frontend.Run(
          Ort::RunOptions{nullptr}, fe_in, inv, 6, fe_out, 6);
      auto fi = out[0].GetTensorTypeAndShapeInfo();
      int64_t t = fi.GetShape()[1];
      float* fp = out[0].GetTensorMutableData<float>();
      feats_all.insert(feats_all.end(), fp, fp + (size_t)t * 320);
      auto grab_f = [&](int idx, std::vector<float>& v) {
        auto info = out[idx].GetTensorTypeAndShapeInfo();
        size_t cnt = 1;
        for (int64_t d : info.GetShape()) cnt *= (size_t)d;
        v.assign(out[idx].GetTensorMutableData<float>(),
                 out[idx].GetTensorMutableData<float>() + cnt);
      };
      auto grab_i = [&](int idx, std::vector<int64_t>& v) {
        auto info = out[idx].GetTensorTypeAndShapeInfo();
        size_t cnt = 1;
        for (int64_t d : info.GetShape()) cnt *= (size_t)d;
        v.assign(out[idx].GetTensorMutableData<int64_t>(),
                 out[idx].GetTensorMutableData<int64_t>() + cnt);
      };
      grab_f(1, sample_buffer);
      grab_i(2, sample_len);
      grab_f(3, conv1_buffer);
      grab_f(4, conv2_buffer);
      grab_i(5, frame_count);
    }
    feats_all.resize((size_t)want_frames * 320);
    double t_frontend = Now() - t0;

    if (want_frames > kMaxPos) {
      std::cerr << "frames " << want_frames << " > MAX_POS " << kMaxPos
                << "\n";
      return 1;
    }

    // ---- windowed encoder ----
    t0 = Now();
    int n_windows = 0;
    std::vector<float> enc =
        EncodeWindowed(s, feats_all, want_frames, n_windows);
    double t_encode = Now() - t0;

    // ---- adapter + cross_kv ----
    t0 = Now();
    std::array<int64_t, 3> eshape{1, want_frames, 320};
    int64_t pos0 = 0;
    std::array<int64_t, 1> pshape{1};
    Ort::Value ad_in[2] = {
        Ort::Value::CreateTensor<float>(s.mem, enc.data(),
                                        (size_t)want_frames * 320,
                                        eshape.data(), 3),
        Ort::Value::CreateTensor<int64_t>(s.mem, &pos0, 1, pshape.data(), 1)};
    const char* ad_in_n[] = {"encoded", "pos_offset"};
    const char* ad_out_n[] = {"memory"};
    std::vector<Ort::Value> ad_out = s.adapter.Run(
        Ort::RunOptions{nullptr}, ad_in_n, ad_in, 2, ad_out_n, 1);
    float* mem_ptr = ad_out[0].GetTensorMutableData<float>();
    size_t mem_n = (size_t)want_frames * 320;
    std::array<int64_t, 3> mshape{1, want_frames, 320};
    Ort::Value ck_in = Ort::Value::CreateTensor<float>(
        s.mem, mem_ptr, mem_n, mshape.data(), 3);
    const char* ck_in_n[] = {"memory"};
    const char* ck_out_n[] = {"k_cross", "v_cross"};
    std::vector<Ort::Value> ck_out = s.cross_kv.Run(
        Ort::RunOptions{nullptr}, ck_in_n, &ck_in, 1, ck_out_n, 2);
    auto ck_info = ck_out[0].GetTensorTypeAndShapeInfo();
    size_t kv_n = 1;
    for (int64_t d : ck_info.GetShape()) kv_n *= (size_t)d;
    std::vector<float> k_cross(ck_out[0].GetTensorMutableData<float>(),
                               ck_out[0].GetTensorMutableData<float>() + kv_n);
    std::vector<float> v_cross(ck_out[1].GetTensorMutableData<float>(),
                               ck_out[1].GetTensorMutableData<float>() + kv_n);
    std::vector<int64_t> kv_shape = ck_info.GetShape();  // [6,1,8,T,40]
    double t_adapter_cross = Now() - t0;

    // ---- greedy decode with KV cache ----
    t0 = Now();
    const char* dec_in_n[] = {"token", "k_self", "v_self", "out_k_cross",
                              "out_v_cross"};
    const char* dec_out_n[] = {"logits", "out_k_self", "out_v_self",
                               "out_k_cross", "out_v_cross"};
    std::vector<float> k_self;  // [6,1,8,C,40], C grows
    std::vector<float> v_self;
    int64_t cache = 0;
    std::vector<int64_t> ids;
    ids.reserve(128);
    int64_t token = kBos;
    bool truncated = false;
    const int64_t vocab = 12288;
    for (int step = 0; step < kMaxTokens; ++step) {
      std::array<int64_t, 2> tshape{1, 1};
      std::array<int64_t, 5> cshape{6, 1, 8, cache, 40};
      Ort::Value dv[5] = {
          Ort::Value::CreateTensor<int64_t>(s.mem, &token, 1, tshape.data(),
                                            2),
          Ort::Value::CreateTensor<float>(s.mem, k_self.data(),
                                          (size_t)6 * 8 * cache * 40,
                                          cshape.data(), 5),
          Ort::Value::CreateTensor<float>(s.mem, v_self.data(),
                                          (size_t)6 * 8 * cache * 40,
                                          cshape.data(), 5),
          Ort::Value::CreateTensor<float>(s.mem, k_cross.data(), kv_n,
                                          kv_shape.data(), 5),
          Ort::Value::CreateTensor<float>(s.mem, v_cross.data(), kv_n,
                                          kv_shape.data(), 5)};
      std::vector<Ort::Value> dout = s.decoder.Run(
          Ort::RunOptions{nullptr}, dec_in_n, dv, 5, dec_out_n, 5);
      float* logits = dout[0].GetTensorMutableData<float>();
      int64_t best = 0;
      for (int64_t i = 1; i < vocab; ++i)
        if (logits[i] > logits[best]) best = i;
      auto o1 = dout[1].GetTensorTypeAndShapeInfo();
      size_t n1 = 1;
      for (int64_t d : o1.GetShape()) n1 *= (size_t)d;
      k_self.assign(dout[1].GetTensorMutableData<float>(),
                    dout[1].GetTensorMutableData<float>() + n1);
      v_self.assign(dout[2].GetTensorMutableData<float>(),
                    dout[2].GetTensorMutableData<float>() + n1);
      cache = o1.GetShape()[3];
      token = best;
      if (token == kEos) break;
      ids.push_back(token);
      if (step == kMaxTokens - 1) truncated = true;
    }
    double t_decode = Now() - t0;

    std::ostringstream os;
    os << "{\"ids\":[";
    for (size_t i = 0; i < ids.size(); ++i)
      os << (i ? "," : "") << ids[i];
    os << "],\"n_tokens\":" << ids.size()
       << ",\"truncated\":" << (truncated ? "true" : "false")
       << ",\"audio_s\":" << audio_s << ",\"load_s\":" << load_s
       << ",\"t_frontend\":" << t_frontend << ",\"t_encode\":" << t_encode
       << ",\"t_adapter_cross\":" << t_adapter_cross
       << ",\"t_decode\":" << t_decode << ",\"threads\":" << threads
       << ",\"n_windows\":" << n_windows << "}";
    std::cout << os.str() << "\n";
    return 0;
  } catch (const Ort::Exception& e) {
    std::cerr << "ORT error: " << e.what() << " code " << e.GetOrtErrorCode()
              << "\n";
    return 1;
  } catch (const std::exception& e) {
    std::cerr << "error: " << e.what() << "\n";
    return 1;
  }
}
