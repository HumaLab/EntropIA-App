#!/usr/bin/env bash
# Export de piezas para redes: design/entropia-redes/ -> /home/agustin/entropia-redes-export/
# PNG @1x y @2x por artboard + MP4 (H.264 + AAC) y GIF de 04-animacion.html.
# Uso: bash scripts/design/export-redes.sh
set -euo pipefail

REPO="$(cd "$(dirname "$0")/../.." && pwd)"
SRC="$REPO/design/entropia-redes"
OUT="/home/agustin/entropia-redes-export"
CHROME="${CHROME:-google-chrome}"
PYBIN="/tmp/entropia-ml/venv/bin/python"
FPS=30        # video @ 30 fps (Reels/Stories)
GIF_FPS=15    # GIF a mitad de cadencia para entrar en 8 MB
# Single source of truth: timeline length lives in 04-animacion.html
# (window.ANIM_DUR_MS); read it here instead of hard-coding.
ANIM_HTML="$SRC/04-animacion.html"
DUR_MS="$("$PYBIN" -I -c "import re;html=open('$ANIM_HTML').read();m=re.search(r'var\s+DUR\s*=\s*(\d+)',html);print(m.group(1))")"
DUR_S="$("$PYBIN" -I -c "print($DUR_MS/1000)")"
MUSICA="$OUT/entropia-musica-20s.wav"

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

echo "== música original (sintetizada, sin descargas) =="
"$PYBIN" -I "$REPO/scripts/design/compose_music.py" "$MUSICA" --dur "$DUR_S"

echo "== frames 04-animacion ($FPS fps, $DUR_S s; dur auto-detectada de la página) =="
FRAMES="$(mktemp -d)"
"$PYBIN" -I "$REPO/scripts/design/render_frames.py" \
  "file://$SRC/04-animacion.html" "$FRAMES" --fps "$FPS"

echo "== MP4 (video + música) =="
ffmpeg -y -loglevel error -framerate "$FPS" -i "$FRAMES/frame_%03d.png" \
  -c:v libx264 -pix_fmt yuv420p -crf 20 -movflags +faststart \
  -vf "scale=1080:1920" "$FRAMES/silent.mp4"
# Durations match (video $DUR_S s, audio $DUR_S s), so -shortest never cuts video.
ffmpeg -y -loglevel error -i "$FRAMES/silent.mp4" -i "$MUSICA" \
  -c:v copy -c:a aac -b:a 192k -ar 48000 -ac 2 -shortest -movflags +faststart \
  "$OUT/04-animacion-1080x1920.mp4"
echo "MP4 $OUT/04-animacion-1080x1920.mp4 ($(stat -c%s "$OUT/04-animacion-1080x1920.mp4") bytes)"

echo "== GIF (sin audio) =="
ffmpeg -y -loglevel error -framerate "$FPS" -i "$FRAMES/frame_%03d.png" \
  -vf "fps=$GIF_FPS,scale=540:-1:flags=lanczos,palettegen" "$FRAMES/palette.png"
ffmpeg -y -loglevel error -framerate "$FPS" -i "$FRAMES/frame_%03d.png" -i "$FRAMES/palette.png" \
  -lavfi "fps=$GIF_FPS,scale=540:-1:flags=lanczos [x]; [x][1:v] paletteuse" \
  "$OUT/04-animacion-540.gif"
echo "GIF $OUT/04-animacion-540.gif ($(stat -c%s "$OUT/04-animacion-540.gif") bytes)"

rm -rf "$FRAMES"
echo "== listo: $OUT =="
ls -la "$OUT"
