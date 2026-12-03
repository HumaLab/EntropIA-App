#!/usr/bin/env python3
"""T30-A4 re-judge server: same blind pairs as anotar/pares.py but serving
/tmp/entropia-ml/t30/runs_margin (best variant) and writing
/tmp/entropia-ml/t30/pair_labels_margin.json (never touches pair_labels.json).

Usage: python3 -I scripts/t30/pares_margin.py
  -> http://127.0.0.1:8766  (same UI).
  Port 8766 is single-use: stop the original server first
  (it holds the port while the user judges; do NOT kill it mid-session):
    pkill -f 'anotar/pares.py'   # original V0 server
    python3 -I scripts/t30/pares_margin.py   # 166 re-judge pairs
  Labels go to /tmp/entropia-ml/t30/pair_labels_margin.json.
"""
from pathlib import Path

NS = {"__name__": "pares_margin",
      "__file__": "/tmp/entropia-ml/anotar/pares.py"}
src = Path("/tmp/entropia-ml/anotar/pares.py").read_text()
src = src.replace('ROOT = Path("/tmp/entropia-ml/t30/runs_upright")',
                  'ROOT = Path("/tmp/entropia-ml/t30/runs_margin")')
src = src.replace('OUT = Path("/tmp/entropia-ml/t30/pair_labels.json")',
                  'OUT = Path("/tmp/entropia-ml/t30/pair_labels_margin.json")')
exec(compile(src, "/tmp/entropia-ml/anotar/pares.py", "exec"), NS)

if __name__ == "__main__":
    from http.server import ThreadingHTTPServer

    print(f"{len(NS['ITEMS'])} pares (re-judge margen) en "
          "http://127.0.0.1:8766")
    ThreadingHTTPServer(("127.0.0.1", 8766), NS["H"]).serve_forever()
