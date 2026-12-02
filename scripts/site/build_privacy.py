#!/usr/bin/env python3
"""Build the public GitHub Pages site for EntropIA App.

Renders docs/play-store/politica-de-privacidad.md into a self-contained
HTML page (no JavaScript, no external resources) at
<out>/privacidad/index.html, plus a minimal landing page. The privacy
URL is linked from Google Play, so its path must never change:
https://humalab.github.io/EntropIA-App/privacidad/

Usage: python scripts/site/build_privacy.py --out _site
"""
from __future__ import annotations

import argparse
import html
from pathlib import Path

import markdown

ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / "docs" / "play-store" / "politica-de-privacidad.md"

STYLE = """
:root { color-scheme: light dark; }
body { margin: 0; font: 16px/1.6 system-ui, -apple-system, "Segoe UI", Roboto, sans-serif;
       background: #fbfaf7; color: #1d1d1b; }
main { max-width: 46rem; margin: 0 auto; padding: 2.5rem 1.25rem 4rem; }
h1 { font-size: 1.9rem; line-height: 1.25; margin: 0 0 .5rem; }
h2 { font-size: 1.25rem; margin: 2rem 0 .5rem; }
table { border-collapse: collapse; width: 100%; margin: 1rem 0; font-size: .95rem; }
th, td { border: 1px solid #d8d4cc; padding: .5rem .6rem; text-align: left; vertical-align: top; }
th { background: #efece5; }
code { font-size: .9em; }
a { color: #8a3b12; }
footer { margin-top: 3rem; font-size: .85rem; color: #6b675f; }
@media (prefers-color-scheme: dark) {
  body { background: #14151a; color: #e8e6e1; }
  th { background: #23252d; } th, td { border-color: #3a3d47; }
  a { color: #f0a070; } footer { color: #a39f97; }
}
"""


def page(title: str, body: str) -> str:
    return (
        "<!doctype html>\n<html lang=\"es\">\n<head>\n<meta charset=\"utf-8\">\n"
        "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n"
        f"<title>{html.escape(title)}</title>\n<style>{STYLE}</style>\n</head>\n"
        f"<body>\n<main>\n{body}\n<footer>EntropIA App · HLab (hlab.com.ar)</footer>\n"
        "</main>\n</body>\n</html>\n"
    )


def build(out: Path) -> Path:
    text = SOURCE.read_text(encoding="utf-8")
    body = markdown.markdown(text, extensions=["tables"], output_format="html")
    target = out / "privacidad" / "index.html"
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(page("Política de privacidad de EntropIA App", body), encoding="utf-8")
    landing = (
        "<h1>EntropIA App</h1>\n<p>Herramienta de campo para registrar fuentes "
        "históricas y entrevistas en el teléfono.</p>\n"
        "<p><a href=\"privacidad/\">Política de privacidad</a></p>"
    )
    (out / "index.html").write_text(page("EntropIA App", landing), encoding="utf-8")
    (out / ".nojekyll").write_text("", encoding="utf-8")
    return target


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--out", type=Path, default=Path("_site"))
    args = parser.parse_args()
    print(build(args.out))


if __name__ == "__main__":
    main()
