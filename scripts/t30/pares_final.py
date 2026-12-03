#!/usr/bin/env python3
"""T30-A6 final judge server: same blind pairs as anotar/pares.py but serving
/tmp/entropia-ml/t30/runs_final (frozen variant: v2_paper10 + inverse-grid)
and writing /tmp/entropia-ml/t30/pair_labels_final.json
(never touches other labels).

Usage: python3 -I scripts/t30/pares_final.py
  -> http://127.0.0.1:8766  (same UI).
  Port 8766 is single-use: the user's server holds it now; start this only
  after coordinating with the user (DO NOT start it from harness runs and
  do NOT kill the user's server):
    pkill -f 'anotar/pares.py'; pkill -f 'pares_margin.py'
    pkill -f 'pares_margin2.py'
    python3 -I scripts/t30/pares_final.py   # final 249-pair judgment
  Labels go to /tmp/entropia-ml/t30/pair_labels_final.json.
"""
from pathlib import Path

NS = {"__name__": "pares_final",
      "__file__": "/tmp/entropia-ml/anotar/pares.py"}
src = Path("/tmp/entropia-ml/anotar/pares.py").read_text()
src = src.replace('ROOT = Path("/tmp/entropia-ml/t30/runs_upright")',
                  'ROOT = Path("/tmp/entropia-ml/t30/runs_final")')
src = src.replace('OUT = Path("/tmp/entropia-ml/t30/pair_labels.json")',
                  'OUT = Path("/tmp/entropia-ml/t30/pair_labels_final.json")')
exec(compile(src, "/tmp/entropia-ml/anotar/pares.py", "exec"), NS)

if __name__ == "__main__":
    from http.server import ThreadingHTTPServer

    print(f"{len(NS['ITEMS'])} pares (juicio final A6) en "
          "http://127.0.0.1:8766")
    ThreadingHTTPServer(("127.0.0.1", 8766), NS["H"]).serve_forever()
