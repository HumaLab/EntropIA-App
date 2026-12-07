#!/usr/bin/env python3
"""Fetch the T38 Spanish sample: XFUND es (forms), GERMANA (handwriting), CATMuS (rec-only).

Everything lands in /tmp/entropia-ml/ocr (NEVER in the repo):
  pages/       page images (xfund_*.jpg, germana_*.png, catmus_*.png)
  gt.jsonl     one JSON per line: {id, subset, image, text}
  sources.csv  dataset URLs + licenses

Uses a plain HTTP client with a generic User-Agent; sends no personal data.
Idempotent: skips files that already exist.

Usage: python3 -I scripts/ml-bench/ocr/fetch_data.py
Requires: unzip, pdftoppm, pyarrow (venv).
"""
from __future__ import annotations

import csv
import json
import subprocess
import sys
import urllib.request
from pathlib import Path

OCR = Path("/tmp/entropia-ml/ocr")
PAGES = OCR / "pages"
UA = {"User-Agent": "entropia-ml-bench"}

XFUND_ZIP = "https://github.com/doc-analysis/XFUND/releases/download/v1.0/es.val.zip"
XFUND_JSON = "https://github.com/doc-analysis/XFUND/releases/download/v1.0/es.val.json"
XFUND_IDS = [f"es_val_{i}" for i in range(10)]  # deterministic: first 10 val pages

GERMANA_DL = "https://mldata-static.ml.tu-berlin.de/repository/data/download/germana/index.html"
# Deterministic spread across the 764-page manuscript (1-indexed PDF pages).
GERMANA_PAGES = [29, 100, 180, 260, 340, 420, 500, 580, 660, 740]

CATMUS_REV = "e11965909ba89dea89476f665fc4d8541b0bf7a1"
CATMUS_FILES = [
    # (parquet path in repo, lines to take: every k-th line, count)
    ("dev/L-Cas.C-14.S-Hyb.Paris__BnF__esp__33.H-ebbcb.Part-0.parquet", 0, 20),
    ("dev/L-Cas.C-14.S-Sem.Valladolid__Biblioteca_de_Santa_Cruz__ms__251.H-5cede.Part-0.parquet", 0, 20),
    ("dev/L-Cas.C-14.S-Tex.San_Lorenzo_de_El_Escorial__RBME__Z_I_12.H-67211.Part-0.parquet", 0, 20),
]


def download(url: str, dest: Path) -> None:
    if dest.exists():
        return
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_suffix(dest.suffix + ".part")
    req = urllib.request.Request(url, headers=UA)
    with urllib.request.urlopen(req, timeout=900) as r, tmp.open("wb") as f:
        while chunk := r.read(1 << 20):
            f.write(chunk)
    tmp.rename(dest)


def xfund() -> list[dict]:
    import zipfile
    print("== XFUND es.val", flush=True)
    download(XFUND_ZIP, OCR / "es.val.zip")
    download(XFUND_JSON, OCR / "es.val.json")
    docs = {d["id"]: d for d in json.loads((OCR / "es.val.json").read_text())["documents"]}
    entries = []
    with zipfile.ZipFile(OCR / "es.val.zip") as z:
        for pid in XFUND_IDS:
            data = z.read(pid + ".jpg")
            img = PAGES / f"xfund_{pid}.jpg"
            if not img.exists():
                img.write_bytes(data)
            doc = docs[pid]["document"]
            # GT: concatenation of `text` in reading order (box top, then left).
            doc = sorted(doc, key=lambda b: (b["box"][1], b["box"][0]))
            text = "\n".join(b["text"] for b in doc)
            entries.append({"id": f"xfund_{pid}", "subset": "forms",
                            "image": img.name, "text": text})
    return entries


def germana() -> list[dict]:
    print("== GERMANA (part 0 only)", flush=True)
    part = OCR / "GERMANA.0.tgz"
    if not part.exists():
        # The download URL serves a tar of GERMANA.N.tgz parts; extract only part 0,
        # then stop (tar exits after the named member; curl gets SIGPIPE).
        with open(part, "wb") as f:
            get = subprocess.run(
                ["sh", "-c",
                 f"curl -s -A '{UA['User-Agent']}' --max-time 900 {GERMANA_DL} "
                 "| tar -xzO GERMANA.0.tgz"],
                stdout=f)
            if get.returncode != 0:
                sys.exit(f"GERMANA part-0 download failed (rc={get.returncode})")
    import tarfile
    pdf = OCR / "GERMANA" / "germana.pdf"
    if not pdf.exists():
        with tarfile.open(part) as t:
            t.extractall(OCR, members=[t.getmember("GERMANA/germana.pdf")])
    txtdir = OCR / "germana_txt"
    have = sorted((txtdir / "GERMANA" / "transcriptions").glob("*.txt")) \
        if (txtdir / "GERMANA" / "transcriptions").exists() else []
    if len(have) == 764:
        (txtdir / "ok").write_text("ok\n")
    if not (txtdir / "ok").exists():
        with tarfile.open(part) as t:
            members = [m for m in t.getmembers()
                       if m.name.startswith("GERMANA/transcriptions/") and m.isfile()]
            t.extractall(txtdir, members=members, filter="data")
        (txtdir / "ok").write_text("ok\n")
    names = sorted((txtdir / "GERMANA" / "transcriptions").glob("*.txt"))
    assert len(names) == 764, f"expected 764 transcripts, got {len(names)}"
    assert names[0].name == "Mss-95_Im0001.txt" and names[-1].name == "Mss-95_Im0764.txt", \
        f"unexpected transcript range {names[0].name}..{names[-1].name}"
    npages = int(subprocess.run(["pdfinfo", str(pdf)], capture_output=True, text=True,
                                check=True).stdout.split("Pages:")[1].split()[0])
    assert npages == 764, f"expected 764 PDF pages, got {npages}"
    entries = []
    for p in GERMANA_PAGES:
        img = PAGES / f"germana_p{p:04d}.png"
        if not img.exists():
            subprocess.run(["pdftoppm", "-r", "200", "-png", "-f", str(p), "-l", str(p),
                            str(pdf), str(PAGES / f"germana_p{p:04d}")], check=True)
            got = sorted(PAGES.glob(f"germana_p{p:04d}-*.png"))
            assert len(got) == 1, got
            got[0].rename(img)
        # PDF page p (1-indexed) <-> transcript ImNNNN; verified sequential above.
        text = (txtdir / "GERMANA" / "transcriptions" / f"Mss-95_Im{p:04d}.txt"
                ).read_text(encoding="utf-8").strip("\n")
        entries.append({"id": f"germana_p{p:04d}", "subset": "handwritten",
                        "image": img.name, "text": text})
    return entries


def catmus() -> list[dict]:
    import pyarrow.parquet as pq
    print("== CATMuS Castilian lines (rec-only)", flush=True)
    entries = []
    n = 0
    for rel, start, count in CATMUS_FILES:
        dest = OCR / "catmus" / Path(rel).name
        download(f"https://huggingface.co/datasets/CATMuS/medieval/resolve/"
                 f"{CATMUS_REV}/{rel}", dest)
        t = pq.read_table(dest)
        rows = t.slice(start, count).to_pylist()
        for r in rows:
            n += 1
            img = PAGES / f"catmus_{n:03d}.png"
            if not img.exists():
                img.write_bytes(r["im"]["bytes"])
            entries.append({"id": f"catmus_{n:03d}", "subset": "catmus_rec_only",
                            "image": img.name, "text": r["text"],
                            "shelfmark": r.get("shelfmark", "")})
    return entries


def main() -> int:
    PAGES.mkdir(parents=True, exist_ok=True)
    entries: list[dict] = []
    failed: list[str] = []
    try:
        entries += xfund()
    except Exception as e:  # noqa: BLE001
        failed.append(f"XFUND: {e}")
    try:
        entries += germana()
    except Exception as e:  # noqa: BLE001
        failed.append(f"GERMANA: {e}")
    try:
        entries += catmus()
    except Exception as e:  # noqa: BLE001
        failed.append(f"CATMUS: {e}")
    with (OCR / "gt.jsonl").open("w", encoding="utf-8") as f:
        for e in entries:
            f.write(json.dumps(e, ensure_ascii=False) + "\n")
    with (OCR / "sources.csv").open("w", newline="") as f:
        w = csv.writer(f)
        w.writerow(["subset", "source", "url", "license", "note"])
        w.writerow(["forms", "XFUND es val (10 pages: es_val_0..9)", XFUND_ZIP,
                    "CC BY-NC-SA 4.0",
                    "GT: es.val.json document[].text sorted by box top then left"])
        w.writerow(["handwritten", "GERMANA manuscript Mss 95, 1891 (10 pages)", GERMANA_DL,
                    "unknown: internal measurement only",
                    "only GERMANA.0.tgz downloaded; PDF page N <-> Mss-95_ImNNNN.txt"])
        w.writerow(["catmus_rec_only", "CATMuS/medieval Castilian line crops (60 lines)",
                    "https://huggingface.co/datasets/CATMuS/medieval",
                    "CC-BY-4.0", f"rev {CATMUS_REV}; rec-only sub-measure (no detection)"])
        w.writerow(["models", "PaddlePaddle *_onnx (det/rec small+tiny, v5 mobile det, textline ori)",
                    "https://huggingface.co/PaddlePaddle",
                    "Apache-2.0", "pinned revisions + sha256 in models.json"])
        w.writerow(["models", "makeacopy latin_PP-OCRv5_mobile_rec.ort + dict",
                    "https://github.com/egdels/makeacopy",
                    "Apache-2.0", "same source recorded in the research doc"])
    print(f"wrote {len(entries)} entries")
    if failed:
        # Any failed dataset fails the run: a reduced sample must never score silently.
        print("ERROR: dataset fetch failed: " + "; ".join(failed), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
