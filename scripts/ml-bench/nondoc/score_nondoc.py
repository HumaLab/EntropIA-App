#!/usr/bin/env python3
"""T35 S5/S8: score the non-document orientation probe (measurement only).

Reads GT sidecars (rot/images/*.json: orientation = clockwise rotation
present, flags with cat:* and has-text*) plus EvalHarnessTest output
(rot/classic/*.json) and reports, per present-rotation and overall, how
often the REAL production path (AutoCorrect with both models = the
Smart/Advanced stack: corner agreement, DQ-crop vote, T21 neural-alone
rule at 0.85, full-frame fallback) rotated non-document photos.

A correction is right iff (present + applied) % 360 == 0. On upright
(0 deg) photos every applied rotation is damage by definition.

Usage:
  /tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/nondoc/score_nondoc.py
Writes /tmp/entropia-ml/nondoc/rot/results.md (scratch, never in the repo).
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

ROT = Path("/tmp/entropia-ml/nondoc/rot")

PATHS = {
    "classic": ("rotation", None),
    "prod (ori model only)": ("prod_rotation", None),
    "prod_both (Smart/Advanced)": ("prod_both_rotation", "prod_both_orientation_source"),
}


def load() -> list:
    rows = []
    for gf in sorted((ROT / "images").glob("*.json")):
        g = json.loads(gf.read_text())
        c = json.loads((ROT / "classic" / gf.name).read_text())
        rows.append((g, c))
    return rows


def expected(g: dict) -> int:
    return (-g["orientation"]) % 360


def text_group(g: dict) -> str:
    fl = g.get("flags", [])
    if "has-text" in fl:
        return "text"
    if "has-text-minor" in fl:
        return "minor"
    return "plain"


def main() -> int:
    rows = load()
    assert len(rows) == 160, len(rows)
    out: list[str] = []
    out.append("# T35 non-document orientation probe (measurement only)\n")
    out.append(f"n images: {len(rows)} (40 photos x 0/90/180/270, lossless rotations).\n")
    out.append("Production path = `prod_both_*`: AutoCorrect with corner v4 "
               "(docquadnet-256@cb76c2f) + orientation (pp-lcnet-doc-ori@7330ab7), "
               "i.e. the Smart/Advanced stack with the T21 neural-alone rule "
               "and the full-frame fallback. Correct means "
               "(present + applied) % 360 == 0.\n")

    quads = [(g["id"], c.get("prod_both_corner_source")) for g, c in rows
             if c.get("prod_both_corner_source") not in (None, "none")]
    out.append(f"Images where a corner quad applied on the production path: "
               f"{len(quads)}" + (f" {quads}" if quads else " (none).") + "\n")

    for pname, (field, src_field) in PATHS.items():
        out.append(f"## Path: {pname}\n")
        out.append("| present | n | rotated | correct (of rotated) | wrong | unchanged |")
        out.append("|---|---|---|---|---|---|")
        tot = {"n": 0, "rot": 0, "ok": 0, "bad": 0, "same": 0}
        missed_lines = []
        for r in (0, 90, 180, 270):
            sub = [(g, c) for g, c in rows if g["orientation"] == r]
            exp = (-r) % 360
            n = len(sub)
            rot = sum(1 for _, c in sub if c[field] != 0)
            ok = sum(1 for _, c in sub if c[field] != 0 and c[field] == exp)
            bad = sum(1 for _, c in sub if c[field] != 0 and c[field] != exp)
            same = sum(1 for _, c in sub if c[field] == 0)
            assert ok + bad == rot and rot + same == n
            missed = sum(1 for _, c in sub if c[field] == 0 and exp != 0)
            if missed:
                missed_lines.append(f"present {r}: {missed} of the {same} "
                                      f"unchanged needed {exp} to be upright")
            for k, v in zip(("n", "rot", "ok", "bad", "same"), (n, rot, ok, bad, same)):
                tot[k] += v
            out.append(f"| {r} | {n} | {rot} | {ok} | {bad} | {same} |")
        out.append(f"| all | {tot['n']} | {tot['rot']} | {tot['ok']} | "
                   f"{tot['bad']} | {tot['same']} |")
        out.extend(missed_lines)
        if src_field:
            out.append("\nDecision source x scope on this path:")
            out.append("| source | scope | n |")
            out.append("|---|---|---|")
            from collections import Counter
            cnt = Counter((c.get(src_field), c.get(field.replace("rotation", "orientation_scope")))
                          for _, c in rows)
            for (s, sc), k in sorted(cnt.items(), key=lambda kv: -kv[1]):
                out.append(f"| {s} | {sc} | {k} |")
        out.append("")

    # Text split on the production path.
    out.append("## Incidental-text split (production path)\n")
    out.append("| group | n | rotated | correct | wrong | unchanged |")
    out.append("|---|---|---|---|---|---|")
    for grp in ("plain", "minor", "text"):
        sub = [(g, c) for g, c in rows if text_group(g) == grp]
        n = len(sub)
        rot = sum(1 for g, c in sub if c["prod_both_rotation"] != 0)
        ok = sum(1 for g, c in sub if c["prod_both_rotation"] != 0
                 and c["prod_both_rotation"] == expected(g))
        bad = sum(1 for g, c in sub
                  if c["prod_both_rotation"] != 0 and c["prod_both_rotation"] != expected(g))
        same = n - rot
        out.append(f"| {grp} | {n} | {rot} | {ok} | {bad} | {same} |")
    out.append("")

    # Confident stay-upright decisions + held close calls + wrong-vote ceiling.
    stay = [(g, c) for g, c in rows
            if c.get("prod_both_orientation_source") in ("neural", "neural-alone")
            and c["prod_both_rotation"] == 0]
    stay_ok = sum(1 for g, _ in stay if expected(g) == 0)
    stay_bad = len(stay) - stay_ok
    if stay:
        stay_min_prob = f"{min(c['prod_both_neural_probability'] for _, c in stay):.3f}"
    else:
        stay_min_prob = "n/a (no confident stay-upright votes)"
    out.append("## Confident stay-upright votes (production path, applied 0)\n")
    out.append(f"{len(stay)} images: the model confidently voted upright (0) and "
               f"nothing moved. {stay_ok} are present-0 (correct); {stay_bad} are "
               f"present-rotated (incorrect: applied 0 != expected). "
               f"Min probability: {stay_min_prob}.\n")
    out.append("| id | neural_prob | source |")
    out.append("|---|---|---|")
    for g, c in sorted(stay, key=lambda t: t[0]["id"]):
        out.append(f"| {g['id']} | {c['prod_both_neural_probability']:.3f} | "
                   f"{c.get('prod_both_orientation_source')} |")
    if not stay:
        out.append("(none)")
    elif stay_bad:
        bad_ids = sorted(g["id"] for g, _ in stay if expected(g) != 0)
        out.append(f"Incorrect stay-upright votes (present != 0): {', '.join(bad_ids)}.")
    out.append("")
    held = []
    for g, c in rows:
        p = c.get("prod_both_neural_probability") or 0.0
        if c["prod_both_rotation"] == 0 and p >= 0.80 and g["orientation"] != 0:
            held.append((g, c, p))
    out.append("## Held close calls (production path, prob >= 0.80, no rotation)\n")
    out.append("Votes below the 0.85 alone-gate that agreed with the classic "
               "abstention policy and left the photo unchanged. "
               "`would-be` compares the unapplied vote with the expected correction.\n")
    out.append("| id | present | vote | prob | expected | would-be |")
    out.append("|---|---|---|---|---|---|")
    for g, c, p in sorted(held, key=lambda t: t[0]["id"]):
        v = c.get("prod_both_neural_rotation")
        exp = expected(g)
        out.append(f"| {g['id']} | {g['orientation']} | {v} | {p:.3f} | "
                   f"{exp} | {'RIGHT' if v == exp else 'WRONG'} |")
    if not held:
        out.append("(none)")
    out.append("")
    wrong_votes = []
    for g, c in rows:
        v = c.get("prod_both_neural_rotation")
        p = c.get("prod_both_neural_probability") or 0.0
        if v is not None and v != expected(g):
            wrong_votes.append((p, g, c))
    wrong_votes.sort(reverse=True, key=lambda t: t[0])
    classic_rotated = sum(1 for _, c in rows if c.get("rotation") != 0)
    applied_wrong = sum(1 for g, c in rows
                        if c["prod_both_rotation"] != 0
                        and c["prod_both_rotation"] != expected(g))
    if wrong_votes:
        max_wrong_prob = f"{wrong_votes[0][0]:.3f}"
    else:
        max_wrong_prob = "n/a (no wrong model votes)"
    out.append("## Raw wrong model votes vs applied rotations (production path)\n")
    out.append(f"The model voted a wrong correction on {len(wrong_votes)} images, "
               f"of which {applied_wrong} were applied as wrong rotations "
               f"(classic rotated {classic_rotated}/{len(rows)}; wrong votes need "
               "the classic vote to agree or reach the 0.85 alone-gate). "
               f"Max wrong-vote probability: {max_wrong_prob}.\n")
    out.append("| id | present | vote | prob | expected |")
    out.append("|---|---|---|---|---|")
    for p, g, c in wrong_votes:
        out.append(f"| {g['id']} | {g['orientation']} | "
                   f"{c.get('prod_both_neural_rotation')} | {p:.3f} | {expected(g)} |")
    if not wrong_votes:
        out.append("(none)")
    out.append("")
    out.append("## Wrong rotations detail (production path)\n")
    out.append("| id | present | applied | expected | source | scope | "
               "neural_vote | neural_prob | classic_rot | classic_reason |")
    out.append("|---|---|---|---|---|---|---|---|---|---|")
    wrong = [(g, c) for g, c in rows
             if c["prod_both_rotation"] != 0 and c["prod_both_rotation"] != expected(g)]
    for g, c in sorted(wrong, key=lambda t: t[0]["id"]):
        out.append(f"| {g['id']} | {g['orientation']} | {c['prod_both_rotation']} | "
                   f"{expected(g)} | {c.get('prod_both_orientation_source')} | "
                   f"{c.get('prod_both_orientation_scope')} | "
                   f"{c.get('prod_both_neural_rotation')} | "
                   f"{c.get('prod_both_neural_probability')} | "
                   f"{c.get('rotation')} | {c.get('orientation_reason')} |")
    if not wrong:
        out.append("(no wrong rotations on the production path)")
    out.append("")

    # Rotations on upright photos (all damage) + help-vs-hurt on rotated ones.
    up = [(g, c) for g, c in rows if g["orientation"] == 0]
    up_rot = sum(1 for _, c in up if c["prod_both_rotation"] != 0)
    rt = [(g, c) for g, c in rows if g["orientation"] != 0]
    help_ = sum(1 for g, c in rt if c["prod_both_rotation"] != 0
                and c["prod_both_rotation"] == expected(g))
    hurt = sum(1 for g, c in rt
               if c["prod_both_rotation"] != 0 and c["prod_both_rotation"] != expected(g))
    out.append("## Key questions\n")
    out.append(f"Upright (0 deg) non-documents rotated by the app (all damage): "
               f"{up_rot}/{len(up)}.\n")
    out.append(f"Rotated non-documents: helped (brought upright) {help_}/{len(rt)}, "
               f"hurt (rotated but still wrong) {hurt}/{len(rt)}, "
               f"left unchanged {len(rt) - help_ - hurt}/{len(rt)}.\n")

    (ROT / "results.md").write_text("\n".join(out))
    print("\n".join(out))
    return 0


if __name__ == "__main__":
    sys.exit(main())
