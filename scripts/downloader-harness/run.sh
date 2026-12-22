#!/bin/sh
# Downloader harness: the REAL app/src/main/cpp/ffmpegutils/downloader.c
# (compiled from app/src, never copied) driven through its JNI entry points
# by driver.c with a stub JNIEnv / JavaVM, on a host build of the FFmpeg
# version the app pins (firedown.ffmpegRelease), configured with the
# demuxers, decoders, parsers and muxer an HLS download uses.
#
# Cases, all HLS playlists of MPEG-TS segments made here (H.264 + AAC,
# 25 fps), each written to an mp4 by the real muxer and read back with the
# host's ffprobe:
#   continuous  4 x 10 s, one encode — the control
#   stitched    4 x 10 s encoded apart, timestamps RESTARTING at every
#               EXT-X-DISCONTINUITY (an ad-stitched Twitch/Kick VOD): the
#               muxer clamped each segment over the first (40 s of frames
#               in a file reading 10 s, dts running backwards)
#   preroll     a 2 s preroll, then 3 x 10 s whose clock restarts
#   overlap     the next segment starting 0.5 s BEFORE the last one ended
#               (the ffmpeg tool's 0.1 s backward rule)
#   pidswap     a 2 s preroll whose audio sits on the PID the main
#               content's video uses (Kick's CloudFront preroll), then a
#               reset
#   gap         a 60 s forward jump between segments (collapsed, as the
#               ffmpeg tool does past its 10 s dts_delta_threshold)
#   separate    a video-only and an audio-only rendition as two inputs,
#               6 x 10 s each with its clock restarting (the end-of-segment
#               A/V difference each splice absorbs is printed)
#   live        a playlist with no ENDLIST at a 1000 s clock, stopped after
#               3 s like a Finish: the recording starts at 0 (it started
#               34 s in when the start came from the probe)
#   silentad    an ad break whose ad has no audio stream (Pluto TV), 12 s;
#   silentpid   the same on another PID (a stale frame released after it);
#   silentfirst the same, the next part's SOUND arriving first;
#   silentshort the same, 5 s: the sound resumes where the picture is (it
#               resumed where the sound had stopped, and stayed early)
#   late        audio starting 21 s in, past the 512-packet start hold:
#               video at 0, the audio keeps its place
#   short       one encode whose playlist UNDERSTATES every segment (2 s
#               declared, 10 s real): the probe's total is reached early;
#               the bar must not sit at 100% before the end
# Checks: the file's duration and frame count, its audio decoding to its
# whole length (pidswap's decoded to 0 s before the fix), no dts going backwards
# (ffmpeg's "non monotonically increasing dts"), audio and video starting
# and ending together, the run's progress never over its total, and at
# 100% only on the closing callback.
# Then MUTANTS that must each fail a check: no timeline continuation; the
# start taken from the probe (not the first written packet); the progress cap
# at 100% instead of 99%.
# NOT covered here (reviewed by reading only): the start hold's +-1 s probed
# fallback for a slot it ended without (needs a file read out of time
# order) and its clone-failure path (needs a hook inside downloader.c).
#
#   sh scripts/downloader-harness/run.sh
#   MUTANTS=0 sh scripts/downloader-harness/run.sh
#
# Needs gcc, make, nasm, git, and ffmpeg/ffprobe with libx264 on the host
# to make the segments and read the outputs. FFmpeg's host build and the
# media are cached under $FIREDOWN_HARNESS_CACHE/downloader (default
# ~/.cache/firedown-harness); the FFmpeg source is shared with the GIF
# maker harness when it is already there.
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
SRC="$ROOT/app/src/main/cpp/ffmpegutils"
CACHE_ROOT=${FIREDOWN_HARNESS_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/firedown-harness}
CACHE="$CACHE_ROOT/downloader"
BUILD="$HERE/build"
JOBS=$(nproc 2>/dev/null || echo 4)
mkdir -p "$CACHE" "$BUILD/out" "$BUILD/mut"

for tool in gcc make git ffmpeg ffprobe; do
  command -v $tool > /dev/null || { echo "downloader-harness: $tool is needed" >&2; exit 2; }
done

# --- FFmpeg for the host (cached) ------------------------------------------
FFV=$(sed -n 's/^firedown.ffmpegRelease=v\([0-9.]*\)-.*/\1/p' "$ROOT/gradle.properties")
[ -n "$FFV" ] || { echo "no firedown.ffmpegRelease in gradle.properties" >&2; exit 2; }
FFSRC="$CACHE_ROOT/gifmaker/ffmpeg-$FFV/src"
if [ ! -f "$FFSRC/.ready" ]; then
  FFSRC="$CACHE/ffmpeg-$FFV/src"
  if [ ! -f "$FFSRC/.ready" ]; then
    rm -rf "$FFSRC"
    git -c advice.detachedHead=false clone -q --depth 1 --branch "n$FFV" https://github.com/FFmpeg/FFmpeg "$FFSRC"
    touch "$FFSRC/.ready"
  fi
fi
FF="$CACHE/ffmpeg-$FFV/inst"
if [ ! -f "$FF/.ready" ]; then
  echo "downloader-harness: building FFmpeg $FFV for the host (once, a few minutes)"
  rm -rf "$CACHE/ffmpeg-$FFV/build" "$FF"
  mkdir -p "$CACHE/ffmpeg-$FFV/build"
  if ! (cd "$CACHE/ffmpeg-$FFV/build" && "$FFSRC/configure" --prefix="$FF" \
        --disable-everything --disable-programs --disable-doc --enable-static --disable-shared \
        --disable-autodetect --disable-debug --enable-pthreads --enable-protocol=file,crypto \
        --enable-demuxer=hls,mpegts,mov,aac --enable-muxer=mp4,mov \
        --enable-decoder=h264,hevc,aac --enable-parser=h264,hevc,aac \
        --enable-bsf=aac_adtstoasc > configure.log 2>&1 && make -j"$JOBS" > make.log 2>&1 \
        && make install > install.log 2>&1); then
    echo "FFmpeg host build failed; logs in $CACHE/ffmpeg-$FFV/build" >&2
    exit 1
  fi
  touch "$FF/.ready"
fi

# --- media (cached) -----------------------------------------------------------
MEDIA="$CACHE/media-v2"
# PES: extra mpegts muxer options (silentpid: one audio frame per PES).
PES=""; ADELAY=""   # ADELAY: the sound starting a little after the picture
# seg <file> <seconds> <ts offset s> <sine Hz> [video pid] [audio pid]
seg() {
  [ -f "$1" ] && return 0
  pids=""
  [ -n "$5" ] && pids="-streamid 0:$5 -streamid 1:$6"
  ffmpeg -hide_banner -loglevel error -y -f lavfi -i "testsrc=size=320x180:rate=25" \
    $ADELAY -f lavfi -i "sine=frequency=$4:sample_rate=44100" -t "$2" \
    -c:v libx264 -preset ultrafast -g 25 -pix_fmt yuv420p -c:a aac -b:a 64k \
    -output_ts_offset "$3" $pids $PES -f mpegts "$1.tmp" && mv "$1.tmp" "$1"
}
# playlist <dir> <declared s> <seg>... ; "D" before a segment = a discontinuity
playlist() {
  dir=$1; decl=$2; shift 2
  {
    echo '#EXTM3U'; echo '#EXT-X-VERSION:3'; echo '#EXT-X-TARGETDURATION:10'
    echo '#EXT-X-PLAYLIST-TYPE:VOD'
    for s in "$@"; do
      case $s in
        D) echo '#EXT-X-DISCONTINUITY' ;;
        *:*) echo "#EXTINF:${s#*:},"; echo "${s%%:*}" ;;
        *) echo "#EXTINF:$decl,"; echo "$s" ;;
      esac
    done
    echo '#EXT-X-ENDLIST'
  } > "$dir/index.m3u8"
}
make_media() {
  [ -f "$MEDIA/.ready" ] && return 0
  rm -rf "$MEDIA"; mkdir -p "$MEDIA"
  echo "downloader-harness: making the playlists (once)"
  # continuous / short: one encode, cut by the hls muxer
  mkdir -p "$MEDIA/continuous" "$MEDIA/short"
  ffmpeg -hide_banner -loglevel error -y -f lavfi -i "testsrc=size=320x180:rate=25" \
    -f lavfi -i "sine=frequency=440:sample_rate=44100" -t 40 \
    -c:v libx264 -preset ultrafast -g 25 -pix_fmt yuv420p -c:a aac -b:a 64k \
    -f hls -hls_time 10 -hls_playlist_type vod -hls_segment_filename "$MEDIA/continuous/s%d.ts" \
    "$MEDIA/continuous/index.m3u8"
  cp "$MEDIA"/continuous/s*.ts "$MEDIA/short/"
  sed 's/^#EXTINF:[0-9.]*,/#EXTINF:2.000000,/; s/^#EXT-X-TARGETDURATION:.*/#EXT-X-TARGETDURATION:2/' \
    "$MEDIA/continuous/index.m3u8" > "$MEDIA/short/index.m3u8"
  # stitched: every segment its own clock from 0
  mkdir -p "$MEDIA/stitched"
  for i in 0 1 2 3; do seg "$MEDIA/stitched/s$i.ts" 10 0 $((300 + i * 100)); done
  playlist "$MEDIA/stitched" 10 s0.ts D s1.ts D s2.ts D s3.ts
  # preroll: 2 s, then a main whose clock restarts
  mkdir -p "$MEDIA/preroll"
  seg "$MEDIA/preroll/p.ts" 2 0 880
  for i in 0 1 2; do seg "$MEDIA/preroll/m$i.ts" 10 $((i * 10)) 440; done
  playlist "$MEDIA/preroll" 10 p.ts:2.0 D m0.ts m1.ts m2.ts
  # overlap: the second half starts 0.5 s before the first ended
  mkdir -p "$MEDIA/overlap"
  seg "$MEDIA/overlap/a.ts" 10 0 440
  seg "$MEDIA/overlap/b.ts" 10 9.5 660
  playlist "$MEDIA/overlap" 10 a.ts D b.ts
  # pidswap: preroll audio on 0x101 (257), main video on 0x101
  mkdir -p "$MEDIA/pidswap"
  seg "$MEDIA/pidswap/p.ts" 2 0 880 258 257
  for i in 0 1 2; do seg "$MEDIA/pidswap/m$i.ts" 10 $((i * 10)) 440 257 258; done
  playlist "$MEDIA/pidswap" 10 p.ts:2.0 D m0.ts m1.ts m2.ts
  # gap: 60 s forward between the two halves
  mkdir -p "$MEDIA/gap"
  seg "$MEDIA/gap/a.ts" 10 0 440
  seg "$MEDIA/gap/b.ts" 10 70 660
  playlist "$MEDIA/gap" 10 a.ts D b.ts
  # separate: a video-only and an audio-only rendition (two inputs, as the
  # merge path passes them), 6 x 10 s each restarting its clock. A 10 s AAC
  # segment is 431 frames = 10.009 s: each input re-anchors on its own, so
  # that difference is absorbed at every splice (the drift is printed).
  mkdir -p "$MEDIA/separate"
  for i in 0 1 2 3 4 5; do
    f="$MEDIA/separate/v$i.ts"; [ -f "$f" ] || ffmpeg -hide_banner -loglevel error -y \
      -f lavfi -i "testsrc=size=320x180:rate=25" -t 10 -c:v libx264 -preset ultrafast -g 25 \
      -pix_fmt yuv420p -an -f mpegts "$f"
    f="$MEDIA/separate/a$i.ts"; [ -f "$f" ] || ffmpeg -hide_banner -loglevel error -y \
      -f lavfi -i "sine=frequency=$((300 + i * 50)):sample_rate=44100" -t 10 -c:a aac -b:a 64k \
      -vn -f mpegts "$f"
  done
  playlist "$MEDIA/separate" 10 v0.ts D v1.ts D v2.ts D v3.ts D v4.ts D v5.ts
  mv "$MEDIA/separate/index.m3u8" "$MEDIA/separate/video.m3u8"
  playlist "$MEDIA/separate" 10 a0.ts D a1.ts D a2.ts D a3.ts D a4.ts D a5.ts
  mv "$MEDIA/separate/index.m3u8" "$MEDIA/separate/audio.m3u8"
  touch "$MEDIA/.ready"
}
make_media
# live: 20 x 2 s from one encode at a 1000 s clock, the playlist with no
# ENDLIST (FFmpeg reads it as live: it starts 3 segments from the end and
# reloads); the driver stops it after 3 s, like a Finish.
# late: an MP4 whose audio starts 21 s in. MP4 declares its tracks up front
# (an MPEG-TS stream first seen 21 s in is never probed, by the ffmpeg tool
# either), so the audio slot exists while its first packet comes after 525
# video packets, past the reader's 512-packet start hold: the hold ends
# without it, video at 0, the audio keeps its place.
LATE="$CACHE/late-v3"
if [ ! -f "$LATE/.ready" ]; then
  mkdir -p "$LATE"
  ffmpeg -hide_banner -loglevel error -y -t 30 -f lavfi -i "testsrc=size=320x180:rate=25" \
    -itsoffset 21 -t 9 -f lavfi -i "sine=frequency=440:sample_rate=44100" \
    -map 0:v -map 1:a -c:v libx264 -preset ultrafast -g 25 -pix_fmt yuv420p -c:a aac -b:a 64k \
    -f mp4 "$LATE/a.mp4"
  touch "$LATE/.ready"
fi
# silentad / silentshort: an ad break whose ad has NO audio stream (Pluto TV:
# every 30 s ad), 12 s and 5 s, between bumpers, every part on its own clock.
# The sound must resume where the PICTURE is, not where the sound stopped.
# silentpid: the ad's video on another PID, so the demuxer keeps the bumper's
# last video PES until that PID returns, AFTER the ad, and one audio frame per
# PES, so the next part's sound arrives before its picture (as on Pluto): that
# one stale frame must not carry the first sound back with it.
SILENT="$CACHE/silent-v6"
if [ ! -f "$SILENT/.ready" ]; then
  for n in silentad:12 silentshort:5 silentpid:12 silentfirst:12; do
    d="$SILENT/${n%:*}"; mkdir -p "$d"
    pid=""; PES=""
    [ "${n%:*}" = silentfirst ] && PES="-pes_payload_size 0"
    if [ "${n%:*}" = silentpid ]; then pid="-streamid 0:300 -output_ts_offset 40"; PES="-pes_payload_size 0"; ADELAY="-itsoffset 0.03"; fi
    seg "$d/m0.ts" 5 0 440; seg "$d/b0.ts" 5 0 880; seg "$d/b1.ts" 5 0 880; seg "$d/m1.ts" 10 5 440
    PES=""; ADELAY=""
    ffmpeg -hide_banner -loglevel error -y -f lavfi -i "testsrc=size=320x180:rate=25" -t "${n#*:}" \
      -c:v libx264 -preset ultrafast -g 25 -pix_fmt yuv420p $pid -f mpegts "$d/ad.ts"
    playlist "$d" 5 m0.ts D b0.ts D "ad.ts:${n#*:}" D b1.ts D m1.ts:10
  done
  touch "$SILENT/.ready"
fi
LIVE="$CACHE/live-v1"
if [ ! -f "$LIVE/.ready" ]; then
  mkdir -p "$LIVE"
  ffmpeg -hide_banner -loglevel error -y -f lavfi -i "testsrc=size=320x180:rate=25" \
    -f lavfi -i "sine=frequency=440:sample_rate=44100" -t 40 \
    -c:v libx264 -preset ultrafast -g 25 -pix_fmt yuv420p -c:a aac -b:a 64k -output_ts_offset 1000 \
    -f hls -hls_time 2 -hls_list_size 0 -hls_segment_filename "$LIVE/s%d.ts" "$LIVE/full.m3u8"
  grep -v -e ENDLIST -e PLAYLIST-TYPE "$LIVE/full.m3u8" > "$LIVE/index.m3u8"
  touch "$LIVE/.ready"
fi

# --- build ------------------------------------------------------------------
JDK=${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}
LIBS=$(PKG_CONFIG_PATH="$FF/lib/pkgconfig" pkg-config --static --libs libavformat libavcodec libavutil)
CFLAGS="-I $HERE/stub -I $SRC -I $FF/include -I $JDK/include -I $JDK/include/linux"
# The harness copy reports progress on EVERY packet (UPDATE_TIME_US 0): a
# local file muxes in milliseconds, and at the app's 50 ms a "sat at 100%"
# check would see a callback or two by luck. Only the cadence changes.
build() { # out-binary downloader-source
  sed 's/^#define UPDATE_TIME_US 50000ll$/#define UPDATE_TIME_US 0ll/' "$2" > "$1.downloader.c"
  grep -q '^#define UPDATE_TIME_US 0ll$' "$1.downloader.c" || { echo "UPDATE_TIME_US not found" >&2; exit 1; }
  gcc -g -O1 -w $CFLAGS -o "$1" "$HERE/driver.c" "$1.downloader.c" "$SRC/queue.c" "$SRC/utils.c" "$SRC/helpers.c" $LIBS -lpthread
}
build "$BUILD/driver" "$SRC/downloader.c"

FAILS=0
PASSES=0
pass() { PASSES=$((PASSES + 1)); echo "PASS $1"; }
fail() { FAILS=$((FAILS + 1)); echo "FAIL $1"; }
check() { if [ "$2" = 0 ]; then pass "$1"; else fail "$1 ($3)"; fi; }
val() { sed -n "s/^.*\b$2=\([^ ]*\).*/\1/p" "$1" | head -1; }
near() { awk "BEGIN{d=$1-($2); if (d<0) d=-d; exit !(d <= $3)}"; }
ok() { if "$@"; then echo 0; else echo 1; fi; }

# probe <mp4> → "dur vstart vdur astart adur frames backsteps"
probe() {
  dur=$(ffprobe -v error -show_entries format=duration -of csv=p=0 "$1")
  vs=$(ffprobe -v error -select_streams v -show_entries stream=start_time,duration -of csv=p=0 "$1")
  as=$(ffprobe -v error -select_streams a -show_entries stream=start_time,duration -of csv=p=0 "$1")
  fr=$(ffprobe -v error -select_streams v -count_packets -show_entries stream=nb_read_packets -of csv=p=0 "$1")
  back=$(ffmpeg -hide_banner -v warning -i "$1" -c copy -f null - 2>&1 | grep -c 'non monotonically' || true)
  echo "$dur ${vs%,*} ${vs#*,} ${as%,*} ${as#*,} $fr $back"
}

# case <binary> <prefix> <name> <expected s> <expected frames> [frames the demuxer may lose]
case_run() {
  B=$1; P=$2; N=$3; EXP=$4; FR=$5; LOSS=${6:-0}
  OUT="$BUILD/out/$P$N.mp4"
  rm -f "$OUT"
  if [ -f "$MEDIA/$N/video.m3u8" ]; then
    set -- "$MEDIA/$N/video.m3u8" "$MEDIA/$N/audio.m3u8"
  else
    set -- "$MEDIA/$N/index.m3u8"
  fi
  "$B" "$OUT" "$@" > "$BUILD/out/$P$N.txt" 2> "$BUILD/out/$P$N.err" || true
  T="$BUILD/out/$P$N.txt"
  check "$P$N: completes" "$(ok [ "$(val "$T" ret)" = 0 ])" "ret=$(val "$T" ret)"
  [ -s "$OUT" ] || { fail "$P$N: no output"; return; }
  set -- $(probe "$OUT")
  dur=$1 vstart=$2 vdur=$3 astart=$4 adur=$5 frames=$6 back=$7
  check "$P$N: ${EXP} s long" "$(ok near "$dur" "$EXP" 0.3)" "duration=$dur"
  check "$P$N: every frame ($FR)" "$(ok [ "$frames" -le "$FR" -a "$frames" -ge $((FR - LOSS)) ])" "frames=$frames"
  audio=$(ffmpeg -v error -i "$OUT" -map 0:a -ac 1 -ar 44100 -f s16le - 2>/dev/null | wc -c)
  audio=$(awk "BEGIN{printf \"%.2f\", $audio/88200}")
  check "$P$N: the audio decodes, all of it" "$(ok near "$audio" "$EXP" 0.3)" "decoded audio=${audio}s"
  check "$P$N: dts never backwards" "$(ok [ "$back" = 0 ])" "non-monotonic warnings=$back"
  check "$P$N: audio and video start together" "$(ok near "$vstart" "$astart" 0.15)" "v=$vstart a=$astart"
  check "$P$N: audio and video end together" "$(ok near "$(awk "BEGIN{print $vstart+$vdur}")" "$(awk "BEGIN{print $astart+$adur}")" 0.3)" "v=$vstart+$vdur a=$astart+$adur"
  echo "     $P$N: audio ends $(awk "BEGIN{printf \"%+.3f\", ($astart+$adur)-($vstart+$vdur)}") s after video"
  check "$P$N: progress never over its total" "$(ok [ "$(val "$T" over_total)" = 0 ])" "over_total=$(val "$T" over_total)"
  check "$P$N: progress at 100% only at the end" "$(ok [ "$(val "$T" at_total)" -le 1 ])" "at_total=$(val "$T" at_total)"
}

# The live case: the output starts at 0 (it started 34 s in when the start
# came from the probe, which reads the playlist's FIRST segment while the
# download starts 3 from the end), audio and video together.
live_case() { # binary prefix
  B=$1; P=$2; OUT="$BUILD/out/${P}live.mp4"
  rm -f "$OUT"
  STOP_AFTER_MS=3000 "$B" "$OUT" "$LIVE/index.m3u8" > "$BUILD/out/${P}live.txt" 2> "$BUILD/out/${P}live.err" || true
  [ -s "$OUT" ] || { fail "${P}live: no output"; return; }
  fst=$(ffprobe -v error -show_entries format=start_time -of csv=p=0 "$OUT")
  vs=$(ffprobe -v error -select_streams v -show_entries stream=start_time -of csv=p=0 "$OUT")
  as=$(ffprobe -v error -select_streams a -show_entries stream=start_time -of csv=p=0 "$OUT")
  dur=$(ffprobe -v error -show_entries format=duration -of csv=p=0 "$OUT")
  check "${P}live: the recording starts at 0" "$(ok near "$fst" 0 0.1)" "start=$fst"
  check "${P}live: audio and video start together" "$(ok near "$vs" "$as" 0.15)" "v=$vs a=$as"
  check "${P}live: the 3 live-edge segments (6 s)" "$(ok near "$dur" 6 0.5)" "duration=$dur"
  check "${P}live: dts never backwards" "$(ok [ "$(ffmpeg -hide_banner -v warning -i "$OUT" -c copy -f null - 2>&1 | grep -c 'non monotonically')" = 0 ])" ""
}

silent_case() { # binary prefix name ad-seconds
  B=$1; P=$2; N=$3; AD=$4; OUT="$BUILD/out/$P$N.mp4"
  rm -f "$OUT"
  "$B" "$OUT" "$SILENT/$N/index.m3u8" > "$BUILD/out/$P$N.txt" 2> "$BUILD/out/$P$N.err" || true
  [ -s "$OUT" ] || { fail "$P$N: no output"; return; }
  dur=$(ffprobe -v error -show_entries format=duration -of csv=p=0 "$OUT")
  # the one hole in the sound: "from to" (steps over 0.6 s; a PES is under 0.4)
  hole=$(ffprobe -v error -select_streams a -show_entries packet=dts_time -of csv=p=0 "$OUT" \
    | tr -d , | awk 'NR>1 && $1-p>0.6 {n++; a=p; b=$1} {p=$1} END{print n+0, a+0, b+0, p+0}')
  vh=$(ffprobe -v error -select_streams v -show_entries packet=dts_time -of csv=p=0 "$OUT" \
    | tr -d , | awk 'NR>1 && $1-p>0.2 {n++} {p=$1} END{print n+0}')
  set -- $hole
  check "$P$N: $((25 + AD)) s long" "$(ok near "$dur" $((25 + AD)) 0.4)" "duration=$dur"
  check "$P$N: no hole in the picture" "$(ok [ "$vh" = 0 ])" "holes=$vh"
  check "$P$N: one hole in the sound, the ad's" "$(ok [ "$1" = 1 ])" "holes=$1"
  check "$P$N: the sound stops when the ad starts (10 s)" "$(ok near "$2" 10 0.4)" "stops=$2"
  check "$P$N: the sound resumes when the ad ends ($((10 + AD)) s)" "$(ok near "$3" $((10 + AD)) 0.4)" "resumes=$3"
  check "$P$N: sound and picture end together" "$(ok near "$4" "$dur" 0.2)" "a=$4 v=$dur"
}

late_case() { # binary prefix
  B=$1; P=$2; OUT="$BUILD/out/${P}late.mp4"
  rm -f "$OUT"
  "$B" "$OUT" "$LATE/a.mp4" > "$BUILD/out/${P}late.txt" 2> "$BUILD/out/${P}late.err" || true
  [ -s "$OUT" ] || { fail "${P}late: no output"; return; }
  vs=$(ffprobe -v error -select_streams v -show_entries stream=start_time -of csv=p=0 "$OUT")
  as=$(ffprobe -v error -select_streams a -show_entries stream=start_time -of csv=p=0 "$OUT")
  fr=$(ffprobe -v error -select_streams v -count_packets -show_entries stream=nb_read_packets -of csv=p=0 "$OUT")
  check "${P}late: video starts at 0" "$(ok near "$vs" 0 0.1)" "v=$vs"
  check "${P}late: audio keeps its place (21 s)" "$(ok near "$as" 21 0.3)" "a=$as"
  check "${P}late: every frame (750)" "$(ok [ "$fr" = 750 ])" "frames=$fr"
}

suite() { # binary prefix
  case_run "$1" "$2" continuous 40 1000
  case_run "$1" "$2" stitched 40 1000
  case_run "$1" "$2" preroll 32 800
  case_run "$1" "$2" overlap 20 500
  # The mpegts demuxer drops the first PES of a PID whose stream type
  # changed (2 video frames here, before and after this fix; the ffmpeg tool
  # fails outright on this file: aac_adtstoasc on the new video).
  case_run "$1" "$2" pidswap 32 800 2
  case_run "$1" "$2" gap 20 500
  case_run "$1" "$2" short 40 1000
  case_run "$1" "$2" separate 60 1500
  live_case "$1" "$2"
  late_case "$1" "$2"
  silent_case "$1" "$2" silentad 12
  silent_case "$1" "$2" silentshort 5
  silent_case "$1" "$2" silentpid 12
  silent_case "$1" "$2" silentfirst 12
}

echo "== real =="
suite "$BUILD/driver" ""
echo "$PASSES passed, $FAILS failed"
STATUS=0
[ "$FAILS" = 0 ] || STATUS=1

if [ "${MUTANTS:-1}" = 1 ]; then
  mutant() { # name sed-expression
    m="$BUILD/mut/$1"
    mkdir -p "$m"
    sed "$2" "$SRC/downloader.c" > "$m/downloader.c"
    if cmp -s "$SRC/downloader.c" "$m/downloader.c"; then
      echo "MUTANT $1 did not apply" >&2; STATUS=1; return
    fi
    build "$m/driver" "$m/downloader.c"
    before=$FAILS
    suite "$m/driver" "mut-$1:" > "$m/log.txt" 2>&1 || true
    nf=$(grep -c '^FAIL' "$m/log.txt" || true)
    if [ "$nf" -gt 0 ]; then
      echo "PASS mutant $1 caught ($nf check(s) fail)"
    else
      echo "FAIL mutant $1 passed the harness — those checks have no teeth"; STATUS=1
    fi
    FAILS=$before
  }
  echo
  echo "== mutants (each must fail a check) =="
  mutant no-continuation 's/&& (downloader->input_format_ctx\[i\]->iformat->flags & AVFMT_TS_DISCONT);/\&\& 0;/'
  mutant join-near-position 's/newest + DISCONT_JOIN_US >= downloader->discont_start_us\[input_idx\]/newest >= pos - DISCONT_JUMP_US/'
  mutant probed-start 's/        downloader->start_time = downloader->start_first_us;/        (void) 0;/'
  mutant cap-at-100 's/progress_value > progress_total - progress_total \/ 100/progress_value > progress_total/; s/progress_value = progress_total - progress_total \/ 100;/progress_value = progress_total;/'
fi
exit $STATUS
