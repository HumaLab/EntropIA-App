#!/usr/bin/env python3
"""T1/S1: Moonshine streaming tiny-es five-graph ONNX driver (ship-path runtime).

Drives the Masterx/moonshine-streaming-tiny-es-ONNX graphs with onnxruntime CPU
(the same ORT EP the phone build would use):
  frontend (streaming conv, fp32 only) -> encoder -> adapter -> cross_kv
  -> decoder_kv (autoregressive greedy loop with KV cache).

Short audio (test utterances, silence probes): frontend runs streaming over the
whole clip (states carried across 640-sample-multiple chunks); the encoder runs
once over the full feature sequence (whole-utterance mode, the configuration
the export README verifies token-for-token against transformers); adapter uses
pos_offset=0; the decoder greeds until EOS.

Long audio (~5 min clips): split at the oracle pause boundaries written by
fetch_data.py (data/longform/boundaries.json) into <=80 s segments
(4096 positions = 82 s per segment), transcribe each segment independently
(frontend states reset, = energy-endpointer segmentation in deployment) and
join with spaces. This is the deployment-realistic streaming handling; the
alternative (full 5 min attention in one encoder pass) would OOM and does not
match the 82 s position limit.

Threading: intra_op=threads, inter_op=1 for every graph (same count for all
models in the bench).
"""
from __future__ import annotations

import json
from pathlib import Path

import numpy as np
import onnxruntime as ort
from tokenizers import Tokenizer

FRAME_SAMPLES = 320  # 1 feature frame = 320 samples @16kHz = 20 ms
CHUNK_SAMPLES = 32000  # frontend chunk (multiple of 640)
MAX_POS = 4096  # adapter positions = 82 s per segment
MAX_TOKENS = 448


class MoonshineStreamingONNX:
    def __init__(self, model_dir: str | Path, quant: str = "int8",
                 threads: int = 4) -> None:
        d = Path(model_dir)
        suffix = "_int8" if quant == "int8" else ""
        opts = ort.SessionOptions()
        opts.inter_op_num_threads = 1
        opts.intra_op_num_threads = threads

        def load(name: str) -> ort.InferenceSession:
            p = d / name
            assert p.exists(), p
            return ort.InferenceSession(str(p), sess_options=opts,
                                        providers=["CPUExecutionProvider"])

        self.frontend = load("frontend.onnx")  # fp32 only by design
        self.encoder = load(f"encoder{suffix}.onnx")
        self.adapter = load(f"adapter{suffix}.onnx")
        self.cross_kv = load(f"cross_kv{suffix}.onnx")
        self.decoder = load(f"decoder_kv{suffix}.onnx")
        self.quant = quant

        cfg = json.loads((d / "streaming_config.json").read_text())
        self.bos = int(cfg["bos_id"])
        self.eos = int(cfg["eos_id"])
        self.tok = Tokenizer.from_file(str(d / "tokenizer.json"))

    def _frontend(self, audio: np.ndarray) -> np.ndarray:
        n = len(audio)
        pad = (-n) % CHUNK_SAMPLES
        if pad:
            audio = np.concatenate([audio, np.zeros(pad, dtype=np.float32)])
        names_in = [i.name for i in self.frontend.get_inputs()]
        names_out = [o.name for o in self.frontend.get_outputs()]
        # init streaming states: zeros with shapes from streaming_config order
        state = {
            "sample_buffer": np.zeros((1, 79), np.float32),
            "sample_len": np.zeros((1,), np.int64),
            "conv1_buffer": np.zeros((1, 320, 4), np.float32),
            "conv2_buffer": np.zeros((1, 640, 4), np.float32),
            "frame_count": np.zeros((1,), np.int64),
        }
        feats: list[np.ndarray] = []
        for off in range(0, len(audio), CHUNK_SAMPLES):
            feed = {"audio_chunk": audio[off:off + CHUNK_SAMPLES][None, :]}
            feed.update(state)
            outs = self.frontend.run(names_out, feed)
            feats.append(outs[0][0])  # [T, 320]
            state = dict(zip(names_in[1:], outs[1:]))
        feats_all = np.concatenate(feats, axis=0)
        want = int(np.ceil(n / FRAME_SAMPLES))
        return np.ascontiguousarray(feats_all[:want])

    H = 96  # total_left_context: past frames re-fed per window
    LOOK = 16  # total_lookahead: trailing frames withheld as unstable
    BLOCK = 128  # new frames per window (~2.6 s)

    def _encode_windowed(self, feats: np.ndarray) -> np.ndarray:
        """Sliding-window encoder (README recipe): flat memory.

        Frame t is emitted once feature frame t+LOOK is seen, encoded from
        features[t-H, t+LOOK). Verified token-for-token vs whole-utterance
        _encode() on dev utterances (see README verification note)."""
        n = len(feats)
        if n <= self.H + self.LOOK:
            return self._encode_whole(feats)
        out = np.empty_like(feats)
        e = 0
        while e < n:
            target = min(n, e + self.BLOCK + self.LOOK)
            s = max(0, e - self.H)
            win = feats[s:target]
            enc = self._encode_whole(win)
            # stable rows of this window: [e, target-LOOK), unless flushing
            lo = e - s
            hi = len(win) if target == n else len(win) - self.LOOK
            if hi > lo:
                out[e:e + (hi - lo)] = enc[lo:hi]
                e += hi - lo
            else:
                break
        return np.ascontiguousarray(out[:e])

    def _encode_whole(self, feats: np.ndarray) -> np.ndarray:
        enc = self.encoder.run(
            None, {"features": feats[None, :, :].astype(np.float32)})[0]
        return np.ascontiguousarray(enc[0])

    def _encode(self, feats: np.ndarray) -> np.ndarray:
        return self._encode_windowed(feats)

    def transcribe(self, audio: np.ndarray) -> tuple[str, dict]:
        """Returns (text, info). info has n_tokens + truncated flag."""
        audio = np.ascontiguousarray(audio, dtype=np.float32)
        feats = self._frontend(audio)
        assert len(feats) <= MAX_POS, f"{len(feats)} frames > {MAX_POS}"
        memory = self.adapter.run(
            None, {"encoded": self._encode(feats)[None, :, :],
                   "pos_offset": np.array([0], dtype=np.int64)})[0]
        k_cross, v_cross = self.cross_kv.run(None, {"memory": memory})
        k_self = np.zeros((6, 1, 8, 0, 40), np.float32)
        v_self = np.zeros((6, 1, 8, 0, 40), np.float32)
        ids: list[int] = []
        token = self.bos
        truncated = False
        for _ in range(MAX_TOKENS):
            logits, k_self, v_self, _, _ = self.decoder.run(
                None, {"token": np.array([[token]], dtype=np.int64),
                       "k_self": k_self, "v_self": v_self,
                       "out_k_cross": k_cross, "out_v_cross": v_cross})
            token = int(np.argmax(logits[0, 0]))
            if token == self.eos:
                break
            ids.append(token)
        else:
            truncated = True
        return self.tok.decode(ids), {"n_tokens": len(ids),
                                      "truncated": truncated}
