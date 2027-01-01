#!/bin/sh
# A picture in every image format a site can serve, on one page, to see
# which ones the phone shows in the Captured sheet and in Downloads now that
# no FFmpeg decoder backs Glide up (Android's decoders only).
#
#   sh scripts/image-format-page/make.sh [outdir]     (default build/image-format-page)
#   cd build/image-format-page && python3 -m http.server 8765
#   adb reverse tcp:8765 tcp:8765, then open http://127.0.0.1:8765/ in Firedown
#
# Needs ffmpeg (libaom, libjxl, libopenjpeg, libx265 as available) and
# ImageMagick (WebP, HEIC). A format the tools here cannot write is left out
# of the page and named on stdout.
set -u
OUT=${1:-build/image-format-page}
mkdir -p "$OUT"
cd "$OUT" || exit 1
rm -f ./*.jpg ./*.png ./*.gif ./*.webp ./*.bmp ./*.ico ./*.tif ./*.avif ./*.jxl ./*.jp2 ./*.svg ./index.html
# Every format gets a picture of its own: the Captured sheet folds pictures
# whose perceptual hash is close, so one picture in fifteen formats shows as a
# handful of tiles. Each source ends by itself (-t 2 on the input): palettegen waits for
# the end of its input, and an endless source made split buffer every frame
# (ffmpeg grew until the machine killed it). The sources and flips below were
# picked so no two pictures hash within the sheet's fold distance.
src() { n=${1%%,*}; echo "-f lavfi -t 2 -i $n=size=480x320:rate=10${1#"$n"}"; }
ff() { ffmpeg -v error -y "$@" >/dev/null 2>&1; }
made=""
add() { [ -s "$1" ] && made="$made $1" || echo "not made: $1 ($2)"; }
still() { ff $(src "$1") -frames:v 1 "$2"; }

still testsrc2 base.png; add base.png "PNG"
ff $(src smptebars,hflip) -frames:v 1 -q:v 3 jpeg.jpg; add jpeg.jpg "JPEG"
still mandelbrot mandel.png
convert mandel.png -quality 85 -interlace Plane progressive.jpg; add progressive.jpg "progressive JPEG"
rm -f mandel.png
ff $(src life) -filter_complex "[0:v]split[a][b];[a]palettegen[p];[b][p]paletteuse" -loop 0 animated.gif
add animated.gif "animated GIF"
ff $(src cellauto) -plays 0 -f apng animated.png; add animated.png "APNG"
still gradients,hflip grad.png
convert grad.png -quality 80 still.webp; add still.webp "WebP"
rm -f grad.png
ff $(src sierpinski,transpose=1) -filter_complex "[0:v]split[a][b];[a]palettegen[p];[b][p]paletteuse" -loop 0 sier.gif
convert sier.gif -coalesce -loop 0 -quality 70 animated.webp; add animated.webp "animated WebP"
rm -f sier.gif
still rgbtestsrc,vflip bitmap.bmp; add bitmap.bmp "BMP"
still colorspectrum spectrum.png
convert spectrum.png -resize 64x64 icon.ico; add icon.ico "ICO"
rm -f spectrum.png
still testsrc image.tif; add image.tif "TIFF"
still yuvtestsrc,vflip yuv.png
ff -i yuv.png -c:v libaom-av1 -still-picture 1 -crf 30 -pix_fmt yuv420p image.avif; add image.avif "AVIF 4:2:0"
still mandelbrot,hflip yuv.png
ff -i yuv.png -c:v libaom-av1 -still-picture 1 -crf 30 -pix_fmt yuv444p image444.avif; add image444.avif "AVIF 4:4:4"
rm -f yuv.png
ff $(src cellauto,hflip) -c:v libaom-av1 -crf 40 -cpu-used 8 -pix_fmt yuv420p -f avif animated.avif; add animated.avif "animated AVIF"
# HEIC: neither tool here writes it (ImageMagick falls back to PNG under the
# name). Media3's test photo, when HEIC=<path> names it or the hls-harness
# cache holds it; else drop a real image.heic next to the page by hand.
HEIC=${HEIC:-$(ls "$HOME"/.cache/firedown-harness/androidx-media-*/libraries/test_data/src/test/assets/media/heif/sample_still_photo.heic 2>/dev/null | tail -1)}
[ -n "$HEIC" ] && [ -s "$HEIC" ] && cp "$HEIC" image.heic
[ -s image.heic ] && made="$made image.heic" || echo "not made: image.heic (HEIC)"
still smptehdbars chart.png
ff -i chart.png -c:v libjxl image.jxl; add image.jxl "JPEG XL"
still testsrc2,transpose=1 bars.png
ff -i bars.png -c:v libopenjpeg image.jp2; add image.jp2 "JPEG 2000"
rm -f chart.png bars.png
cat > vector.svg <<'SVG'
<svg xmlns="http://www.w3.org/2000/svg" width="480" height="320" viewBox="0 0 480 320">
<rect width="480" height="320" fill="#ff716c"/><circle cx="240" cy="160" r="110" fill="#ffb58a"/>
<text x="240" y="175" font-size="48" text-anchor="middle" fill="#460005">SVG</text></svg>
SVG
add vector.svg "SVG"

{
    echo '<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width">'
    echo '<title>Image formats</title><style>figure{display:inline-block;margin:6px;width:46%}'
    echo 'img{width:100%;background:#ddd}figcaption{font:14px sans-serif}</style>'
    for f in $made; do
        echo "<figure><img src=\"$f\" alt=\"$f\"><figcaption>$f · <a href=\"$f\" download>download</a></figcaption></figure>"
    done
} > index.html
echo "page: $OUT/index.html ($(echo $made | wc -w) formats)"
