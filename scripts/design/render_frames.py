#!/usr/bin/env python3
"""Render determinista de frames de 04-animacion.html via Playwright.

Cada frame carga el artboard con ?t=<ms>, por lo que el estado no depende
del reloj de animación: el mismo t siempre produce el mismo PNG.
Uso: render_frames.py <artboard-url> <out-dir> [--fps 15] [--dur 10000]
"""
import sys
from playwright.sync_api import sync_playwright

CHROME = "/usr/bin/google-chrome"


def main() -> None:
    url = sys.argv[1]
    out = sys.argv[2]
    fps = 15
    dur = 10000
    for i, a in enumerate(sys.argv[3:]):
        if a == "--fps":
            fps = int(sys.argv[4 + i])
        if a == "--dur":
            dur = int(sys.argv[4 + i])
    n = int(dur / 1000 * fps)
    with sync_playwright() as p:
        browser = p.chromium.launch(executable_path=CHROME,
                                    args=["--no-first-run", "--disable-gpu",
                                          "--hide-scrollbars"])
        page = browser.new_page(viewport={"width": 1080, "height": 1920})
        for i in range(n):
            t = int(round(i * 1000 / fps))
            page.goto(f"{url}?t={t}", wait_until="load")
            page.screenshot(path=f"{out}/frame_{i:03d}.png")
            if i % 30 == 0:
                print(f"frame {i + 1}/{n} (t={t}ms)", flush=True)
        browser.close()
    print(f"OK {n} frames en {out}", flush=True)


if __name__ == "__main__":
    main()
