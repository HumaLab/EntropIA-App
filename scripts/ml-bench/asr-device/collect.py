#!/usr/bin/env python3
"""T4/S3: collect device logs -> results.json + results_table.md.

Reads raw/ (adb-pulled device outputs) + staging refs; decodes Moonshine
token IDs with the desktop tokenizer.json (parity = same IDs => same text);
WER via asr/score.py normalization; DER via diar/diar_common.py.
Usage: python3 -I collect.py
"""
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

ASR = Path("/tmp/entropia-ml/asr")
RAW = ASR / "device-results" / "raw"
STAGE = ASR / "device-work" / "staging"
OUT = ASR / "device-results"
HERE = Path(__file__).resolve().parent

sys.path.insert(0, str(HERE.parent / "asr"))
sys.path.insert(0, str(HERE.parent / "diar"))
from score import normalize, wer_cer  # noqa: E402
from diar_common import der, read_rttm, write_rttm  # noqa: E402
from tokenizers import Tokenizer  # noqa: E402

THREADS = (1, 2, 4)


def parse_time(p: Path) -> dict:
    d: dict = {}
    if not p.exists():
        return d
    for line in p.read_text(errors="replace").splitlines():
        m = re.match(r"Real time \(s\):\s+([\d.]+)", line)
        if m:
            d["wall_s"] = float(m.group(1))
        m = re.match(r"Max RSS \(KiB\):\s+(\d+)", line)
        if m:
            d["maxrss_kb"] = int(m.group(1))
    return d


def main() -> None:
    refs = json.loads((STAGE / "refs.json").read_text())
    tok = Tokenizer.from_file(
        str(ASR / "models/moonshine-streaming-tiny-es/tokenizer.json"))
    res: dict = {"threads": {}, "parity": {}, "wer": {}, "vad": {},
                 "diar": {}}

    # ---- ASR: 20 utts + longform pieces ----
    for t in THREADS:
        d = RAW / f"asr_t{t}"
        utt_rows, piece_rows = [], []
        load_s, peak_kb = [], 0
        for r in refs["utts"]:
            p = d / (r["id"] + ".json")
            if not p.exists():
                continue
            j = json.loads(p.read_text())
            hyp = tok.decode(j["ids"])
            wall = (j["t_frontend"] + j["t_encode"] + j["t_adapter_cross"] +
                    j["t_decode"])
            tm = parse_time(d / (r["id"] + ".time"))
            peak_kb = max(peak_kb, tm.get("maxrss_kb", 0))
            load_s.append(j["load_s"])
            utt_rows.append({"id": r["id"], "ref": r["ref"], "hyp": hyp,
                            "audio_s": j["audio_s"], "wall_s": wall})
        for clip, info in refs["longform"].items():
            for pc in info["pieces"]:
                pid = pc["wav"].replace(".wav", "")
                p = d / (pid + ".json")
                if not p.exists():
                    continue
                j = json.loads(p.read_text())
                hyp = tok.decode(j["ids"])
                wall = (j["t_frontend"] + j["t_encode"] +
                        j["t_adapter_cross"] + j["t_decode"])
                tm = parse_time(d / (pid + ".time"))
                peak_kb = max(peak_kb, tm.get("maxrss_kb", 0))
                load_s.append(j["load_s"])
                piece_rows.append({"clip": clip, "id": pid, "hyp": hyp,
                                   "audio_s": j["audio_s"], "wall_s": wall,
                                   "dur_s": pc["dur_s"]})
        au = sum(r["audio_s"] for r in utt_rows)
        wu = sum(r["wall_s"] for r in utt_rows)
        ap = sum(r["audio_s"] for r in piece_rows)
        wp = sum(r["wall_s"] for r in piece_rows)
        res["threads"][str(t)] = {
            "asr_utt_n": len(utt_rows), "asr_utt_audio_s": round(au, 1),
            "asr_utt_wall_s": round(wu, 2),
            "asr_utt_rtf": round(wu / max(1e-9, au), 4),
            "asr_piece_n": len(piece_rows),
            "asr_piece_audio_s": round(ap, 1),
            "asr_piece_wall_s": round(wp, 2),
            "asr_piece_rtf": round(wp / max(1e-9, ap), 4),
            "asr_load_s_first": round(load_s[0], 3) if load_s else None,
            "asr_peak_rss_mb": round(peak_kb / 1024, 1)}
        # parity vs desktop (exact string match after shared decode)
        desktop = {r["id"]: r["desktop_hyp"] for r in refs["utts"]}
        match = sum(1 for r in utt_rows if r["hyp"] == desktop.get(r["id"], "\0"))
        res["parity"][str(t)] = {"utt_match": match,
                                 "utt_n": len(utt_rows)}
        w, c = wer_cer([r["ref"] for r in utt_rows],
                       [r["hyp"] for r in utt_rows], normalize)
        res["wer"][str(t)] = {"utt_wer": round(w, 4), "utt_cer": round(c, 4)}
        mism = [r["id"] for r in utt_rows
                if r["hyp"] != desktop.get(r["id"], "\0")]
        res["parity"][str(t)]["utt_mismatch_ids"] = mism
        # longform joined WER vs full-clip ref
        for clip, info in refs["longform"].items():
            hyps = [r["hyp"] for r in piece_rows if r["clip"] == clip]
            if hyps:
                w, _ = wer_cer([info["ref"]], [" ".join(hyps)], normalize)
                res["wer"].setdefault("longform", {})[f"{clip}_t{t}"] = round(
                    w, 4)

    # ---- VAD ----
    for t in THREADS:
        d = RAW / f"vad_t{t}"
        for clip in ("clip_00", "clip_01"):
            tm = parse_time(d / (clip + ".time"))
            w = d / (clip + ".wav")
            speech = ((w.stat().st_size - 44) / 32000.0) if w.exists() else -1
            host = sum(b - a for a, b in refs["longform"][clip]["segments"])
            au = {"clip_00": 308.5, "clip_01": 308.5}.get(clip, 0.0)
            res["vad"].setdefault(str(t), {})[clip] = {
                "wall_s": tm.get("wall_s"), "rtf": round(
                    tm.get("wall_s", 0) / 308.5, 4) if tm.get("wall_s") else None,
                "maxrss_mb": round(tm.get("maxrss_kb", 0) / 1024, 1),
                "speech_s": round(speech, 1),
                "host_speech_s": round(host, 1)}
        sil_empty = 0
        for name in ("silence_10s", "white_noise_10s", "pink_noise_10s"):
            w = d / (name + ".wav")
            if w.exists() and w.stat().st_size <= 48:
                sil_empty += 1
        res["vad"][str(t)]["silence_empty_3"] = sil_empty

    # ---- diarization ----
    for t in THREADS:
        d = RAW / f"diar_t{t}"
        for iv in refs["ivs"]:
            p = d / (iv + ".log")
            if not p.exists():
                continue
            segs = []
            elap = None
            # segments go to stdout (.log); Elapsed/RTF go to stderr (.time)
            text = p.read_text(errors="replace")
            tp = d / (iv + ".time")
            if tp.exists():
                text += "\n" + tp.read_text(errors="replace")
            for line in text.splitlines():
                m = re.match(r"\s*([\d.]+)\s*--\s*([\d.]+)\s+(speaker_\d+)",
                             line)
                if m:
                    segs.append((float(m.group(1)), float(m.group(2)),
                                 m.group(3)))
                m = re.match(r"Elapsed seconds:\s*([\d.]+)", line)
                if m:
                    elap = float(m.group(1))
            tm = parse_time(d / (iv + ".time"))
            ref = read_rttm(str(ASR / "interviews" / iv / "ref.rttm"))
            hyp = [(a, b, s) for a, b, s in segs]
            # map speaker_XX -> SXX to match write_rttm/ref label space
            hyp = [(a, b, "S" + s.split("_")[1]) for a, b, s in hyp]
            r0 = der(ref, hyp, collar=0.0)
            r25 = der(ref, hyp, collar=0.25)
            nspk_hyp = len({s for _, _, s in hyp})
            nspk_ref = len({s for _, _, s in ref})
            res["diar"].setdefault(str(t), {})[iv] = {
                "n_seg": len(segs), "nspk_hyp": nspk_hyp,
                "nspk_ref": nspk_ref, "nspk_exact": nspk_hyp == nspk_ref,
                "der_c0": round(r0["der"], 4),
                "der_c25": round(r25["der"], 4),
                "elapsed_s": elap, "wall_s": tm.get("wall_s"),
                "maxrss_mb": round(tm.get("maxrss_kb", 0) / 1024, 1)}
            # persist RTTM for audit
            rp = OUT / "raw" / f"diar_t{t}"
            rp.mkdir(exist_ok=True)
            write_rttm(str(rp / (iv + ".rttm")), segs, iv)

    (OUT / "results.json").write_text(json.dumps(res, indent=1))
    # ---- markdown table ----
    L = ["# T4 device results (S22, Moonshine streaming tiny-es int8 + "
         "Silero VAD v5 + pyannote-3.0/WeSpeaker thr 0.65)",
         "",
         "## ASR (20 FLEURS utts + 51 longform VAD pieces)",
         "",
         "| threads | utt RTF | piece RTF | load s (1st) | peak RSS MB | "
         "UTT WER | parity vs desktop |",
         "|---|---|---|---|---|---|---|"]
    for t in THREADS:
        th = res["threads"][str(t)]
        pa = res["parity"][str(t)]
        L.append(
            f"| {t} | {th['asr_utt_rtf']} | {th['asr_piece_rtf']} | "
            f"{th['asr_load_s_first']} | {th['asr_peak_rss_mb']} | "
            f"{res['wer'][str(t)]['utt_wer']} | "
            f"{pa['utt_match']}/{pa['utt_n']} |")
    L += ["",
          "Longform joined WER (pieces joined vs full ref):",
          ""]
    for k, v in sorted(res["wer"].get("longform", {}).items()):
        L.append(f"- {k}: {v}")
    L += ["", "## VAD (2 full clips + 3 silence)", "",
          "| threads | clip | wall s | RTF | RSS MB | speech s (dev/host) |",
          "|---|---|---|---|---|---|"]
    for t in THREADS:
        for clip in ("clip_00", "clip_01"):
            v = res["vad"][str(t)][clip]
            L.append(f"| {t} | {clip} | {v['wall_s']} | {v['rtf']} | "
                     f"{v['maxrss_mb']} | {v['speech_s']}/{v['host_speech_s']} |")
        L.append(f"| {t} | silence 0/3 | - | - | - | "
                 f"{res['vad'][str(t)]['silence_empty_3']}/3 empty |")
    L += ["", "## Diarization (4 interviews, thr 0.65)", "",
          "| threads | iv | DER c.25 | DER c0 | nspk hyp/ref | wall s | "
          "RSS MB |",
          "|---|---|---|---|---|---|---|"]
    for t in THREADS:
        for iv in refs["ivs"]:
            v = res["diar"].get(str(t), {}).get(iv, {})
            if not v:
                continue
            L.append(f"| {t} | {iv} | {v['der_c25']} | {v['der_c0']} | "
                     f"{v['nspk_hyp']}/{v['nspk_ref']} | {v['wall_s']} | "
                     f"{v['maxrss_mb']} |")
    (OUT / "results_table.md").write_text("\n".join(L) + "\n")
    print("\n".join(L))


if __name__ == "__main__":
    sys.exit(main())
