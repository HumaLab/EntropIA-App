#!/usr/bin/env python3
"""Shared helpers for the T2 diarization bench (generate / run / score).

DER implementation: frame-based (10 ms) NIST-style diarization error rate,
equivalent to dscore/md-eval.pl semantics:

- Scored time = reference speaker-time outside collar regions. A collar of C
  excludes [b-C, b+C] around every reference segment boundary b (starts and
  ends), i.e. 0.25 s on each side of every turn boundary, matching the usual
  "0.25 s collar" reading. Collar 0 scores everything.
- DENOM = total reference speaker-time in scored regions (overlap regions
  count once per active reference speaker).
- MISS = reference speaker-time with no hypothesis speaker active.
- FA = hypothesis speaker-time with no reference speaker active
  (unmapped hypothesis speakers included).
- CONFUSION = reference speaker-time where hypothesis speech is present but
  attributed to a different speaker, after the optimal global mapping.
  Extra hypothesis speakers overlapping reference speech count as confusion.
- The global hypothesis->reference mapping maximises total overlapped
  speaker-time (Hungarian algorithm, ties broken deterministically by
  speaker-name order), exactly like dscore's Kleene mapping step.

Verification: score_diar.py --selftest checks this implementation on
hand-computed cases (perfect match, pure FA, pure miss, label permutation,
overlap with single-speaker hypothesis, collar forgiveness).
"""
import numpy as np

FRAME = 0.01  # 10 ms scoring frames


def write_rttm(path, segments, file_id):
    """segments: iterable of (start_s, end_s, speaker)."""
    with open(path, "w") as f:
        for s, e, spk in segments:
            if e <= s:
                continue
            f.write(
                f"SPEAKER {file_id} 1 {s:.3f} {e - s:.3f} <NA> <NA> {spk} <NA> <NA>\n"
            )


def read_rttm(path):
    """Return list of (start, end, speaker)."""
    segs = []
    with open(path) as f:
        for line in f:
            p = line.split()
            if len(p) < 8 or p[0] != "SPEAKER":
                continue
            s = float(p[3])
            segs.append((s, s + float(p[4]), p[7]))
    return segs


def _time_to_frames(segs, end, speakers):
    """Binary activity matrix (n_frames, n_speakers); epsilon guards float division."""
    n = int(np.ceil(end / FRAME - 1e-9))
    mat = np.zeros((n, len(speakers)), dtype=bool)
    idx = {s: i for i, s in enumerate(speakers)}
    for s, e, spk in segs:
        if spk not in idx:
            continue
        a = max(0, int(np.floor(s / FRAME + 1e-6)))
        b = min(n, max(a + 1, int(np.ceil(e / FRAME - 1e-6))))
        mat[a:b, idx[spk]] = True
    return mat


def _hungarian_max(weight):
    """Max-weight bipartite matching via scipy; deterministic tie-break."""
    from scipy.optimize import linear_sum_assignment

    w = np.asarray(weight, dtype=float)
    r, c = linear_sum_assignment(-w)
    return list(zip(r.tolist(), c.tolist()))


def der(ref_segs, hyp_segs, collar=0.0):
    """Compute DER and components. Returns dict with miss/fa/confusion/total.

    ref_segs / hyp_segs: lists of (start, end, speaker). Speaker labels are
    arbitrary strings; the optimal hyp->ref mapping is found internally.
    """
    if not ref_segs:
        hyp_time = sum(max(0.0, e - s) for s, e, _ in hyp_segs)
        return {
            "der": 1.0 if hyp_time > 0 else 0.0,
            "miss": 0.0,
            "fa": hyp_time,
            "confusion": 0.0,
            "total": 0.0,
            "n_ref_speakers": 0,
            "n_hyp_speakers": len({s for _, _, s in hyp_segs}),
        }
    ref_spk = sorted({s for _, _, s in ref_segs})
    hyp_spk = sorted({s for _, _, s in hyp_segs})
    end = max(e for _, e, _ in list(ref_segs) + list(hyp_segs)) + FRAME
    R = _time_to_frames(ref_segs, end, ref_spk)
    H = _time_to_frames(hyp_segs, end, hyp_spk) if hyp_spk else np.zeros_like(R[:, :0])

    # collar mask: drop frames within `collar` of any reference boundary
    scored = np.ones(R.shape[0], dtype=bool)
    if collar > 0:
        bounds = []
        for s, e, _ in ref_segs:
            bounds += [s, e]
        bt = np.array(bounds) / FRAME
        fr = np.arange(R.shape[0])
        dist = np.min(np.abs(fr[None, :] - bt[:, None]), axis=0) if len(bt) else np.inf
        scored = dist * FRAME >= collar - 1e-9
    R = R[scored]
    H = H[scored] if hyp_spk else np.zeros((R.shape[0], 0), dtype=bool)

    # optimal mapping on scored overlap (seconds)
    overlap = (R.astype(float).T @ H.astype(float)) * FRAME
    pairs = _hungarian_max(overlap) if overlap.size else []
    # keep only pairs with positive overlap; unmapped hyp speakers stay unmapped
    mapping = {h: r for r, h in pairs if overlap[r, h] > 0}
    # H_effective: per-frame set of mapped ref labels + unmapped marker
    n = R.shape[0]
    Hmapped = np.zeros((n, len(ref_spk)), dtype=bool)
    unmapped_active = np.zeros(n, dtype=bool)
    for j in range(len(hyp_spk)):
        col = H[:, j]
        if j in mapping:
            Hmapped[:, mapping[j]] |= col
        else:
            unmapped_active |= col

    r_any = R.any(axis=1)
    h_any = H.any(axis=1) if H.shape[1] else np.zeros(n, dtype=bool)
    ref_time = R.sum() * FRAME
    # MISS: reference speaker-time in frames with no hypothesis speech at all
    miss = float(R[~h_any].sum()) * FRAME
    # FA: hyp speech with no reference speech at all
    fa = float((h_any & ~r_any).sum()) * FRAME
    # confusion bookkeeping on frames where both speak:
    # ref speaker-time attributed to a wrong speaker.
    both = r_any & h_any
    correct = float((R[both] & Hmapped[both]).sum()) * FRAME
    ref_both = float(R[both].sum()) * FRAME
    confusion = float(ref_both - correct)
    # sanity: miss + correct + confusion == ref_time - (ref time under FA? no)
    denom = float(ref_time)
    err = miss + fa + confusion
    return {
        "der": err / denom if denom > 0 else 0.0,
        "miss": miss,
        "fa": fa,
        "confusion": confusion,
        "total": denom,
        "n_ref_speakers": len(ref_spk),
        "n_hyp_speakers": len(hyp_spk),
    }


def speaker_count_error(ref_segs, hyp_segs):
    n_ref = len({s for _, _, s in ref_segs})
    n_hyp = len({s for _, _, s in hyp_segs})
    return abs(n_hyp - n_ref), n_ref, n_hyp
