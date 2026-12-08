#!/usr/bin/env python3
"""T1/S3: score the bench from <root>/results/*.jsonl (no audio needed).

Normalization (Spanish, identical for ref and hyp):
  normalized: NFKC, lowercase, every non-alphanumeric char -> space
    (unicode-aware: keeps a-z, accented vowels, ñ/ü, digits),
    underscores removed, whitespace collapsed. Digit sequences stay digit
    tokens ("11:35" -> "11 35"); spelled-out vs digits counts as error,
    quantified via the digit-subset split.
  raw-ish: lowercase + whitespace collapse only (punctuation kept).

Sets scored (whatever files exist):
  {model}.test.jsonl             full/short FLEURS es_419 test
  {model}.longform.jsonl         raw oracle segmentation (whisper <=30 s packs,
                                 moonshine endpointed per-utterance slices)
  {model}.longform-vad.jsonl     shared Silero VAD front-end segments
  {model}.silence[-vad].jsonl    non-empty count (+ outputs)
  interviews.{model}.jsonl       per-turn interview WER (reference boundaries)
RTF is recomputed from rows (sum wall / sum audio); RSS comes from
results/rss_probes.json (isolated /usr/bin/time -v probes on a fixed 60 s
clip); disk sizes from models/MANIFEST.json.

Writes results/scores.json + results/results_table.md, prints both.
Usage: python3 -I score.py [--root /tmp/entropia-ml/asr]
"""
from __future__ import annotations

import argparse
import json
import re
import unicodedata
from collections import Counter
from pathlib import Path

import jiwer

WORD_T = jiwer.Compose([jiwer.Strip(), jiwer.RemoveMultipleSpaces(),
                        jiwer.ReduceToListOfListOfWords()])
CHAR_T = jiwer.Compose([jiwer.Strip(), jiwer.RemoveMultipleSpaces(),
                        jiwer.ReduceToListOfListOfChars()])


def normalize(s: str) -> str:
    s = unicodedata.normalize("NFKC", s).lower()
    s = "".join(c if (c.isalnum() or c == " ") else " " for c in s)
    s = s.replace("_", " ")
    return re.sub(r"\s+", " ", s).strip()


def rawish(s: str) -> str:
    return re.sub(r"\s+", " ", s.lower()).strip()


def wer_cer(refs: list[str], hyps: list[str], fn) -> tuple[float, float]:
    r = [fn(x) for x in refs]
    h = [fn(x) for x in hyps]
    if not any(r) and not any(h):
        return 0.0, 0.0
    return (jiwer.wer(r, h, reference_transform=WORD_T,
                      hypothesis_transform=WORD_T),
            jiwer.cer(r, h, reference_transform=CHAR_T,
                      hypothesis_transform=CHAR_T))


def repetition_5x4(hyp_norm: str) -> int:
    w = hyp_norm.split()
    if len(w) < 5:
        return 0
    grams = Counter(tuple(w[i:i + 5]) for i in range(len(w) - 4))
    return sum(1 for c in grams.values() if c >= 4)


def load_rows(p: Path) -> list[dict]:
    return [json.loads(l) for l in open(p, encoding="utf-8")]


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default="/tmp/entropia-ml/asr")
    args = ap.parse_args()
    root = Path(args.root)
    rdir = root / "results"
    models = sorted({p.name.split(".")[0] for p in rdir.glob("*.test.jsonl")},
                    key=lambda m: (m != "moonshine-int8", m))

    sizes = json.loads((root / "models/MANIFEST.json").read_text())
    disk = {}
    for m, info in sizes.items():
        if m.startswith("whisper"):
            q = [e for n, e in info["files"].items() if "int8" in n]
            f = [e for n, e in info["files"].items()
                 if "int8" not in n and n.endswith(".onnx")]
            disk[m] = {"int8_MB": round(sum(e["bytes"] for e in q) / 1e6, 1),
                       "fp32_MB": round(sum(e["bytes"] for e in f) / 1e6, 1)}
        else:
            q = [e for n, e in info["files"].items() if "int8" in n]
            f = [e for n, e in info["files"].items()
                 if n.endswith(".onnx") and "int8" not in n]
            disk[m] = {"int8_MB": round(
                (sum(e["bytes"] for e in q) + 8307058) / 1e6, 1),
                "fp32_MB": round(sum(e["bytes"] for e in f) / 1e6, 1)}

    rss = {}
    rp = rdir / "rss_probes.json"
    if rp.exists():
        rss = json.loads(rp.read_text())

    scores: dict = {}

    def rtf(rows: list[dict]) -> float:
        a = sum(r["audio_s"] for r in rows)
        w = sum(r["wall_s"] for r in rows)
        return round(w / max(1e-9, a), 4)

    for model in models:
        scores[model] = {}
        t = rdir / f"{model}.test.jsonl"
        if t.exists():
            rows = load_rows(t)
            refs = [r["ref"] for r in rows]
            hyps = [r["hyp"] for r in rows]
            w_norm, c_norm = wer_cer(refs, hyps, normalize)
            w_raw, _ = wer_cer(refs, hyps, rawish)
            d = {"n": len(rows), "wer_norm": round(w_norm, 4),
                 "cer_norm": round(c_norm, 4),
                 "wer_rawish": round(w_raw, 4), "rtf": rtf(rows)}
            dig = [(r, h) for r, h in zip(refs, hyps)
                   if re.search(r"[0-9]", normalize(r))]
            nod = [(r, h) for r, h in zip(refs, hyps)
                   if not re.search(r"[0-9]", normalize(r))]
            if dig:
                w, _ = wer_cer([r for r, _ in dig], [h for _, h in dig],
                               normalize)
                d["wer_digit_refs"] = round(w, 4)
            if nod:
                w, _ = wer_cer([r for r, _ in nod], [h for _, h in nod],
                               normalize)
                d["wer_nodigit_refs"] = round(w, 4)
            d["n_digit_refs"] = len(dig)
            scores[model]["test"] = d
        for set_ in ("longform", "longform-vad"):
            p = rdir / f"{model}.{set_}.jsonl"
            if not p.exists():
                continue
            rows = load_rows(p)
            refs = [r["ref"] for r in rows]
            hyps = [r["hyp"] for r in rows]
            w_norm, c_norm = wer_cer(refs, hyps, normalize)
            w_raw, _ = wer_cer(refs, hyps, rawish)
            hn = [normalize(h) for h in hyps]
            rn = [normalize(r) for r in refs]
            ratios = [len(h) / max(1, len(r)) for h, r in zip(hn, rn)]
            trunc = sum(1 for r in rows for s in
                        r.get("extra", {}).get("segments", [])
                        if s.get("extra", {}).get("truncated"))
            d = {"n": len(rows), "wer_norm": round(w_norm, 4),
                 "cer_norm": round(c_norm, 4),
                 "wer_rawish": round(w_raw, 4), "rtf": rtf(rows),
                 "rep5x4_max": max([repetition_5x4(h) for h in hn] or [0]),
                 "len_ratio_minmax": [round(min(ratios), 3),
                                      round(max(ratios), 3)],
                 "truncated_segments": trunc}
            s80 = [r.get("extra", {}).get("stress80_hyp", "") for r in rows]
            if any(s80):
                w80, _ = wer_cer(refs, s80, normalize)
                d["stress80_wer_norm"] = round(w80, 4)
            scores[model][set_] = d
        for set_ in ("silence", "silence-vad"):
            p = rdir / f"{model}.{set_}.jsonl"
            if not p.exists():
                continue
            rows = load_rows(p)
            nonempty = [(r["id"], r["hyp"]) for r in rows if r["hyp"].strip()]
            scores[model][set_] = {
                "n": len(rows), "nonempty": len(nonempty),
                "outputs": [f"{i}: {h[:100]}" for i, h in nonempty],
                "rtf": rtf(rows)}
        p = rdir / f"interviews.{model}.jsonl"
        if p.exists():
            rows = load_rows(p)
            refs = [r["ref"] for r in rows]
            hyps = [r["hyp"] for r in rows]
            # main-turns subset: drop partial/backchannel annotation
            # artifacts (0.7 s slices carrying long text; 21% of turns,
            # 100% of collapsed outputs, identical for every model)
            iv_meta = {}
            for iv in {r["interview"] for r in rows}:
                tp = root / "interviews" / iv / "turns.json"
                for i, t in enumerate(json.loads(tp.read_text())):
                    iv_meta[(iv, i)] = t
            def is_main(r: dict) -> bool:
                t = iv_meta[(r["interview"], r["turn"])]
                return not (t.get("partial") or t.get("backchannel"))

            main = [r for r in rows if is_main(r)]
            w_norm, c_norm = wer_cer(refs, hyps, normalize)
            wm, cm = wer_cer([r["ref"] for r in main],
                             [r["hyp"] for r in main], normalize)
            by_iv: dict[str, list] = {}
            for r in rows:
                by_iv.setdefault(r["interview"], []).append(r)
            per_iv = {}
            for iv, rr in sorted(by_iv.items()):
                w, _ = wer_cer([x["ref"] for x in rr],
                               [x["hyp"] for x in rr], normalize)
                per_iv[iv] = {"n_turns": len(rr), "wer_norm": round(w, 4)}
            scores[model]["interviews"] = {
                "n_turns": len(rows),
                "n_interviews": len(by_iv),
                "wer_norm": round(w_norm, 4), "cer_norm": round(c_norm, 4),
                "wer_main_turns": round(wm, 4),
                "cer_main_turns": round(cm, 4),
                "n_main_turns": len(main),
                "rtf": rtf(rows), "per_interview": per_iv}

    with open(rdir / "scores.json", "w", encoding="utf-8") as f:
        json.dump({"scores": scores, "disk_MB": disk, "rss_MB": rss},
                  f, indent=1, ensure_ascii=False)

    L: list[str] = []
    L.append("## test (FLEURS es_419)")
    L.append("| model | n | WER norm | CER norm | WER raw-ish | "
             "WER digit-refs | RTF |")
    L.append("|---|---|---|---|---|---|---|")
    for m in models:
        s = scores[m].get("test", {})
        if not s:
            continue
        L.append(f"| {m} | {s['n']} | {s['wer_norm']:.4f} | "
                 f"{s['cer_norm']:.4f} | {s['wer_rawish']:.4f} | "
                 f"{s.get('wer_digit_refs', float('nan')):.4f} "
                 f"(n={s.get('n_digit_refs', 0)}) | {s['rtf']} |")
    L.append("")
    L.append("## longform (~5 min clips): raw oracle seg vs shared Silero VAD")
    L.append("| model | variant | n | WER norm | CER norm | rep5x4 | "
             "len_ratio min-max | RTF |")
    L.append("|---|---|---|---|---|---|---|---|")
    for m in models:
        for set_ in ("longform", "longform-vad"):
            s = scores[m].get(set_, {})
            if not s:
                continue
            L.append(f"| {m} | {set_} | {s['n']} | {s['wer_norm']:.4f} | "
                     f"{s['cer_norm']:.4f} | {s['rep5x4_max']} | "
                     f"{s['len_ratio_minmax']} | {s['rtf']} |")
            if "stress80_wer_norm" in s:
                L.append(f"| {m} | longform-stress80 (<=80 s packs, "
                         f"early-EOS probe) | {s['n']} | "
                         f"{s['stress80_wer_norm']:.4f} | | | | |")
    L.append("")
    L.append("## silence / noise (10 s each; non-empty outputs)")
    L.append("| model | variant | non-empty/n | outputs |")
    L.append("|---|---|---|---|")
    for m in models:
        for set_ in ("silence", "silence-vad"):
            s = scores[m].get(set_, {})
            if not s:
                continue
            outs = "; ".join(s["outputs"]) if s["outputs"] else "(all empty)"
            L.append(f"| {m} | {set_} | {s['nonempty']}/{s['n']} | "
                     f"{outs[:220]} |")
    L.append("")
    if any("interviews" in scores[m] for m in models):
        L.append("## interviews (per-turn, reference boundaries)")
        L.append("| model | interviews | turns | WER all | WER main "
                 "(no partial/backchannel) | CER norm | RTF |")
        L.append("|---|---|---|---|---|---|---|")
        for m in models:
            s = scores[m].get("interviews", {})
            if not s:
                continue
            ivs = ",".join(f"{k}:{v['wer_norm']:.3f}"
                           for k, v in s["per_interview"].items())
            L.append(f"| {m} | {s['n_interviews']} | {s['n_turns']} "
                     f"(main {s['n_main_turns']}) | {s['wer_norm']:.4f} | "
                     f"{s['wer_main_turns']:.4f} | {s['cer_norm']:.4f} | "
                     f"{s['rtf']} | {ivs} |")
        L.append("")
    L.append("## size + memory (isolated /usr/bin/time -v on fixed 60 s clip)")
    L.append("| model | int8 MB (used) | fp32 MB | peak RSS MB |")
    L.append("|---|---|---|---|")
    for m in models:
        key = "moonshine-streaming-tiny-es" if m.startswith("moonshine") \
            else "whisper-" + m.split("-", 1)[1]
        v = disk.get(key, {})
        r = rss.get(m, {})
        L.append(f"| {m} | {v.get('int8_MB', '?')} | {v.get('fp32_MB', '?')} "
                 f"| {r.get('maxrss_MB', '?')} "
                 f"(self {r.get('self_maxrss_MB', '?')}) |")
    md = "\n".join(L) + "\n"
    (rdir / "results_table.md").write_text(md, encoding="utf-8")
    print(md)


if __name__ == "__main__":
    main()
