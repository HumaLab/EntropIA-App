#!/usr/bin/env python3
"""Deterministic frame renderer for 04-animacion.html via Playwright.

Each frame loads the artboard with ?t=<ms>, so state does not depend on
the animation clock: the same t always produces the same PNG.
Usage: render_frames.py <artboard-url> <out-dir> [--fps 15] [--dur MS]

When --dur is omitted, the duration is read from the page itself
(window.ANIM_DUR_MS, single source of truth in 04-animacion.html).
"""
import re
import sys
from playwright.sync_api import sync_playwright

CHROME = "/usr/bin/google-chrome"


def read_dur_from_page(page, url: str) -> int:
    """Return window.ANIM_DUR_MS exposed by the artboard."""
    page.goto(url, wait_until="load")
    dur = page.evaluate("window.ANIM_DUR_MS")
    if dur is None:
        raise RuntimeError("page does not expose window.ANIM_DUR_MS")
    return int(dur)


def read_dur_from_source(url: str) -> int:
    """Fallback: parse DUR from the HTML source without JS evaluation."""
    import urllib.request
    with urllib.request.urlopen(url) as r:
        html = r.read().decode("utf-8", "replace")
    m = re.search(r"var\s+DUR\s*=\s*(\d+)", html)
    if not m:
        raise RuntimeError("could not find DUR in page source")
    return int(m.group(1))


def main() -> None:
    url = sys.argv[1]
    out = sys.argv[2]
    fps = 30
    dur = None
    args = sys.argv[3:]
    for i, a in enumerate(args):
        if a == "--fps":
            fps = int(args[i + 1])
        if a == "--dur":
            dur = int(args[i + 1])
    with sync_playwright() as p:
        browser = p.chromium.launch(executable_path=CHROME,
                                    args=["--no-first-run", "--disable-gpu",
                                          "--hide-scrollbars"])
        page = browser.new_page(viewport={"width": 1080, "height": 1920})
        if dur is None:
            try:
                dur = read_dur_from_page(page, url)
            except Exception:
                dur = read_dur_from_source(url)
            print(f"dur auto-detected: {dur} ms", flush=True)
        n = int(dur / 1000 * fps)
        for i in range(n):
            t = int(round(i * 1000 / fps))
            if t >= dur:
                t = dur - 1
            page.goto(f"{url}?t={t}", wait_until="load")
            page.screenshot(path=f"{out}/frame_{i:03d}.png")
            if i % 30 == 0:
                print(f"frame {i + 1}/{n} (t={t}ms)", flush=True)
        browser.close()
    print(f"OK {n} frames en {out}", flush=True)


if __name__ == "__main__":
    main()
