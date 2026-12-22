#!/bin/sh
# Thumbnailer harness: the REAL app/src/main/cpp/ffmpegutils/thumbnailer.c
# (compiled from app/src, never copied) driven through its JNI entry points by
# driver.c, under AddressSanitizer (leaks included) and UBSan, on the host
# FFmpeg the downloader harness builds (run that one first).
#
# What it checks: the search past a FLAT keyframe (black between a rating card
# and the film): which frame comes back for each position, that the head frame
# and an "exact" request are never moved, that a video flat throughout, or
# that ends first, still gives its first frame, a splice into another encode
# with ANOTHER PICTURE SIZE, several positions from one open file, a file cut
# short. Then MUTANTS that must each fail a check.
#
#   sh scripts/thumbnailer-harness/run.sh
#   MUTANTS=0 sh scripts/thumbnailer-harness/run.sh
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
SRC="$ROOT/app/src/main/cpp/ffmpegutils"
CACHE=${FIREDOWN_HARNESS_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/firedown-harness}
FFV=$(sed -n 's/^firedown.ffmpegRelease=v\([0-9.]*\)-.*/\1/p' "$ROOT/gradle.properties")
FF="$CACHE/downloader/ffmpeg-$FFV/inst"
[ -f "$FF/.ready" ] || { echo "thumbnailer-harness: run scripts/downloader-harness/run.sh first (it builds FFmpeg $FFV)" >&2; exit 2; }
MEDIA="$CACHE/thumbnailer/media-v1"
BUILD="$HERE/build"
mkdir -p "$BUILD"

# --- media (cached), a keyframe every 5 s -----------------------------------
if [ ! -f "$MEDIA/.ready" ]; then
  rm -rf "$MEDIA"; mkdir -p "$MEDIA"
  X="-c:v libx264 -preset ultrafast -pix_fmt yuv420p -g 125 -keyint_min 125 -sc_threshold 0"
  FFM="ffmpeg -hide_banner -loglevel error -y"
  card="color=c=0x301000:s=640x360:r=25:d=5,drawbox=x=200:y=120:w=240:h=120:c=white:t=fill"
  $FFM -f lavfi -i "$card" -f lavfi -i "color=c=black:s=640x360:r=25:d=20" -f lavfi -i "testsrc2=s=640x360:r=25:d=15" \
    -filter_complex "[0][1][2]concat=n=3:v=1[v]" -map '[v]' $X "$MEDIA/black5to25.mp4"
  $FFM -f lavfi -i "color=c=black:s=640x360:r=25:d=100" $X "$MEDIA/allblack.mp4"
  $FFM -f lavfi -i "color=c=black:s=640x360:r=25:d=7" $X "$MEDIA/shortblack.mp4"
  $FFM -f lavfi -i "testsrc2=s=640x360:r=25:d=40" $X "$MEDIA/picture.mp4"
  # Two encodes: 640x360 black, then 320x180, other H.264 parameters.
  $FFM -f lavfi -i "color=c=black:s=640x360:r=25:d=20" $X -bf 0 "$MEDIA/a.ts"
  $FFM -f lavfi -i "testsrc2=s=320x180:r=25:d=20" -c:v libx264 -pix_fmt yuv420p -g 125 -bf 3 "$MEDIA/b.ts"
  $FFM -f lavfi -i "color=c=black:s=320x180:r=25:d=80" -c:v libx264 -pix_fmt yuv420p -g 125 -bf 3 "$MEDIA/c.ts"
  printf 'file a.ts\nfile b.ts\n' > "$MEDIA/l1"; printf 'file a.ts\nfile c.ts\n' > "$MEDIA/l2"
  $FFM -f concat -i "$MEDIA/l1" -c copy "$MEDIA/splice.mp4"
  $FFM -f concat -i "$MEDIA/l2" -c copy "$MEDIA/spliceblack.mp4"
  # Cut short: the index says 40 s, the picture after ~10 s is not there.
  $FFM -i "$MEDIA/black5to25.mp4" -c copy -movflags +faststart "$MEDIA/fast.mp4"
  size=$(ffprobe -v error -select_streams v -show_entries packet=pos,pts_time -of csv=p=0 "$MEDIA/fast.mp4" | awk -F, '$1 >= 10 {print $2; exit}')
  head -c "$size" "$MEDIA/fast.mp4" > "$MEDIA/cut.mp4"
  touch "$MEDIA/.ready"
fi

JDK=${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}
CFLAGS="-I$HERE/stub -I$ROOT/scripts/downloader-harness/stub -I$FF/include -I$SRC -I$JDK/include -I$JDK/include/linux"
LIBS="-L$FF/lib -lavfilter -lavformat -lavcodec -lswresample -lswscale -lavutil -lm -lpthread"
build() {
  gcc -g -O1 -w -fsanitize=address,undefined -fno-sanitize-recover=undefined $CFLAGS -o "$1" \
    "$HERE/driver.c" "$2" "$SRC/utils.c" "$SRC/helpers.c" $LIBS
}

FAILS=0; PASSES=0; QUIET=0
# want <name> <pattern over the driver's whole output> <driver args>
want() {
  name=$1; pattern=$2; shift 2
  out=$(ASAN_OPTIONS=detect_leaks=1 timeout 60 "$DRIVER" "$@" 2>"$BUILD/err" | tr '\n' ';') || true
  if echo "$out" | grep -Eq "$pattern" && ! grep -Eq 'Sanitizer|runtime error' "$BUILD/err"; then
    PASSES=$((PASSES + 1)); [ $QUIET = 1 ] || echo "PASS $name: $out"
  else
    FAILS=$((FAILS + 1)); [ $QUIET = 1 ] || { echo "FAIL $name: $out"; grep -E 'Sanitizer|runtime error|#[0-4] ' "$BUILD/err" | head -8; }
  fi
}
cases() {
  M="$MEDIA"
  want "a picture is used as it is"            '^2000000 ret=0 512x288 .* picture renders=1;$' "$M/picture.mp4" 512 320 0 2000000
  want "past the black, the first picture"     '^2000000 ret=0 512x288 .* picture renders=1;$' "$M/black5to25.mp4" 512 320 0 2000000
  want "the default position searches too"     '^-1 ret=0 .* picture renders=1;$'              "$M/black5to25.mp4" 512 320 0 -1
  want "exact: that very moment"               '^6000000 ret=0 .* flat renders=1;$'            "$M/black5to25.mp4" 512 320 1 6000000
  want "position 0 is the head, black or not"  '^0 ret=0 .* flat renders=1;$'                  "$M/allblack.mp4" 512 320 0 0
  want "black throughout: its frame"           '^2000000 ret=0 .* flat renders=1;$'            "$M/allblack.mp4" 512 320 0 2000000
  want "the file ends first: its frame"        '^2000000 ret=0 .* flat renders=1;$'            "$M/shortblack.mp4" 512 320 0 2000000
  want "a splice into another size: a picture" '^2000000 ret=0 320x180 .* picture renders=1;$' "$M/splice.mp4" 0 0 0 2000000
  want "...black on both sides: the first"     '^2000000 ret=0 640x360 rgb=[0-2],[0-2],[0-2] flat renders=1;$' "$M/spliceblack.mp4" 0 0 0 2000000
  want "several positions, one open file"      '^2000000 .* picture .*;0 .* picture .*;30000000 .* picture .*;6000000 .* picture renders=1;$' "$M/black5to25.mp4" 512 320 0 2000000 0 30000000 6000000
  want "past the last keyframe: the last one"  '^6000000 ret=0 .* picture renders=1;$'         "$M/black5to25.mp4" 512 320 0 6000000
  want "a file cut short: the frame it has"    '^2000000 ret=0 .* rgb=0,0,0 flat renders=1;$'  "$M/cut.mp4" 512 320 0 2000000
}
build "$BUILD/driver" "$SRC/thumbnailer.c"
DRIVER="$BUILD/driver"
cases
echo "thumbnailer-harness: $PASSES passed, $FAILS failed"
[ $FAILS = 0 ] || exit 1
[ "${MUTANTS:-1}" = 0 ] && exit 0

# mutant <name> <sed expression>
mutant() {
  sed "$2" "$SRC/thumbnailer.c" > "$BUILD/mutant.c"
  cmp -s "$BUILD/mutant.c" "$SRC/thumbnailer.c" && { echo "MUTANT $1: did not apply"; exit 1; }
  build "$BUILD/mutant" "$BUILD/mutant.c"
  DRIVER="$BUILD/mutant"; FAILS=0; QUIET=1; cases; QUIET=0
  [ $FAILS -gt 0 ] || { echo "MUTANT $1: NOT CAUGHT"; exit 1; }
  echo "mutant caught ($FAILS): $1"
}
mutant "no search"                       's/search.from_us = thumbnail->exact ? 0 : seek_pos;/search.from_us = 0;/'
mutant "exact ignored"                   's/search.from_us = thumbnail->exact ? 0 : seek_pos;/search.from_us = seek_pos;/'
mutant "the decoder's size, not the frame's" 's/search->first = av_frame_clone(frame);/search->first = av_frame_clone(frame); if (search->first) search->first->width = 320, search->first->height = 180;/'
mutant "the flat frame leaks"            's/^    av_frame_free(&search.first);$//'
mutant "the last flat frame, not the first" 's/if (search->first == NULL) {/if (av_frame_free(\&search->first), 1) {/'
mutant "nothing kept when the file ends" 's/if (search.first != NULL) {/if (0) {/'
mutant "no last keyframe"                's/err = av_seek_frame(format_ctx, stream_index, ts, AVSEEK_FLAG_BACKWARD);/;/'
mutant "the head not sought again"       's/if (seek_pos <= 0 \&\& thumbnail->was_read) {/if (0) {/'
