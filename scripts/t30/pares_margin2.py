#!/usr/bin/env python3
"""T30-A5 re-judge server: same blind pairs as anotar/pares.py but serving
/tmp/entropia-ml/t30/runs_margin2 (new candidate) and writing
/tmp/entropia-ml/t30/pair_labels_margin2.json (never touches other labels).

Usage: python3 -I scripts/t30/pares_margin2.py
  -> http://127.0.0.1:8766  (same UI).
  Port 8766 is single-use: stop any other pares server first:
    pkill -f 'anotar/pares.py'; pkill -f 'pares_margin.py'
    python3 -I scripts/t30/pares_margin2.py   # re-judge pairs
  Labels go to /tmp/entropia-ml/t30/pair_labels_margin2.json.
"""
from pathlib import Path

NS = {"__name__": "pares_margin2",
      "__file__": "/tmp/entropia-ml/anotar/pares.py"}
src = Path("/tmp/entropia-ml/anotar/pares.py").read_text()
src = src.replace('ROOT = Path("/tmp/entropia-ml/t30/runs_upright")',
                  'ROOT = Path("/tmp/entropia-ml/t30/runs_margin2")')
src = src.replace('OUT = Path("/tmp/entropia-ml/t30/pair_labels.json")',
                  'OUT = Path("/tmp/entropia-ml/t30/pair_labels_margin2.json")')
exec(compile(src, "/tmp/entropia-ml/anotar/pares.py", "exec"), NS)

if __name__ == "__main__":
    from http.server import ThreadingHTTPServer

    print(f"{len(NS['ITEMS'])} pares (re-judge margen2) en "
          "http://127.0.0.1:8766")
    ThreadingHTTPServer(("127.0.0.1", 8766), NS["H"]).serve_forever()
