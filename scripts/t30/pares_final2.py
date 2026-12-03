#!/usr/bin/env python3
"""T30-A7 final judge server: same blind pairs as anotar/pares.py but serving
/tmp/entropia-ml/t30/runs_final2 (frozen variant: v2_paper10 + output-space
axis crop at tau=0.90, no remap, no resize) and writing
/tmp/entropia-ml/t30/pair_labels_final2.json (never touches other labels).

Usage: python3 -I scripts/t30/pares_final2.py
  -> http://127.0.0.1:8766  (same UI).
  Port 8766 is single-use: the user's server holds it now; start this only
  after coordinating with the user (DO NOT start it from harness runs and
  do NOT kill the user's server):
    pkill -f 'anotar/pares.py'; pkill -f 'pares_margin.py'
    pkill -f 'pares_margin2.py'; pkill -f 'pares_final.py'
    python3 -I scripts/t30/pares_final2.py   # final2 249-pair judgment
  Labels go to /tmp/entropia-ml/t30/pair_labels_final2.json.
"""
from pathlib import Path

NS = {"__name__": "pares_final2",
      "__file__": "/tmp/entropia-ml/anotar/pares.py"}
src = Path("/tmp/entropia-ml/anotar/pares.py").read_text()
src = src.replace('ROOT = Path("/tmp/entropia-ml/t30/runs_upright")',
                  'ROOT = Path("/tmp/entropia-ml/t30/runs_final2")')
src = src.replace('OUT = Path("/tmp/entropia-ml/t30/pair_labels.json")',
                  'OUT = Path("/tmp/entropia-ml/t30/pair_labels_final2.json")')
exec(compile(src, "/tmp/entropia-ml/anotar/pares.py", "exec"), NS)

if __name__ == "__main__":
    from http.server import ThreadingHTTPServer

    print(f"{len(NS['ITEMS'])} pares (juicio final2 A7) en "
          "http://127.0.0.1:8766")
    ThreadingHTTPServer(("127.0.0.1", 8766), NS["H"]).serve_forever()
