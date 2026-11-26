#!/usr/bin/env bash
# Export de piezas para redes: design/entropia-redes/ -> /home/agustin/entropia-redes-export/
# PNG @1x y @2x por artboard + MP4 (H.264) y GIF de 04-animacion.html.
# Uso: bash scripts/design/export-redes.sh
set -euo pipefail

REPO="$(cd "$(dirname "$0")/../.." && pwd)"
SRC="$REPO/design/entropia-redes"
OUT="/home/agustin/entropia-redes-export"
CHROME="${CHROME:-google-chrome}"
FPS=30        # video @ 30 fps (Reels/Stories)
GIF_FPS=15    # GIF a mitad de cadencia para entrar en 8 MB
DUR_MS=10000

mkdir -p "$OUT"
shot() { # shot <width> <height> <scale> <url> <dest>
  "$CHROME" --headless=new --no-first-run --disable-gpu --hide-scrollbars \
    --window-size="$1,$2" --force-device-scale-factor="$3" \
    --screenshot="$5" "$4" >/dev/null 2>&1
  echo "PNG $5 ($(stat -c%s "$5") bytes)"
}

echo "== PNG estáticos =="
shot 1080 1350 1 "file://$SRC/01-hero.html"      "$OUT/01-hero-1080x1350.png"
shot 1080 1350 2 "file://$SRC/01-hero.html"      "$OUT/01-hero-1080x1350@2x.png"
shot 1080 1920 1 "file://$SRC/02-secuencia.html" "$OUT/02-secuencia-1080x1920.png"
shot 1080 1920 2 "file://$SRC/02-secuencia.html" "$OUT/02-secuencia-1080x1920@2x.png"
shot 1200 675  1 "file://$SRC/03-funciones.html" "$OUT/03-funciones-1200x675.png"
shot 1200 675  2 "file://$SRC/03-funciones.html" "$OUT/03-funciones-1200x675@2x.png"
shot 1080 1920 1 "file://$SRC/04-animacion.html?t=$DUR_MS" "$OUT/04-animacion-poster-1080x1920.png"
shot 1080 1920 2 "file://$SRC/04-animacion.html?t=$DUR_MS" "$OUT/04-animacion-poster-1080x1920@2x.png"

echo "== frames 04-animacion ($FPS fps, $((DUR_MS / 1000)) s) =="
FRAMES="$(mktemp -d)"
/tmp/entropia-ml/venv/bin/python "$REPO/scripts/design/render_frames.py" \
  "file://$SRC/04-animacion.html" "$FRAMES" --fps "$FPS" --dur "$DUR_MS"

echo "== MP4 =="
ffmpeg -y -loglevel error -framerate "$FPS" -i "$FRAMES/frame_%03d.png" \
  -c:v libx264 -pix_fmt yuv420p -crf 20 -movflags +faststart \
  -vf "scale=1080:1920" "$OUT/04-animacion-1080x1920.mp4"
echo "MP4 $OUT/04-animacion-1080x1920.mp4 ($(stat -c%s "$OUT/04-animacion-1080x1920.mp4") bytes)"

echo "== GIF =="
ffmpeg -y -loglevel error -framerate "$FPS" -i "$FRAMES/frame_%03d.png" \
  -vf "fps=$GIF_FPS,scale=540:-1:flags=lanczos,palettegen" "$FRAMES/palette.png"
ffmpeg -y -loglevel error -framerate "$FPS" -i "$FRAMES/frame_%03d.png" -i "$FRAMES/palette.png" \
  -lavfi "fps=$GIF_FPS,scale=540:-1:flags=lanczos [x]; [x][1:v] paletteuse" \
  "$OUT/04-animacion-540.gif"
echo "GIF $OUT/04-animacion-540.gif ($(stat -c%s "$OUT/04-animacion-540.gif") bytes)"

rm -rf "$FRAMES"
echo "== listo: $OUT =="
ls -la "$OUT"
