#!/bin/sh
# The Java HLS download path (app/.../hls/) on a JDK, with no phone.
#
# Compiles the REAL HlsMediaPlaylist / HlsRemuxer / HlsDownloader / TsTail
# (and SafeHeaders) together with Media3's own sources (common, container,
# decoder, extractor, muxer at the app's pinned version, cloned from
# github.com/androidx/media: Google's Maven is not reachable from every
# build box), against Robolectric's android-all for the framework classes,
# then drives them against HLS streams ffmpeg makes, served by a local
# server with fault switches. Outputs are checked with ffprobe, and against
# ffmpeg's own remux where ffmpeg is a fair reference.
#
# Needs: a JDK 17+, git, ffmpeg + ffprobe (libx264, libx265, libmp3lame).
# MEDIA3_SRC=<checkout of androidx/media at the tag below> skips the clone.
set -u
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
MEDIA3_TAG=1.11.2
CACHE=${FIREDOWN_HARNESS_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/firedown-harness}
MAVEN=$CACHE/maven
mkdir -p "$MAVEN"
OUT=$(mktemp -d)
# KEEP=1 keeps the fixtures and outputs (printed at the end) for a look.
if [ "${KEEP:-0}" = 1 ]; then
    trap 'echo "kept: $OUT/work"' EXIT
else
    trap 'rm -rf "${OUT:?}"' EXIT
fi

for t in javac java git make pkg-config; do
    command -v "$t" >/dev/null 2>&1 || { echo "missing: $t" >&2; exit 2; }
done

# The probe's reference is FFmpeg 9.1 (the version the app ships), not
# whatever the system has: its ffprobe names the formats and codecs the Java
# probe is checked against. Built once into the cache (about ten minutes);
# FFPROBE_REF / FFMPEG_REF point at another build. The fixtures are made
# with the full 9.1 below (it has the encoders).
REF_FFMPEG_TAG=n9.1
if [ -z "${FFPROBE_REF:-}" ]; then
    R=$CACHE/ffmpeg-9.1-probe
    if [ ! -x "$R/inst/bin/ffprobe" ]; then
        echo "building FFmpeg $REF_FFMPEG_TAG for the probe reference ..."
        rm -rf "$R"
        mkdir -p "$R/build"
        git clone -q --depth 1 --branch "$REF_FFMPEG_TAG" https://github.com/FFmpeg/FFmpeg.git "$R/src"
        (cd "$R/build" && "$R/src/configure" --prefix="$R/inst" --disable-doc --disable-ffplay \
            --disable-debug --disable-autodetect --enable-zlib >/dev/null \
            && make -j"$(nproc)" >/dev/null 2>&1 && make install >/dev/null 2>&1) \
            || { echo "FFmpeg $REF_FFMPEG_TAG build failed" >&2; exit 2; }
    fi
    FFPROBE_REF=$R/inst/bin/ffprobe
    FFMPEG_REF=$R/inst/bin/ffmpeg
fi
export FFPROBE_REF FFMPEG_REF="${FFMPEG_REF:-ffmpeg}"

# Every section makes its fixtures with FFmpeg 9.1, and the sections that
# compare against FFmpeg compare against 9.1 (the DASH section against its
# dash demuxer): a second 9.1 build with the encoders the fixtures use (GPL
# for libx264/libx265) and libxml2. Built once into the cache, again when
# the feature list below changes; FFMPEG91_BIN points at another build's
# bin directory. The probe's reference stays the build above (the formats
# the app's FFmpeg knows).
FULL_FEATURES="--enable-gpl --enable-libx264 --enable-libx265 --enable-libvpx --enable-libopus \
--enable-libmp3lame --enable-libvorbis --enable-libtheora --enable-libwebp --enable-libsvtav1 \
--enable-libaom --enable-libjxl --enable-libdav1d --enable-libxml2"
if [ -z "${FFMPEG91_BIN:-}" ]; then
    F=$CACHE/ffmpeg-9.1-full
    if [ ! -x "$F/inst/bin/ffmpeg" ] || [ "$(cat "$F/features" 2>/dev/null)" != "$FULL_FEATURES" ]; then
        for dep in x264 x265 vpx opus vorbis theora libwebp SvtAv1Enc aom libjxl dav1d libxml-2.0; do
            pkg-config --exists "$dep" || { echo "missing: $dep development files (apt install libx264-dev libx265-dev libvpx-dev libopus-dev libmp3lame-dev libvorbis-dev libtheora-dev libwebp-dev libsvtav1enc-dev libaom-dev libjxl-dev libdav1d-dev libxml2-dev)" >&2; exit 2; }
        done
        echo "building FFmpeg $REF_FFMPEG_TAG with the fixtures' encoders (about fifteen minutes, once) ..."
        rm -rf "$F"
        mkdir -p "$F/build"
        git -c advice.detachedHead=false clone -q --depth 1 --branch "$REF_FFMPEG_TAG" \
            https://github.com/FFmpeg/FFmpeg.git "$F/src"
        # shellcheck disable=SC2086
        (cd "$F/build" && "$F/src/configure" --prefix="$F/inst" --disable-doc --disable-ffplay \
            --disable-debug --disable-autodetect --enable-zlib $FULL_FEATURES >/dev/null \
            && make -j"$(nproc)" >/dev/null 2>&1 && make install >/dev/null 2>&1) \
            || { echo "FFmpeg $REF_FFMPEG_TAG (full) build failed" >&2; exit 2; }
        printf '%s' "$FULL_FEATURES" > "$F/features"
    fi
    FFMPEG91_BIN=$F/inst/bin
fi
if [ -n "${FFMPEG91_BIN:-}" ]; then
    PATH=$FFMPEG91_BIN:$PATH
    export PATH
fi

fetch() {
    g=$(echo "$1" | tr . /)
    f="$2-$3.jar"
    if [ ! -f "$MAVEN/$f" ]; then
        n=0
        until curl -fsS -o "$MAVEN/$f.part" "https://repo1.maven.org/maven2/$g/$2/$3/$f"; do
            n=$((n + 1)); [ $n -ge 5 ] && { echo "download failed: $f" >&2; exit 1; }
            sleep $((n * 3))
        done
        mv "$MAVEN/$f.part" "$MAVEN/$f"
    fi
    echo "$MAVEN/$f"
}

CP="$(fetch org.robolectric android-all 16-robolectric-13921718)"
CP="$CP:$(fetch com.google.guava guava 33.3.1-android)"
CP="$CP:$(fetch com.google.guava failureaccess 1.0.2)"
CP="$CP:$(fetch org.checkerframework checker-qual 3.13.0)"
CP="$CP:$(fetch com.google.errorprone error_prone_annotations 2.36.0)"
CP="$CP:$(fetch com.squareup.okhttp3 okhttp-jvm 5.5.0)"
CP="$CP:$(fetch com.squareup.okio okio-jvm 3.18.1)"
CP="$CP:$(fetch org.jetbrains.kotlin kotlin-stdlib 2.1.21)"

M3=${MEDIA3_SRC:-$CACHE/androidx-media-$MEDIA3_TAG}
if [ ! -d "$M3/libraries/muxer" ]; then
    echo "cloning androidx/media $MEDIA3_TAG ..."
    rm -rf "$M3"
    GIT_LFS_SKIP_SMUDGE=1 git clone -q --depth 1 --branch "$MEDIA3_TAG" \
        https://github.com/androidx/media "$M3" || exit 1
fi

# Media3, compiled once per tag and cached.
M3CLS=$CACHE/media3-classes-$MEDIA3_TAG
if [ ! -f "$M3CLS/.done" ]; then
    echo "compiling Media3 $MEDIA3_TAG ..."
    rm -rf "$M3CLS" && mkdir -p "$M3CLS"
    find "$HERE/stub/compile" "$M3/libraries/common/src/main/java" \
        "$M3/libraries/container/src/main/java" "$M3/libraries/decoder/src/main/java" \
        "$M3/libraries/extractor/src/main/java" "$M3/libraries/muxer/src/main/java" \
        -name '*.java' > "$OUT/m3.txt"
    javac -nowarn -proc:none -encoding UTF-8 -cp "$CP" -d "$M3CLS" @"$OUT/m3.txt" \
        2>&1 | grep -v '^Note:\|Picked up' || true
    [ -f "$M3CLS/androidx/media3/muxer/Mp4Muxer.class" ] || { echo "Media3 compile failed" >&2; exit 1; }
    touch "$M3CLS/.done"
fi

APP=$ROOT/app/src/main/java/com/solarized/firedown
mkdir -p "$OUT/rt" "$OUT/cls"
javac -nowarn -d "$OUT/rt" $(find "$HERE/stub/runtime" -name '*.java') -cp "$CP" \
    2>&1 | grep -v 'Picked up' || true
javac -nowarn -proc:none -encoding UTF-8 -cp "$M3CLS:$CP" -d "$OUT/cls" \
    "$APP"/hls/*.java "$ROOT/app/src/main/java/androidx/media3/muxer/FiredownBoxes.java" "$APP/okhttp/SafeHeaders.java" "$APP/sync/StallGuard.java" "$APP/utils/CredentialHeaders.java" "$HERE/HlsHarness.java" "$HERE/ExoticCodecs.java" "$HERE/ExtractAudio.java" "$HERE/OggWriterCheck.java" "$HERE/SingleFiles.java" "$HERE/ProbeHarness.java" "$HERE/Keyframes.java" "$HERE/SabrRemux.java" "$HERE/Interlaced.java" "$HERE/LiveFile.java" "$HERE/FileCopyCheck.java" "$HERE/Stills.java" "$HERE/DashHarness.java" "$HERE/ClearKeyHarness.java" "$APP/sabr/Fmp4Muxer.java" "$HERE/stub/compile/com/solarized/firedown/BuildConfig.java" "$HERE/stub/compile/com/solarized/firedown/sabr/SabrDownloader.java" \
    2>&1 | grep -v 'Picked up\|^Note:' || true
[ -f "$OUT/cls/HlsHarness.class" ] || { echo "harness compile failed" >&2; exit 1; }

mkdir -p "$OUT/work"
# Media3's own test streams: the exotic-codec fixtures (AC-4, DTS, MPEG-H, IAMF...).
export MEDIA3_MEDIA="$M3/libraries/test_data/src/test/assets/media"
export PROBE_FIXTURES="$HERE/fixtures"
# The runtime stubs come first: android-all's Build, Log and VMRuntime reach native code.
java -cp "$OUT/rt:$OUT/cls:$M3CLS:$CP" HlsHarness "$OUT/work" >"$OUT/run.log" 2>&1
status=$?
grep -v 'Picked up' "$OUT/run.log"

# Mutants: each must make the harness fail (MUTANTS=0 skips them; they run
# only when the real code passes, or a broken fixture would kill them all).
if [ "${MUTANTS:-1}" = 1 ] && [ $status = 0 ]; then
    mutate() {
        # name file from to [from2 to2]: a second pair for a defense in two parts.
        name=$1 file=$2
        # MUTANT_ONLY=<regex>: only the mutants whose name matches.
        if [ -n "${MUTANT_ONLY:-}" ] && ! printf '%s' "$name" | grep -qiE -- "$MUTANT_ONLY"; then return 0; fi
        shift 2
        rm -rf "$OUT/mut" && mkdir -p "$OUT/mut/src" "$OUT/mut/cls"
        cp "$APP"/hls/*.java "$ROOT/app/src/main/java/androidx/media3/muxer/FiredownBoxes.java" "$OUT/mut/src/"
        python3 - "$OUT/mut/src/$file" "$@" <<'PY' || { echo "mutant $name: pattern not found" >&2; status=1; return 1; }
import os, sys
# Pairs of from/to; an argument "@Other.java" moves to another file.
p = sys.argv[1]
args = sys.argv[2:]
files = {}
i = 0
while i < len(args):
    if args[i].startswith("@"):
        p = os.path.join(os.path.dirname(p), args[i][1:])
        i += 1
        continue
    a, b = args[i], args[i + 1]
    s = files.get(p) or open(p).read()
    if a not in s:
        sys.exit(1)
    files[p] = s.replace(a, b, 1)
    i += 2
for p, s in files.items():
    open(p, "w").write(s)
PY
        javac -nowarn -proc:none -encoding UTF-8 -cp "$M3CLS:$CP" -d "$OUT/mut/cls" \
            "$OUT"/mut/src/*.java "$APP/okhttp/SafeHeaders.java" "$APP/sync/StallGuard.java" "$APP/utils/CredentialHeaders.java" "$HERE/HlsHarness.java" "$HERE/ExoticCodecs.java" "$HERE/ExtractAudio.java" "$HERE/OggWriterCheck.java" "$HERE/SingleFiles.java" "$HERE/ProbeHarness.java" "$HERE/Keyframes.java" "$HERE/SabrRemux.java" "$HERE/Interlaced.java" "$HERE/LiveFile.java" "$HERE/FileCopyCheck.java" "$HERE/Stills.java" "$HERE/DashHarness.java" "$HERE/ClearKeyHarness.java" "$APP/sabr/Fmp4Muxer.java" "$HERE/stub/compile/com/solarized/firedown/BuildConfig.java" "$HERE/stub/compile/com/solarized/firedown/sabr/SabrDownloader.java" \
            2>&1 | grep -v 'Picked up\|^Note:' || true
        rm -rf "$OUT/mutwork" && mkdir -p "$OUT/mutwork"
        # The single huge segment (small heap) only for the streaming mutants.
        case "$name" in *streamed*) huge=1 ;; *) huge=0 ;; esac
        case "$name" in *"4 GB"*) long=only ;; *) long=0 ;; esac
        if HLS_LONG=$long HLS_HUGE=$huge java -cp "$OUT/rt:$OUT/mut/cls:$M3CLS:$CP" HlsHarness "$OUT/mutwork" >"$OUT/mut.log" 2>&1; then
            echo "MUTANT SURVIVED: $name"
            status=1
        else
            echo "mutant killed: $name ($(grep -c '^FAIL' "$OUT/mut.log") checks fail)"
        fi
    }
    mutate "stills: field DCT taken as frame DCT" IntraMpeg2.java \
        '!field && !framePredFrameDct && b.flag()' '!field && !framePredFrameDct && b.flag() && false'
    mutate "stills: the alternate scan ignored" IntraMpeg2.java \
        'alternateScan ? IntraPicture.ALTERNATE : IntraPicture.ZIGZAG' 'IntraPicture.ZIGZAG'
    mutate "stills: MPEG-4 field DCT taken as frame DCT" IntraMpeg4.java \
        'interlaced && b.flag();' 'interlaced && b.flag() && false;'
    mutate "stills: MPEG-4 alternate scan ignored" IntraMpeg4.java \
        'alternateVertical ? IntraPicture.ALTERNATE' 'false ? IntraPicture.ALTERNATE'
    mutate "stills: MPEG-4 DC predicted from the left only" IntraMpeg4.java \
        'Math.abs(dcA - dcB) < Math.abs(dcB - dcC)' 'false'
    mutate "stills: MPEG-4 AC prediction unscaled" IntraMpeg4.java \
        'divide(kept[from + k - 1] * theirs, quant)' 'kept[from + k - 1]'
    mutate "stills: prediction across video packets" IntraMpeg4.java \
        'return packets[macroblockOf(bx, by, across)] == packets[mb];' 'return true;'
    mutate "stills: no WebP around a VP8 frame" KeyframeStill.java \
        'b.put(ascii("RIFF")).putInt(12 + padded)' 'b.put(ascii("RIFX")).putInt(12 + padded)'
    mutate "stills: Motion JPEG left without its tables" KeyframeStill.java \
        'System.arraycopy(HUFFMAN_TABLES, 0, out, pos - start, HUFFMAN_TABLES.length);' ''
    mutate "stills: the AVIF item a byte off" KeyframeStill.java \
        '.putInt(offset).putInt(item.length)' '.putInt(offset + 1).putInt(item.length)'
    mutate "stills: a broadcast TS with no IDR gives none" MediaProbe.java \
        't.earlier != null ? t.earlier : t.recovery' 't.earlier'
    mutate "stills: an I picture taken before the IDR" MediaProbe.java \
        'if (slices == INTRA) {' 'if (false) {'
    mutate "stills: a picture half refreshed taken for one" MediaProbe.java \
        'found = MIXED;' ''
    mutate "stills: a frame cut by its bytes not said" MediaProbe.java \
        'res.keyframe == null && !whole && output.wantsKeyframe()' 'false'
    mutate "yuv: PQ shown as it is" YuvFrame.java \
        'out[o++] = pq ? toned' 'out[o++] = false ? toned'
    mutate "yuv: P010 read from its low bytes" YuvFrame.java \
        '(plane.get(at + 1) & 0xFF) + (plane.get(at) & 0xFF) / 256f' 'plane.get(at) & 0xFF'
    mutate "stills: a later frame not further in" MediaProbe.java \
        'defaultUs * STEP_TIMES[keyframeStep]' 'defaultUs'
    mutate "stills: a film's later frame still in its first minute" MediaProbe.java \
        'STEP_FROM_TENTHS = {0, 1, 3}' 'STEP_FROM_TENTHS = {0, 0, 0}'
    mutate "stills: the flat keyframe read again" MediaProbe.java \
        'keyframeStep > 0 ? points.second : points.first' 'points.first'
    mutate "stills: MPEG-1 system streams not read" MediaProbe.java \
        'if (Mpeg1System.sniff(head, n)) {' 'if (false) {'
    mutate "stills: a MOV of an unknown codec not listed" MediaProbe.java \
        'told |= unknownVideo(res, reader, network);' ''
    mutate "copy: a 206 for other bytes accepted" HttpReader.java \
        'if (start != offset && (start >= 0 || offset > 0)) {' 'if (false) {'
    mutate "copy: a server that refuses every Range not asked without one" RangeRules.java \
        'return r.code() == 416 && ' 'return false && '
    mutate "copy: a 416 from a shorter file read whole for nothing" RangeRules.java \
        '!(total >= 0 && total <= offset)' 'true'
    mutate "copy: what a server needs asked anew for each segment" RangeRules.java \
        'if (rule(url) == Rule.UNKNOWN) {' 'if (false) {'
    mutate "copy: segments refused without a Range not asked with one" HlsDownloader.java \
        'rules.doubtsRange(url, code) : rules.askRanged(url, code)' 'rules.doubtsRange(url, code) : false'
    mutate "copy: a byte range refused not cut out of the whole file" HlsDownloader.java \
        ': ranged && rules.askBare(url, r, offset))) {' ': false)) {'
    mutate "copy: a few bytes an answer followed for ever" HttpReader.java \
        '++poorAnswers > MAX_POOR_ANSWERS' 'false'
    mutate "copy: a file read from its start at every drop" HttpReader.java \
        '++fullReads > MAX_FULL_READS' 'false'
    mutate "copy: 425 an error" HlsDownloader.java \
        'if (code == 429 || code == 425 || code >= 500) {' 'if (code == 429 || code >= 500) {'
    mutate "copy: a playlist refused by the rule its segments taught" RangeRules.java \
        'return code >= 400 && code < 500 && rule(url) == Rule.REQUIRED;' 'return false;'
    mutate "copy: a page's own range kept" HlsDownloader.java \
        'post.headers : SafeHeaders.ofWhole(headers)' 'post.headers : SafeHeaders.of(headers)'
    mutate "copy: a shorter file read again and again" FileCopy.java \
        'throw total < 0 ? drop : new ChangedException(total, e.length);' 'throw total < 0 ? drop : e;'
    mutate "copy: a mixed server asked twice for what it has not, each time" RangeRules.java \
        'refusedBothWays.add(url.toString());' ''
    mutate "copy: compressed bytes appended" HttpReader.java \
        'if (offset > 0 && isCompressed(r.header("Content-Encoding"))) {' 'if (false) {'
    mutate "copy: a resume that does not say which bytes" FileCopy.java \
        'return start != offset;' 'return start >= 0 && start != offset;'
    mutate "copy: pieces waited between as if they were drops" HttpReader.java \
        'if (position > openedAt && !endOnDrop) {' 'if (false) {'
    mutate "copy: an outage not waited out" FileCopy.java \
        'rest.waitOutages();' ''
    mutate "copy: another file spliced on" FileCopy.java \
        'if (rest.length() != C.LENGTH_UNSET && total >= 0 && rest.length() != total) {
                throw new ChangedException(total, rest.length());
            }
            if (total < 0) {' 'if (total < 0) {' \
        '// The read may have opened the file again: its length is checked before its bytes count.
            if (rest.length() != C.LENGTH_UNSET && total >= 0 && rest.length() != total) {' 'if (false) {'
    mutate "copy: a dropped stream of no stated length read anew" FileCopy.java \
        'rest.setMaxSkip(0);' ''
    mutate "copy: a short file reported whole" FileCopy.java \
        'if (drop == null && total < 0 || total >= 0 && done >= total) {' 'if (drop == null || total >= 0 && done >= total) {'
    mutate "FLAC: sample size fixed at 16 bits" ExtraSampleEntries.java \
        'return audioEntry("fLaC", format, flacBitsPerSample(format), dfLa(format));' 'return audioEntry("fLaC", format, 16, dfLa(format));'
    mutate "single-use key: the probe's copy never tried" HlsDownloader.java \
        'data = decrypt(job, raw, seg.key, seg.mediaSequence);
                } catch (DecryptException e) {
                    if (useRecordedKey(job, seg.key)) {' 'data = decrypt(job, raw, seg.key, seg.mediaSequence);
                } catch (DecryptException e) {
                    if (false) {'
    mutate "DRM key system refused as an unknown format" HlsDownloader.java \
        'throw HlsUnsupportedException.drm(' 'throw new HlsUnsupportedException('
    mutate "a download failing before its first sample leaves its file" HlsDownloader.java \
        'if (remuxer.samplesWritten() == 0 && !stopped) {
                // Failed before a sample' 'if (false) {
                // Failed before a sample'
    mutate "streamed: AES-128 left encrypted" HlsDownloader.java \
        'byte[] out = cipher.update(raw64, 0, n);
                plain = out != null ? out : new byte[0];' 'plain = Arrays.copyOf(raw64, n);'
    mutate "streamed: samples held to the end of a huge segment" HlsRemuxer.java \
        'if (lane.streaming && lane.heldBytes >= streamFlushBytes' 'if (false && lane.heldBytes >= streamFlushBytes'
    mutate "streamed: a segment over the cap refused" HlsDownloader.java \
        'if (source.wholeFile || segment.byteLength > maxSegmentBytes) {
                streamed = true;
                return;
            }' 'if (source.wholeFile || segment.byteLength > maxSegmentBytes) {
                throw new TooLargeException(segment.byteLength, HttpUrl.parse(segment.uri));
            }' \
        '} catch (TooLargeException e) {
                streamed = true;
                return;
            }' '} catch (TooLargeException e) {
                throw e;
            }'
    mutate "single file: a non-playlist read whole by load" HlsDownloader.java \
        'if (sniffPlaylist) {
                        // A radio stream' 'if (false) {
                        // A radio stream'
    mutate "single file: fragmented MP4 by its moov alone" MediaFileKind.java \
        'if (fourcc(b, (int) c + 4).equals("mvex")) {' 'if (true) {'
    mutate "single file: no unwrap before the TS test" MediaFileKind.java \
        'byte[] b = SegmentBytes.unwrap(head);' 'byte[] b = head;'
    mutate "single file: held whole like a segment" HlsDownloader.java \
        'if (source.wholeFile || segment.byteLength > maxSegmentBytes) {' 'if (segment.byteLength > maxSegmentBytes) {'
    mutate "single file: progress only with a duration" HlsDownloader.java \
        'if (listener != null && raw - lastProgressAt >= 1 << 20) {' 'if (listener != null && totalUs > 0 && raw - lastProgressAt >= 1 << 20) {'
    mutate "single file: an ID3 tag past the head not taken for MP3" MediaFileKind.java \
        'if (b.length >= 3 && b[0] == '"'"'I'"'"' && b[1] == '"'"'D'"'"' && b[2] == '"'"'3'"'"') {' 'if (false) {'
    mutate "single file: a playlist Content-Type used as a file mime" MediaFileKind.java \
        'return !m.contains("mpegurl") && !m.contains("dash")' 'return !m.contains("dash")'
    mutate "merge: TS and raw audio track files not read" TrackFileSource.java \
        'sniffed.add(new TsExtractor());' 'if (local) sniffed.add(new TsExtractor());' \
        'sniffed.add(new Mp3Extractor());' 'if (local) sniffed.add(new Mp3Extractor());'
    mutate "single file: an ICY stream waits for the whole head" HlsDownloader.java \
        'isIcy(r) ? 1024 : FILE_HEAD_BYTES' 'FILE_HEAD_BYTES'
    mutate "single file: DASH root looked for in the first 512 bytes only" MediaFileKind.java \
        'if (t.startsWith("<") && new String(head, StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT)
                    .contains("<mpd")) {' 'if (t.startsWith("<") && t.contains("<mpd")) {'
    mutate "single file: box positions in an int" MediaFileKind.java \
        'long p = 0;
        while (p + 8 <= b.length) {' 'int p = 0;
        while (p + 8 <= b.length) {'
    mutate "single file: an audio MP4 saved as video" MediaFileKind.java \
        'if ("video/mp4".equals(mime) && usableFileMime(captured)' 'if (false && usableFileMime(captured)'
    mutate "single file: ADTS behind a long ID3 saved as MP3" MediaFileKind.java \
        'if (weakMime) {' 'if (false) {'
    mutate "streamed TS: a cut mid-packet not noticed" HlsRemuxer.java \
        'endedInsidePacket = ts && position % TS_PACKET != 0;' 'endedInsidePacket = false;'
    mutate "streamed TS: the end-of-stream flush run after a cut" HlsRemuxer.java \
        '!l.tsVideoPids.isEmpty() && !l.cutShort) {' '!l.tsVideoPids.isEmpty()) {'
    mutate "streamed TS: a cut kept past the next feed" HlsRemuxer.java \
        '        // What a cut stream left (cutShort) is decided by the segment fed last.
        l.cutShort = false;' ''
    mutate "SAMPLE-AES: emulation prevention removed twice" SampleAes.java \
        'decryptNal(nal);
                    out.write(nal, 0, nal.length);' 'decryptNal(nal);
                    nal = unescape(nal, 0, nal.length);
                    out.write(nal, 0, nal.length);'
    mutate "SAMPLE-AES: escape bytes kept before decryption" SampleAes.java \
        'byte[] nal = unescape(data, nalStart, trimmed);' 'byte[] nal = Arrays.copyOfRange(data, nalStart, trimmed);'
    mutate "SAMPLE-AES: chain not reset per NAL" SampleAes.java \
        'void decryptNal(byte[] nal) {
        chainIv = iv.clone();' 'void decryptNal(byte[] nal) {'
    mutate "SAMPLE-AES: one block clear after the NAL header, not 32 bytes" SampleAes.java \
        'int p = 32;
        int rem = nal.length - 32;' 'int p = 16;
        int rem = nal.length - 16;'
    mutate "SAMPLE-AES: audio decrypted from its first byte" SampleAes.java \
        'decryptBlocks(data, offset + 16, (length - 16) / 16);
    }' 'decryptBlocks(data, offset, length / 16);
    }'
    mutate "SAMPLE-AES: E-AC-3 chain reset at every sync frame" SampleAes.java \
        'if (!dependent && eac3Blocks == 0) {' 'if (true) {'
    mutate "SAMPLE-AES: a segment's last frame decrypted with the next key" HlsRemuxer.java \
        '? lane.previousSampleAes : lane.sampleAes;' '? lane.sampleAes : lane.sampleAes;'
    mutate "a stopped pair's tracks not cut to a common end" Mp4FileWriter.java \
        'if (endTogether) {
                trimToCommonEnd();' 'if (false) {
                trimToCommonEnd();'
    mutate "packed audio: ID3 timestamp ignored" HlsRemuxer.java \
        'if (packedTimestamp != PackedAudio.NO_TIMESTAMP && l.adjuster != null) {' 'if (false) {'
    mutate "packed audio: ID3 timestamp read without the wrap" HlsRemuxer.java \
        'l.packedOffsetUs = l.adjuster.adjustTsTimestamp(packedTimestamp);' 'l.packedOffsetUs = packedTimestamp * 100 / 9 - l.adjuster.getTimestampOffsetUs();'
    mutate "packed audio: SAMPLE-AES left encrypted" HlsRemuxer.java \
        'l.encryptedAudio = sampleAes != null;' 'l.encryptedAudio = false;'
    mutate "master: an unlisted size rounds up, not down" HlsMasterResolver.java \
        'return below != null ? below : above;' 'return above != null ? above : below;'
    mutate "start: no wait for a keyframe past the first segment" HlsRemuxer.java \
        '++l.startSegmentsWaited <= MAX_START_WAIT_SEGMENTS' '++l.startSegmentsWaited <= 0'
    mutate "start: sound from before the first keyframe kept" HlsRemuxer.java \
        'l.held.removeIf(h -> h.track == audio && h.timeUs < key);' ''
    mutate "pair by time: a jump not placed by the playlist" HlsRemuxer.java \
        'if (pairByTime) {
                placeByTime(l);' 'if (false) {
                placeByTime(l);'
    mutate "pair by time: a new sequence right after the lane, playlist ignored" HlsRemuxer.java \
        'long target = want != C.TIME_UNSET ? Math.max(end, want) : end;' 'long target = end;'
    mutate "CENC: CTR keystream restarted per subsample" SampleAes.java \
        'if (!ctr && (restartPerSubsample || i == 0)) {' 'if (ctr) {
                    c.init(Cipher.DECRYPT_MODE, key, new IvParameterSpec(sampleIv));
                } else if (restartPerSubsample || i == 0) {'
    mutate "CENC: cbcs chain carried across subsamples" HlsRemuxer.java \
        'cryptoData.cryptoMode == C.CRYPTO_MODE_AES_CBC);' 'false);'
    mutate "CENC: pattern ignored" HlsRemuxer.java \
        'cryptoData.encryptedBlocks, cryptoData.clearBlocks,' '0, 0,'
    mutate "pair by time: a sound part's overhang pushes the next" HlsRemuxer.java \
        'if (want != C.TIME_UNSET && end - want <= MAX_OVERHANG_US' 'if (false && end > want'
    mutate "pair by time: a sound part placed off the whole-frame grid" HlsRemuxer.java \
        'l.sequenceOffsetUs = end + steps * frame - first;' 'l.sequenceOffsetUs = ideal;'
    mutate "no closing packet (last frame lost)" HlsRemuxer.java \
        'if (l.extractorContainer == CONTAINER_TS && !l.tsVideoPids.isEmpty()) {' 'if (false) {'
    mutate "a segment's last frame put on the next segment's clock" HlsRemuxer.java \
        'video.carryOver = l.has(video) && !newExtractor' 'video.carryOver = false && !newExtractor'
    mutate "fMP4 edit lists ignored" HlsRemuxer.java \
        'audio.editOffsetUs = edits != null ? edits.audioOffsetUs : 0;' 'audio.editOffsetUs = 0;'
    mutate "sequence not anchored (playlist time only)" HlsRemuxer.java \
        'long target = anySequenceAnchored ? writtenEndUs() : 0;' 'long target = 0;'
    mutate "AAC Main not relabelled" HlsRemuxer.java \
        'Format chosen = type == C.TRACK_TYPE_AUDIO ? fixAacMain(f) : f;' 'Format chosen = f;'
    mutate "sequence IV little-endian" HlsDownloader.java \
        'return ByteBuffer.allocate(16).putLong(0).putLong(sequence).array();' 'return ByteBuffer.allocate(16).putLong(Long.reverseBytes(sequence)).putLong(0).array();'
    mutate "a whole PNG prefix not skipped" SegmentBytes.java \
        'int afterPng = afterPng(data);' 'int afterPng = -1;'
    mutate "no TS resync after a prefix" SegmentBytes.java \
        'int ts = findTs(data, start);' 'int ts = -1;'
    mutate "implicit byte-range offset from 0" HlsMediaPlaylist.java \
        'offset = uri.equals(lastRangeUri) ? nextImplicitOffset : 0;' 'offset = 0;'
    mutate "Range ignored by server not sliced" HlsDownloader.java \
        'bytes = slice(bytes, offset, length);' 'bytes = bytes;'
    mutate "an ad in another audio format written into the track" HlsRemuxer.java \
        'return first.sampleRate == next.sampleRate' 'return true || first.sampleRate == next.sampleRate'
    mutate "no in-band parameter sets after an init change" HlsRemuxer.java \
        'if (sets != null && (target.parameterSetsChanged || !sameInitData(before, format))) {' 'if (false) {'
    mutate "in-band sets only when they differ from the first" HlsRemuxer.java \
        'if (sets != null && (target.parameterSetsChanged || !sameInitData(before, format))) {' 'if (sets != null && !sameInitData(before, format)) {'
    mutate "EXT-X-GAP segments fetched" HlsDownloader.java \
        'while (next < segments.size() && segments.get(next).gap) {' 'if (false) {'
    mutate "a segment cut mid-packet accepted" SegmentBytes.java \
        'return media.length % TS_PACKET != 0;' 'return false;'
    mutate "an fMP4 segment cut mid-box accepted" SegmentBytes.java \
        'return boxesCut(media);' 'return false;'
    mutate "a stable odd-length segment refetched every time" HlsDownloader.java \
        'if (attempt > 1 && raw.length == lastLength) {' 'if (false) {'
    mutate "Finish: interruptible output, interrupt kept" HlsDownloader.java \
        'Thread.interrupted();' 'Thread.currentThread();' \
        @Mp4FileWriter.java \
        'file.write(out, 0, outLength);' 'file.getChannel().write(ByteBuffer.wrap(out, 0, outLength));'
    mutate "frames before a sequence's keyframe written" HlsRemuxer.java \
        'if ((flags & C.BUFFER_FLAG_KEY_FRAME) == 0) {' 'if (false) {'
    mutate "no fallback for a first segment with no keyframe" HlsRemuxer.java \
        'if (!anySequenceAnchored && l.has(video) && video.muxerId >= 0 && !video.keyframeInSequence) {' 'if (false) {'
    mutate "video with no parameter sets dropped silently" HlsRemuxer.java \
        'if (!anySequenceAnchored && l.has(video) && video.muxerId < 0 && !l.tsVideoPids.isEmpty()) {' 'if (false) {'
    mutate "undeclared timestamp jumps written as they are" HlsRemuxer.java \
        '} else if (!isPair() && !l.held.isEmpty() && segmentJumped(l)) {' '} else if (false) {'
    mutate "init decrypted with the segment's key" HlsDownloader.java \
        'HlsMediaPlaylist.Key key = init.isEncrypted() ? init.key : null;' 'HlsMediaPlaylist.Key key = null;'
    mutate "a segment over the cap fails instead of falling back" HlsDownloader.java \
        'throw new HlsUnsupportedException(e.getMessage());' 'throw e;'
    mutate "merge: no common time origin" TrackMerger.java \
        'long origin = Math.min(v.peek().timeUs, a.peek().timeUs);' 'long origin = 0;'
    mutate "merge: a dropped connection not reopened" HttpReader.java \
        'if (wasOpen) {
                    countEnd();
                }
                patience.failed(e);' 'throw e;'
    mutate "merge: an extractor seek ignored" TrackFileSource.java \
        'seekTo(seek.position);' 'ended = true;'
    mutate "Media3's little-endian dOps" FiredownBoxes.java \
        'if (MimeTypes.AUDIO_OPUS.equals(format.sampleMimeType)) {' 'if (false) {'
    mutate "WebM supplemental data written into the frame" TrackFileSource.java \
        'if ((flags & C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA) != 0 && size >= 4) {' 'if (false) {'
    mutate "merge: Opus from MP4 swapped" FiredownBoxes.java \
        'if (head[8] == 0) {' 'if (false) {'
    mutate "merge: no Range retry for a range-only server" RangeRules.java \
        'return (code == 403 || code == 404 || code == 416) && (r' 'return false && (r'
    mutate "merge: a file cut mid-box taken as its end" TrackFileSource.java \
        'throw new IOException("track file cut short at " + reader.position(), eof);' 'ended = true; break;'
    mutate "first segment written before codecs are checked" HlsRemuxer.java \
        '            lane.held.add(sample);' '            writeNow(sample.data, 0, sample.data.length, timeUs + lane.sequenceOffsetUs, flags);'
    mutate "pair: the first lane anchors alone" HlsRemuxer.java \
        'if (other.readyDiscontinuity != l.extractorDiscontinuity) {' 'if (false) {'
    mutate "pair: each lane on its own clock" HlsRemuxer.java \
        'if (pairAdjuster == null || discontinuitySequence != pairDiscontinuity) {' 'if (true) {'
    mutate "pair: a missing sequence waited for" HlsDownloader.java \
        'remuxer.absent(1 - item.lane, item.order);' ''
    mutate "pair: discontinuity counts not compared" HlsDownloader.java \
        'if (v.sequences != a.sequences) {' 'if (false) {'
    mutate "an outage given up on after four attempts" Patience.java \
        'boolean over = waitOutages' 'boolean over = false'
    mutate "a dead first segment waited for" HlsDownloader.java \
        'committed = remuxer.samplesWritten() > 0;' 'committed = true;'
    mutate "a spent key fails instead of falling back" HlsDownloader.java \
        'if (!stopped && remuxer.samplesWritten() == 0) {' 'if (false) {'
    mutate "a failed index passes for a written one" Mp4FileWriter.java \
        'file.write(name);
            indexWritten = true;' 'file.write(name);
        } finally {
            indexWritten = true;
        }
        try {'
    mutate "read-ahead before the first sample" HlsDownloader.java \
        'while (committed && !stopped && !crowded' 'while (!stopped && !crowded'
    mutate "a busy server still asked for more at once" HlsDownloader.java \
        'if (code == 429 || code == 503) {' 'if (false) {'
    mutate "a fetched segment stays counted" HlsDownloader.java \
        '                        cancel(item);' ''
    mutate "live: the first reload at the default interval" HlsDownloader.java \
        'finish(playlist, appendFrom(playlist, edge(playlist), false));' 'appendFrom(playlist, edge(playlist), false);'
    mutate "live: missed segments not a new sequence" HlsDownloader.java \
        'return finish(p, appendFrom(p, start, lastKey != null));' 'return finish(p, appendFrom(p, start, false));'
    mutate "live: a skipped segment not a new sequence" HlsDownloader.java \
        '                        liveBump++;' ''
    mutate "live: a gone segment fails the recording" HlsDownloader.java \
        'if (live && skippable(e)) {' 'if (false) {'
    mutate "live: an error after media fails the recording" HlsDownloader.java \
        'if (remuxer.samplesWritten() == 0) {
            return false;
        }
        for (Throwable t = e;' 'if (true) {
            return false;
        }
        for (Throwable t = e;'
    mutate "live: segments found by media sequence only" HlsDownloader.java \
        'if (lastKey.equals(key(list.get(i)))) {' 'if (lastMediaSequence == list.get(i).mediaSequence) {'
    mutate "live: a restart not followed" HlsDownloader.java \
        'if (behind > MAX_BEHIND) {' 'if (false) {'
    mutate "live: playlist 404s waited out" HlsDownloader.java \
        'if (++goneReloads >= 2) {' 'if (++goneReloads >= 2000) {'
    mutate "live: a dripping body waited for" HlsDownloader.java \
        'recordLive ? liveStallMs : stallMs' 'stallMs'
    mutate "live: a timeout taken for a stop" Patience.java \
        'throw error instanceof InterruptedIOException' 'throw false'
    mutate "live: a segment never answered tried four times" Patience.java \
        'p.attempts = 2;' ''
    mutate "live: the disk filled to the end" HlsDownloader.java \
        'if (live && committed && space.low(remuxer)) {' 'if (false) {'
    mutate "live: failures in a row not counted" HlsDownloader.java \
        'failedInARow++;' ''
    mutate "live file: told by its missing length alone" HlsDownloader.java \
        'if (mediaUs >= tookUs * 0.8 && mediaUs <= tookUs * 1.25) {' 'if (true) {'
    mutate "past 4 GB with 32-bit offsets" Mp4FileWriter.java \
        'boolean co64 = mdatEnd > 0xFFFFFFFFL;
            long moovSize' 'boolean co64 = false;
            long moovSize'
    mutate "joined file: placed as one piece" HlsRemuxer.java \
        'if (rest != null && !isPair()) {' 'if (false) {' \
        'if (isPair()) {
                        anchor(lane);' 'if (true) {
                        anchor(lane);'
    mutate "joined file: the other track not waited for" HlsRemuxer.java \
        'MAX_JUMP_WAITS = 2;' 'MAX_JUMP_WAITS = 0;'
    mutate "joined file: an ASF size that wraps round" OldContainers.java \
        'if (size > n - p) {' 'if (false) {'
    mutate "live file: its restarted clock not counted" HlsRemuxer.java \
        'if (streamLatestUs == C.TIME_UNSET || Math.abs(step) > STREAM_JUMP_US) {' 'if (streamLatestUs == C.TIME_UNSET) {'
    mutate "live file: both tracks' media added up" HlsRemuxer.java \
        'lane.streamedUs = Math.max(lane.streamedUs, streamedUs);' 'lane.streamedUs += step;'
    mutate "paused track: taken for a splice" HlsRemuxer.java \
        'if (!l.anchored || back || !goesOn) {' 'if (true) {'
    mutate "paused track: judged again on its own" HlsRemuxer.java \
        'if (placed) {
                    writeHeld(l);' 'if (false) {
                    writeHeld(l);'
    mutate "joined file: a track that is over holds the clock" HlsRemuxer.java \
        'boolean goesOn = placed || lastSteady > firstJump;' 'boolean goesOn = placed || mayGoOn;'
    mutate "merge: a dripping track file waited for" TrackMerger.java \
        '() -> HlsDownloader.stallMs' '() -> 600_000'
    mutate "live file: never told" HlsDownloader.java \
        'if (mediaUs >= tookUs * 0.8 && mediaUs <= tookUs * 1.25) {' 'if (false) {'
    mutate "live file: a drop opened again" HlsDownloader.java \
        'reader.endOnDrop();' ''
    mutate "live file: no checkpoint" HlsDownloader.java \
        'if (live || sources[0].openEnded) {' 'if (live) {'
    mutate "live file: held until 4 MB" HlsRemuxer.java \
        'longEnough = openEnded &&' 'longEnough = false &&'
    mutate "live: an init section failing once ends it" HlsDownloader.java \
        'init = segment.init != null ? initSection(this, segment.init) : null;' 'try {
                init = segment.init != null ? initSection(this, segment.init) : null;
            } catch (IOException e) {
                throw new LiveReloadException("init", e);
            }'
    mutate "live pair: no watermark" HlsDownloader.java \
        'if (start > frontier + slack) {' 'if (false) {'
    mutate "live pair: lane clocks not aligned" HlsDownloader.java \
        'new Source(audio, au, (int) edges[1], true, edges[2])' 'new Source(audio, au, (int) edges[1], true, 0)'
    mutate "live pair: started by media sequence" HlsDownloader.java \
        'return new long[] {vs, as, fromEnd - sum};' 'return new long[] {vs, vs, 0};'
    mutate "live: a discontinuity at a reload boundary missed" HlsDownloader.java \
        'return finish(p, appendFrom(p, at + 1, false, list.get(at).discontinuitySequence));' 'return finish(p, appendFrom(p, at + 1, false, NO_DSN));'
    mutate "EXT-X-DEFINE ignored" HlsMediaPlaylist.java \
        'line = substitute(line, vars);' ''
    mutate "codecs: AC-3 LFE not read from the frame" ExtraSampleEntries.java \
        '            lfeon = b.read(1);
            bitRateCode = frmsizecod >> 1;' '            lfeon = 0;
            bitRateCode = frmsizecod >> 1;'
    mutate "codecs: E-AC-3 data rate truncated" ExtraSampleEntries.java \
        'Math.round(bytes * 8.0 * rate / (256.0 * blocks) / 1000.0)' 'Math.floor(bytes * 8.0 * rate / (256.0 * blocks) / 1000.0)'
    mutate "codecs: MPEG-2 last frame not closed" TsTail.java \
        '|| type == STREAM_TYPE_MPEG1_VIDEO || type == STREAM_TYPE_MPEG2_VIDEO) {' ') {'
    mutate "master: H.264 not preferred among equals" HlsMasterResolver.java \
        'if (a.avc() != b.avc()) {' 'if (false) {'
    mutate "master: an audio description picked" HlsMasterResolver.java \
        'if (r.group.equals(v.audioGroup) && !r.describesVideo) {' 'if (r.group.equals(v.audioGroup)) {'
    mutate "a NAL unit's trailing start code missed" NalUnits.java \
        '} else if (d[i] == 0 && d[i + 1] == 0) {' '} else if (d[i] == 0 && d[i + 1] == 0 && c == 1) {'
    mutate "exotic: AC-4 sync header kept" Ac4Dsi.java \
        'return new int[]{offset + header, size};' 'return new int[]{offset, length};'
    mutate "exotic: AC-4 upmix count written for the upmix field" Ac4Dsi.java \
        's.nUmxMinus1 = umxField;' 's.nUmxMinus1 = umx - 1;'
    mutate "exotic: AC-4 presentation id not written" Ac4Dsi.java \
        'w.write(extended ? 0 : p.id, 5);' 'w.write(0, 4);'
    mutate "fetch: a 429 pauses nothing" HostGate.java \
        'opensNs = opens;' ''
    mutate "fetch: a playlist ignores the pause" HostGate.java \
        'if (now - opensNs >= 0 && (!segment || inside < most)) {' 'if (!segment || now - opensNs >= 0 && inside < most) {'
    mutate "fetch: a playlist waits behind segments" HostGate.java \
        '(!segment || inside < most)' 'inside < most'
    mutate "fetch: no cap per host" HostGate.java \
        'inside < most' 'true'
    mutate "fetch: a slot never let go" HostGate.java \
        'inside--;' ''
    mutate "fetch: a 429 does not halve" HostGate.java \
        'most = Math.max(1, most / 2);' ''
    mutate "fetch: every refusal of a burst halves" HostGate.java \
        'if (now - opensNs >= 0) {
            // Answers' 'if (true) {
            // Answers'
    mutate "fetch: never back to six" HostGate.java \
        'most++;' ''
    mutate "fetch: three at once" HlsDownloader.java \
        'static int fetches = HostGate.MOST;' 'static int fetches = 3;'
    mutate "fetch: read ahead without an end" HlsDownloader.java \
        'static final int AHEAD = 8;' 'static final int AHEAD = 100;'
    mutate "fetch: a Retry-After date not read" HlsDownloader.java \
        'ms = ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - nowMs;' 'return 0;'
    mutate "fetch: a Retry-After not passed on" HlsDownloader.java \
        'gate.slowDown(retryAfterMs);' 'gate.slowDown(0);'
    mutate "exotic: Dolby Vision written by Media3's own box" SourceSampleEntry.java \
        'MimeTypes.VIDEO_DOLBY_VISION, MimeTypes.AUDIO_ALAW,' 'MimeTypes.AUDIO_ALAW,'
    mutate "exotic: PCM not passed through (24-bit and float refused)" SourceSampleEntry.java \
        'MimeTypes.AUDIO_MLAW, MimeTypes.AUDIO_RAW);' 'MimeTypes.AUDIO_MLAW);'
    mutate "exotic: decodable leading frames (RADL) dropped" HlsRemuxer.java \
        'boolean vvc = MimeTypes.VIDEO_H266.equals(f.sampleMimeType);' 'boolean vvc = false;'
    mutate "exotic: the source's sample entry never copied" HlsRemuxer.java \
        'byte[] copied = SourceSampleEntry.handles(mime) ? sourceEntry : null;' 'byte[] copied = null;'
    mutate "exotic: a byte-range segment's position ignored" HlsRemuxer.java \
        'long base = container == CONTAINER_FMP4 ? segmentPosition : 0;' 'long base = 0;'
    mutate "exotic: no end of stream for DTS and MPEG-4 part 2" HlsRemuxer.java \
        '            endOfStream(l);' '            l.endOfStreamReaders.clear();'
    mutate "exotic: Opus start trim not skipped" OpusTsReader.java \
        '                trim = ((p[at] & 0x1F) << 8) | (p[at + 1] & 0xFF);
                at += 2;' '                trim = ((p[at] & 0x1F) << 8) | (p[at + 1] & 0xFF);'
    mutate "exotic: Opus private PES not recognised" HlsRemuxer.java \
        'if (streamType == STREAM_TYPE_PRIVATE_PES || streamType == -1) {' 'if (streamType == STREAM_TYPE_PRIVATE_PES) {'
    mutate "exotic: a 0x82 track asked for before DTS is found" HlsRemuxer.java \
        'reader = new PesReader(new LazyTracks(new DtsReader(' 'reader = new PesReader((new DtsReader('
    mutate "exotic: mhaC reference channel layout left 0" ExtraSampleEntries.java \
        'body.write(referenceChannelLayout(config));' 'body.write(0);'
    mutate "ps: MPEG-2 guessed B-frame times left as guessed" Mpeg2Times.java \
        'if (guessed && steps != 1) {' 'if (false) {'
    mutate "ps: a PES with no PTS left at time 0" ProgramStreams.java \
        'if (!hasPts && previous != null' 'if (false && previous != null'
    mutate "ps: the DVD substream header left in the AC-3 data" ProgramStreams.java \
        'payloadStart = headerEnd + AC3_SUBSTREAM_HEADER;' 'payloadStart = headerEnd;'
    mutate "ps: a second AC-3 language mixed in" ProgramStreams.java \
        'if (!ac3 || id != substream[0] ||' 'if (!ac3 ||'
    mutate "ps: one extractor fed across segments" HlsRemuxer.java \
        '} else if (packed || container == CONTAINER_PS) {' '} else if (packed) {'
    mutate "merge: a video file's own entry never used" TrackMerger.java \
        'byte[] vEntry = SourceSampleEntry.handles(vf.sampleMimeType) ? v.sourceEntryReadingEnd() : null;' 'byte[] vEntry = null;'
    mutate "merge: an audio file's own entry never used" TrackMerger.java \
        'byte[] aEntry = SourceSampleEntry.handles(af.sampleMimeType) ? a.sourceEntryReadingEnd() : null;' 'byte[] aEntry = null;'
    mutate "merge: a moov at the end never read" TrackFileSource.java \
        'moovAtEndPending = true;' 'moovAtEndPending = false;'
    mutate "merge: HDR boxes of the MP4 entry dropped" TrackMerger.java \
        'hdr = built != null ? SourceSampleEntry.hdrBoxes(built)' 'hdr = built != null ? new byte[0]'
    mutate "merge: Matroska mastering metadata dropped" TrackMerger.java \
        ': SourceSampleEntry.hdrBoxes(vf.colorInfo);' ': null;'
    mutate "merge: mdcv primaries left in R, G, B order" SourceSampleEntry.java \
        'int[] order = {2, 3, 4, 5, 0, 1, 6, 7};' 'int[] order = {0, 1, 2, 3, 4, 5, 6, 7};'
    mutate "subtitles: the PTS wrap not unfolded" HlsRemuxer.java \
        'long k = Math.round((double) (a.firstRawUs - raw) / PTS_PERIOD_US);' 'long k = 0;'
    mutate "subtitles: cues not placed by their sequence" HlsDownloader.java \
        'long a = remuxer.fileTimeUs(ordinal, piece.pts90k(c.startUs));' 'long a = remuxer.fileTimeUs(0, piece.pts90k(c.startUs));' \
        'long b = remuxer.fileTimeUs(ordinal, piece.pts90k(c.endUs));' 'long b = remuxer.fileTimeUs(0, piece.pts90k(c.endUs));'
    mutate "subtitles: a cue in two pieces written twice" HlsDownloader.java \
        '|| !seen.add(a / 1000 + "|" + b / 1000 + "|" + c.text)' '|| false'
    mutate "subtitles: the map's LOCAL time ignored" WebVttCues.java \
        'Math.round((cueUs - localUs) * 0.09)' 'Math.round(cueUs * 0.09)'
    mutate "subtitles: the language left und" Mp4FileWriter.java \
        'b.u16(packedLanguage(tt.t.format.language));' 'b.u16(0x55C4);'
    mutate "subtitles: a subtitle failure fails the download" HlsDownloader.java \
        'subtitleCues = -1;' 'if (true) throw new IOException(e);'
    mutate "checkpoint: a live recording never checkpoints" Mp4FileWriter.java \
        'if (!checkpoints || closed || mdatStart < 0 || samples == 0' 'if (true || !checkpoints || closed || mdatStart < 0 || samples == 0'
    mutate "checkpoint: the previous checkpoint left a moov (two indexes)" Mp4FileWriter.java \
        'if (checkpointAt >= 0) {
            rename(checkpointAt, "free");
            sync();
        }
        rename(moovAt, "moov");' 'rename(moovAt, "moov");'
    mutate "checkpoint: no marker for Mp4Recovery" Mp4FileWriter.java \
        '        writeMarker(moovAt);
        sync();' '        sync();'
    mutate "checkpoint: the mdat before a checkpoint not closed" Mp4FileWriter.java \
        '        file.seek(mdatStart + 8);
        file.writeLong(mdatEnd - mdatStart);
        boolean co64 = mdatEnd > 0xFFFFFFFFL;
        long moovSize = moovSize(tables, co64);
        long moovAt = mdatEnd;' '        boolean co64 = mdatEnd > 0xFFFFFFFFL;
        long moovSize = moovSize(tables, co64);
        long moovAt = mdatEnd;'
    mutate "exotic: HDR SEI search stops at the first SEI unit" Mp4FileWriter.java \
        'for (int i = 0; i < nals.count(); i++) {
            HdrSei.scan(' 'for (int i = 0; i < nals.count() && t.hdrFound[0] == null && t.hdrFound[1] == null; i++) {
            HdrSei.scan('
    mutate "exotic: HDR static metadata never added" SourceSampleEntry.java \
        'if (boxes == null || boxes.length == 0 || entry.length < VIDEO_ENTRY_HEADER' 'if (boxes != null || entry.length < VIDEO_ENTRY_HEADER'
    mutate "exotic: SEI emulation prevention kept" HdrSei.java \
        'if (zeros >= 2 && b == 3) {' 'if (false) {'
    # The SABR repair (HLS_ONLY=sabr MUTANT_ONLY=^sabr runs only these, quickly).
    mutate "sabr: the priming edit dropped in a merge" TrackMerger.java \
        'if (hasAudio && (af.encoderDelay > 0 || af.encoderPadding > 0)) {' 'if (false) {'
    mutate "sabr: the finish work run on the interrupted thread" Uninterruptible.java \
        'Thread t = new Thread(task, name);
        t.start();' 'task.run();'
    mutate "sabr: a file with one track refused" TrackMerger.java \
        'output, listener, true);' 'output, listener, false);'
    mutate "sabr: the tracks of a cut file not ended together" TrackMerger.java \
        '                    writer.endedEarly();
                    writer.endTracksTogether();
                    writer.close();
                } catch (IOException | RuntimeException ignored) {' '                    writer.close();
                } catch (IOException | RuntimeException ignored) {'
    mutate "sabr: a file cut in a fragment written with no index" TrackMerger.java \
        '                    writer.endedEarly();
                    writer.endTracksTogether();
                    writer.close();
                } catch (IOException | RuntimeException ignored) {' '                    writer.abandon();
                } catch (RuntimeException ignored) {'
    # The DASH reader (HLS_ONLY=dash MUTANT_ONLY=^dash runs only these).
    mutate "dash: xlink resolve-to-zero fetched" DashManifest.java \
        'if (!RESOLVE_TO_ZERO.equals(href)) {' 'if (true) {'
    mutate "dash: xlink BaseURLs against the remote body" DashManifest.java \
        'return expandRemote(fetched, doc.url, loader, dynamic, depth + 1, chain, fetches);' 'List<Node> x = expandRemote(fetched, doc.url, loader, dynamic, depth + 1, chain, fetches); for (Node n : x) { Node b = new Node("BaseURL"); b.text.append(doc.url.resolve(".")); n.children.add(0, b); } return x;'
    mutate "dash: xlink nested links against another base" DashManifest.java \
        'return expandRemote(fetched, doc.url, loader,' 'return expandRemote(fetched, doc.url.resolve(".."), loader,'
    mutate "dash: xlink default content dropped" DashManifest.java \
        'if (!p.children("AdaptationSet").isEmpty()) {
                        out.add(p);' 'if (false) {
                        out.add(p);'
    mutate "dash: xlink slot named by its link alone" DashManifest.java \
        'String slot = p.attr("id") != null ? "x" + p.attr("id")' 'String slot = false ? "x" + p.attr("id")' \
        ': pStart >= 0 ? "s" + pStart : "h" + href + "#" + i;' ': false ? "s" + pStart : "h" + href;'
    mutate "dash: xlink refusal not remembered" HlsDownloader.java \
        '                    remember(key, e);
                    throw e;' '                    throw e;'
    mutate "dash: xlink cookie to any origin" HlsDownloader.java \
        'new LicensePost(originHeaders(url, manifest), null, remoteClient(manifest))' 'new LicensePost(SafeHeaders.ofWhole(headers), null, client)'
    mutate "dash: xlink body start kept" DashManifest.java \
        'f.attrs.put("start", durationText(slotStart));' 'f.attrs.putIfAbsent("start", durationText(slotStart));'
    mutate "dash: xlink a removed slot shifts the timeline" DashManifest.java \
        'periods.get(i + 1).attrs.put("start", durationText(runStart));' 'runStart = -1;'
    mutate "dash: xlink cached bodies counted as fetches" DashManifest.java \
        'doc = loader.cached(url, slot);' 'doc = null;'
    mutate "dash: xlink past the cap content dropped" DashManifest.java \
        'throw new IOException("more than " + MAX_REMOTE_FETCHES + " xlink Periods");' 'return null;'
    mutate "dash: xlink a live Period not yet placed fetched" DashManifest.java \
        'if (depth == 0 && dynamic && p.attr("start") == null' 'if (false && p.attr("start") == null'
    mutate "dash: live segments named by their URL" HlsDownloader.java \
        'return seg.id != null ? seg.id : seg.uri + "@" + seg.byteOffset;' 'return seg.uri + "@" + seg.byteOffset;'
    mutate "dash: a live segment not there yet skipped at once" HlsDownloader.java \
        'if (seg.id == null || !item.source.live()) {
            return segment(item, seg);' 'if (true) {
            return segment(item, seg);'
    mutate "dash: the phone clock, not the server's" DashLive.java \
        'for (String[] timing : manifest.utcTimings) {' 'for (String[] timing : new String[0][]) {' \
        'if (first.serverMs > 0) {' 'if (false) {'
    mutate "dash: Periods numbered by their place in the manifest" DashLoader.java \
        'int sequence = live.sequenceOf(period);' 'int sequence = period.index;'
    mutate "dash: a static manifest read by the clock loses its last segment" DashLoader.java \
        'at = Math.max(at, period.startUs + period.durationUs + DashManifest.LIVE_MARGIN_US);' 'at = at + 0;'
    mutate "dash: the whole live window listed" DashManifest.java \
        'long first = Math.max(0, ended - MAX_LIVE_WINDOW);' 'long first = 0;'
    mutate "dash: the Location ignored" DashLive.java \
        'reloadUrl = m.location != null ? m.location : doc.url.toString();' 'reloadUrl = doc.url.toString();' \
        'this.reloadUrl = manifest.location != null ? manifest.location : first.url.toString();' 'this.reloadUrl = first.url.toString();'
    mutate "dash: a manifest load per lane" DashLive.java \
        '>= refreshMs() - SAME_RELOAD_MS) {' '>= 0) {'
    mutate "dash: an open timeline not repeated up to now" DashManifest.java \
        'long upTo = nowUs - period.startUs - LIVE_MARGIN_US;' 'long upTo = 0;'
    mutate "dash: the last @duration segment not optional" DashManifest.java \
        'i == n - 1 && n > 1));' 'false));'
    mutate "dash: DRM not refused" DashResolver.java \
        'sawProtected = true;' 'sawProtected = false;'
    mutate "dash: an older manifest load believed" DashLive.java \
        'if (olderThanHeld(m) && ++olderLoads < MAX_OLDER_LOADS) {' 'if (false) {'
    mutate "dash: missing computed segments counted as gone" HlsDownloader.java \
        'if (live && e instanceof ComputedMissingException) {' 'if (false) {'
    mutate "dash: the clock asked before the DRM check" DashLive.java \
        '        this.firstDoc = first;
    }' '        this.firstDoc = first;
        syncClock(first);
        clockSynced = true;
    }'
    mutate "dash: microseconds to ticks as a plain product" DashManifest.java \
        'return us / 1_000_000 * timescale + (us % 1_000_000) * timescale / 1_000_000;' 'return us * timescale / 1_000_000;'
    mutate "dash: a Period's sound not cut to it" HlsRemuxer.java \
        'if (l.windowOff || !l.has(audio)) {' 'if (true) {'
    mutate "dash: a Period's offset not subtracted" HlsRemuxer.java \
        'timeUs -= lane.periodPtoUs;' 'timeUs -= 0;'
    mutate "dash: a Period's sound cut by the frame's start" HlsRemuxer.java \
        'long half = frame / 2;' 'long half = 0;'
    mutate "dash: avc3 / hev1 parameter sets not read from the stream" InbandParameterSets.java \
        '        return (MimeTypes.VIDEO_H264.equals(mime) || MimeTypes.VIDEO_H265.equals(mime))
                && f.initializationData.isEmpty();' '        return false;'
    mutate "dash: ClearKey counted as DRM" DashManifest.java \
        'if (n.equals(uuid)) {' 'if (false) {'
    mutate "dash: a Period's unreadable video dropped, not refused" DashResolver.java \
        'if (refused == null && listsVideo && vCands.isEmpty()) {' 'if (false) {'
    mutate "dash: a Period's unreadable sound dropped, not refused" DashResolver.java \
        'if (refused == null && listsAudio && aSets.isEmpty() && !muxedVideo) {' 'if (false) {'
    mutate "dash: a @dependencyId Representation chosen" DashManifest.java \
        'this.dependent = node.attr("dependencyId") != null;' 'this.dependent = false;'
    mutate "dash: an MPD @refId definition applied everywhere" DashManifest.java \
        'if (definitions && c.attr("refId") != null) {' 'if (false) {'
    mutate "dash: a protected main set swapped for an alternate" DashResolver.java \
        'if (main.isEmpty() && mainProtected) {' 'if (false) {'
    mutate "dash: a live protected Period refused, not the end" DashResolver.java \
        'if (live && (anyVideo || anyAudio)) {' 'if (false) {'
    mutate "dash: a live recording past the protected Period's start not ended" DashLoader.java \
        '&& live.nowUs >= live.endUs + DashManifest.LIVE_MARGIN_US) {' '&& false) {'
    mutate "dash: the mime type before the codecs" DashManifest.java \
        '            if (kind != OTHER) {
                return kind;
            }' ''
    mutate "dash: an init section's DRM pssh not refused" HlsRemuxer.java \
        'if (drmSystem) {
                return true;
            }' ''
    mutate "dash: a Pattern's pE ignored" DashManifest.java \
        'pe = (int) Math.floorMod(parseLong(s.attr("pE"), 0), (long) pat.length);' 'pe = 0;'
    mutate "dash: the pattern property left unknown" DashManifest.java \
        'case "urn:mpeg:dash:pattern:2024":' ''
    mutate "dash: a live pattern skipped by its first duration" DashManifest.java \
        '            if (pat == null) {
                return t + n * d;' '            if (true) {
                return t + n * d;'
    mutate "dash: the manifest's query not passed to the segments" DashManifest.java \
        'return r.set.urlQuery != null ? withQuery(a, r.set.urlQuery) : a;' 'return a;'
    mutate "encryption: a partial file kept after clear samples" HlsDownloader.java \
        'if (remuxer.samplesWritten() == 0 || (e.encrypted && !live)) {' 'if (remuxer.samplesWritten() == 0) {'
    mutate "clearkey: a DRM pssh beside a ClearKey key refused" HlsRemuxer.java \
        'if (lane.sampleAes == null && !lane.incomingKey && isDrmSystem(drmInit)) {' 'if (isDrmSystem(drmInit)) {'
    mutate "clearkey: a Laurl read in another scheme's element" DashManifest.java \
        'if (scheme == null || !CLEARKEY_SCHEME.equalsIgnoreCase(scheme.trim())) {' 'if (scheme == null) {'
    mutate "clearkey: cookies sent to another origin" HlsDownloader.java \
        'boolean sameOrigin = source != null &&' 'boolean sameOrigin = true ||'
    mutate "clearkey: a key for a KID not asked for taken" ClearKeys.java \
        'if (!wanted.isEmpty() && !wanted.contains(hex)) {' 'if (false) {'
    mutate "clearkey: license redirects followed" HlsDownloader.java \
        'followRedirects(false).followSslRedirects(false)' 'followRedirects(true).followSslRedirects(true)'
    mutate "clearkey: cbc1's chain restarted at each subsample" HlsRemuxer.java \
        '&& !C.CENC_TYPE_cbc1.equals(cencScheme())' ''
    mutate "clearkey: a DRM system beside ClearKey refused" DashManifest.java \
        '&& clearKeyUrl == null;' ';'
    mutate "clearkey: a single file through the merge" DashLoader.java \
        'if (vFile && aFile && !clearKey) {' 'if (vFile && aFile) {'
    mutate "clearkey: an HLS DRM key line wins over an open one" HlsMediaPlaylist.java \
        'if (!(keyGroupOpen && key != null && !key.isDrm() && k.isDrm())) {' 'if (true) {'
    mutate "clearkey: a rotated KID asked for every sample" SampleAes.java \
        'keysByKid.put(h, k);' ''
    mutate "clearkey: a LAN license address allowed" HlsDownloader.java \
        '|| a.isSiteLocalAddress()' ''
    mutate "clearkey: an HLS ClearKey keyformat read as DRM" HlsMediaPlaylist.java \
        'if (format != null && isClearKeyFormat(format) && uri != null' 'if (false && format != null && uri != null'
    mutate "page keys: not used for a track with no key line" HlsDownloader.java \
        'if (sampleAes == null && !pageKeys.isEmpty()' 'if (false'
    mutate "page keys: a Widevine-named track not opened by them" DashManifest.java \
        'r.protectedContent = false;' ''
    mutate "page keys: a license request made beside them" HlsDownloader.java \
        'boolean allFromPage = !want.isEmpty();' 'boolean allFromPage = false;'
    mutate "page keys: a sub-frame replaces the top frame's" PageClearKeys.java \
        'if (was != null && was.topFrame && !topFrame) {' 'if (false) {'
    mutate "page keys: a single file kept on the merge" DashLoader.java \
        '(v.clearKeyUrl != null || v.pageKeyed)' 'v.clearKeyUrl != null'
    mutate "cover: the picture not written" Mp4Tags.java \
        'return 13;' 'return 0;'
    mutate "live: a pair's sound before its first picture kept" HlsRemuxer.java \
        'if (trimLeadSound && both && !anySequenceAnchored) {' 'if (false) {'
    mutate "dash: the sound before a Period kept" HlsRemuxer.java \
        'return periodUs + half < 0 && !(firstOfFile && periodUs >= -frame);' 'return false;'
    mutate "dash: a Period's pictures past its end kept" HlsRemuxer.java \
        '&& p >= duration - edge) {' '&& false) {'
    mutate "dash: every sidx reference listed for every Period" DashLoader.java \
        'segs = split.mediaTimed ? inPeriod(split.segments, pto, periodDuration) : split.segments;' 'segs = split.segments;'
    mutate "dash: a reference a microsecond into the Period read by it" DashLoader.java \
        'static final long EDGE_US = 1000;' 'static final long EDGE_US = 0;'
    mutate "dash: sound ending at a shared file's cut read as a disagreement" HlsRemuxer.java \
        'if (!l.anchored && outside == sound && !meetsWindow) {' 'if (!l.anchored && outside == sound) {'
    # The audio extraction (HLS_ONLY=extract MUTANT_ONLY=extract runs only these, quickly).
    mutate "extract: Opus granule miscounted" AudioExtractor.java \
        'granule += n;' 'granule += n + 1;'
    mutate "extract: Opus pre-skip dropped" AudioExtractor.java \
        'byte[] head = in.clone();' 'byte[] head = in.clone(); head[10] = 0; head[11] = 0;'
    mutate "extract: Opus end trim ignored" AudioExtractor.java \
        'trim = Math.min(trim, granule - pageStart);' 'trim = 0;'
    mutate "extract: AAC priming left in" AudioExtractor.java \
        'if (chosen.encoderDelay > 0 || chosen.encoderPadding > 0) {' 'if (false) {'
    mutate "extract: the source's edit length not kept" Mp4FileWriter.java \
        'if (t.gaplessPresentedUs > 0) {' 'if (false) {'
    mutate "extract: fMP4 edit not kept as the delay" TrackFileSource.java \
        'if (local && wantType == C.TRACK_TYPE_AUDIO && editOffsetUs < 0' 'if (false && editOffsetUs < 0'
    mutate "extract: the first track, not the default" TrackFileSource.java \
        'if (f != null && (f.selectionFlags & C.SELECTION_FLAG_DEFAULT) != 0) {' 'if (false) {'
    mutate "extract: no shift to 0" AudioExtractor.java \
        'origin = s.timeUs;' 'origin = 0;'
    mutate "extract: Ogg CRC left 0" OggWriter.java \
        'putInt(page, 22, crc(page));' 'putInt(page, 22, 0);'
    mutate "extract: MP3 Xing frame not written" AudioExtractor.java \
        'put(xing, 0, xing.length);' '// none'
    mutate "extract: MP3 LAME delay not offset by the decoder's 529" AudioExtractor.java \
        'int delay = Math.max(0, Math.min(4095, f.encoderDelay - 529));' 'int delay = Math.max(0, Math.min(4095, f.encoderDelay));'
    mutate "extract: Vorbis samples keep Media3's 4 bytes" AudioExtractor.java \
        'trailing = samplesCarryCount ? 4 : 0;' 'trailing = 0;'
    mutate "extract: FLAC comment block not marked last" AudioExtractor.java \
        'writeBlock(blocks, 4, comment, 0, comment.length, true);' 'writeBlock(blocks, 4, comment, 0, comment.length, false);'
    mutate "extract: Opus from MP4 left big-endian" AudioExtractor.java \
        'if (in[8] == 0) {' 'if (false) {'
    mutate "extract: Ogg packet of 255*n bytes not closed by a 0" OggWriter.java \
        'if (chunk < 255) {' 'if (chunk < 255 || left == 0) {'
    mutate "extract: Ogg continued flag never set" OggWriter.java \
        'pageContinued = at != off;' 'pageContinued = false;'
    mutate "extract: an empty audio track kept as a file" AudioExtractor.java \
        'if (samplesWritten == 0) {' 'if (false) {'
    mutate "extract: a cut file's audio thrown away" AudioExtractor.java \
        'if (closed) {
                    throw new CutShort(cause);' 'if (false) {
                    throw new CutShort(cause);'
    mutate "extract: the file's own tags dropped" AudioExtractor.java \
        'tags = withSourceTags(tags, f.metadata);' 'tags = tags;'
    mutate "probe: MPEG audio and DTS in MP4 never read past the moov" MediaProbe.java \
        'if (extractor instanceof Mp4Extractor && output.declaredWithoutFormat()) {' 'if (false) {'
    mutate "probe: a fragmented MP4's fragments not walked" MediaProbe.java \
        'walked = FragmentDuration.of(' 'walked = 0 * FragmentDuration.of('
    mutate "probe: a partly fragmented MP4's moov samples not counted" FragmentDuration.java \
        'if (mediaDuration > 0 && mediaDuration != 0xFFFFFFFFL) {' 'if (false) {'
    mutate "probe: an ISO file with unlisted brands refused" MediaProbe.java \
        'if (extractor == null && n >= 12 && ascii(head, 4, 4).equals("ftyp")) {' 'if (false) {'
    mutate "probe: Opus at the stream's own rate" MediaProbe.java \
        's.sampleRate = "opus".equals(s.codecName) ? 48000 : Math.max(0, f.sampleRate);' 's.sampleRate = Math.max(0, f.sampleRate);'
    mutate "probe: Dolby Vision always HEVC" CodecNames.java \
        'if (c.startsWith("dvav") || c.startsWith("dva1")) {' 'if (false) {'
    mutate "probe: a VBR MP3's duration from its first frame" MediaProbe.java \
        'output.measureGuess = extractor instanceof Mp3Extractor;' 'output.measureGuess = false;'
    mutate "probe: an ID3 tag counted as audio" MediaProbe.java \
        'res.durationUs = (res.length - output.firstDataPosition) * 8L' 'res.durationUs = (res.length) * 8L'
    mutate "probe: a second probe fetches the AES key again" MediaProbe.java \
        'byte[] known = knownKey(key);' 'byte[] known = null;'
    mutate "probe: a TIFF's directory past the head not read" MediaProbe.java \
        '(isJpeg(head) || isTiff(head))' '(isJpeg(head))'
    mutate "probe: a master playlist read as media" MediaProbe.java \
        'if (playlist.master) {' 'if (false) {'
    mutate "probe: Matroska named as WebM" MediaProbe.java \
        'return "matroska".equals(ebmlDocType(head, n)) ? "matroska" : "matroska,webm";' 'return "matroska,webm";'
    mutate "probe: a JSON or HTML answer read as media" MediaProbe.java \
        'if (n > 0 && looksLikeText(head, n)) {' 'if (false) {'
    mutate "probe: stop() not passed to the reader" MediaProbe.java \
        '        if (r != null) {
            r.stop();
        }
    }' '    }'
    mutate "probe: a picture's dHash from unaveraged pixels" DHash.java \
        'double wy = Math.min(y1, y + 1) - Math.max(y0, y);' 'double wy = y == (int) y0 ? 1 : 0;' \
        'double wx = Math.min(x1, x + 1) - Math.max(x0, x);' 'double wx = x == (int) x0 ? 1 : 0;'
    mutate "probe: the probe stops at the first seek map" MediaProbe.java \
        'if (wantSamples > 0 && ((measureGuess && durationGuessed) || durationUs == C.TIME_UNSET)) {' 'if (false) {'
    mutate "probe: the ftyp brand not read" MediaProbe.java \
        'res.majorBrand = ascii(head, 8, 4).trim();' 'res.majorBrand = null;'
    mutate "probe: a refused connection waited out" HttpReader.java \
        'if (refusedIsFinal && (e' 'if (false && (e'
    mutate "probe: a Range-ignoring answer retried as an outage" HttpReader.java \
        'HttpStatusException | RangeIgnoredException | ShorterException' 'HttpStatusException | ShorterException'
    mutate "probe: a far seek read through past the budget" HttpReader.java \
        'if (offset > maxSkip) {' 'if (false) {'
    mutate "probe: no deadline inside the reader" HttpReader.java \
        'deadline = nanoTime == 0 ? 1 : nanoTime;' 'deadline = 0;'
    mutate "probe: SAMPLE-AES stream types not read" MediaProbe.java \
        'streamType = SampleAes.clearStreamType(streamType);' 'streamType = streamType;'
    mutate "probe: ASF length with its preroll" OldContainers.java \
        ' - le(b, d + 56, 8) * 1000' ''
    mutate "probe: CAF data length without its edit count" OldContainers.java \
        'size >= 0 ? size - 4' 'size >= 0 ? size - 40000'
    mutate "probe: AIFF sowt taken for big-endian" OldContainers.java \
        'case "sowt": return bytes <= 1 ? "pcm_s8" : "pcm_s" + bytes * 8 + "le";' 'case "sowt": return "pcm_s16be";'
    mutate "probe: a live playlist read from its oldest segment" MediaProbe.java \
        'int from = res.live ? Math.max(0, playlist.segments.size() - LIVE_EDGE_SEGMENTS) : 0;' 'int from = 0;'
    mutate "probe: DASH looked for in the first 512 characters" MediaProbe.java \
        'MediaFileKind.of(Arrays.copyOf(head, n)).route == MediaFileKind.Route.DASH' 'text.toLowerCase(Locale.ROOT).contains("<mpd")'
    mutate "probe: an FLV with no duration not read at its end" MediaProbe.java \
        'long last = flvLastTimestampUs(reader, res.length);' 'long last = 0;'
    mutate "probe: a TS piece behind a picture taken for the picture" MediaProbe.java \
        'if (image != null && SegmentBytes.coversTs(head, n)) {' 'if (false) {'
    mutate "probe: a flat picture taken for a TS piece" SegmentBytes.java \
        'if (packets && moves) {' 'if (packets) {'
    mutate "probe: a master's audio playlist left out" MediaProbe.java \
        'ProbeResult r = choice.audioUrl != null ?' 'ProbeResult r = false ?'
    mutate "probe: a master inside a master taken for a rendition" MediaProbe.java \
        'return r != null && r.masterText == null ? r : null;' 'return r;'
    mutate "probe: an animated WebP named as a still one" ImageHeaders.java \
        'new Info("webp_anim", "webp_anim", w, h, true, null)' 'new Info("webp_pipe", "webp", w, h, true, null)'
    mutate "probe: thumb: any sample taken, not a keyframe" MediaProbe.java \
        'if ((flags & C.BUFFER_FLAG_KEY_FRAME) != 0 && start >= 0 && size > 0' 'if (start >= 0 && size > 0'
    mutate "probe: thumb: a frame cut at the end of the input taken" MediaProbe.java \
        'return t.keyframe != null ? t.keyframe : t.earlier;' 'return t.keyframe != null ? t.keyframe : t.earlier != null ? t.earlier : t.unconfirmed;'
    mutate "probe: thumb: the thumbnail fetches a key" MediaProbe.java \
        'if (!mayFetch && knownKey(key) == null) {' 'mayFetch = true; if (false) {'
    mutate "probe: thumb: a SAMPLE-AES key asked for at capture" MediaProbe.java \
        'if (k == null && !fetchFrameKeys) {' 'if (k == null && !fetchKeys) {'
    mutate "probe: thumb: the player's decoy taken for the key" MediaProbe.java \
        'if (clear != null && opens(clear)) {' 'if (clear != null) {'
    mutate "probe: thumb: an fMP4 segment's key not proven" MediaProbe.java \
        'if (FRAGMENT_BOXES.contains(box)) {' 'if (false) {'
    mutate "probe: thumb: a SAMPLE-AES key asked for twice" MediaProbe.java \
        'KeyCache.record(key.uri, k);' ''
    mutate "probe: thumb: a proven key does not replace a copy" KeyCache.java \
        'if (PROVEN.add(url)) {' 'if (!KEYS.containsKey(url)) {'
    mutate "probe: thumb: a decoy kept as the key" MediaProbe.java \
        'if (other != null && opens(other)) {' 'if (other != null) {'
    mutate "frame: a Common Encryption sample left encrypted" MediaProbe.java \
        'return Arrays.copyOfRange(sample, from, sample.length);' 'return sample;'
    mutate "frame: a DASH track only the page's keys open not read" MediaProbe.java \
        '.withPageKeys(pageKeys.keySet())' ''
    mutate "probe: thumb: the segment byte bound ignored" MediaProbe.java \
        'int want = frame ? Math.min(segmentHeadBytes, keyframeBytes) : segmentHeadBytes;' 'int want = segmentHeadBytes;'
    mutate "probe: thumb: a VOD's keyframe from its first segment" MediaProbe.java \
        'segmentAt(playlist, Math.min(PLAYLIST_FRAME_US, res.durationUs / 10))' '0'
    mutate "probe: thumb: an MP4 not seeked to its keyframe 3 s in" MediaProbe.java \
        'output = drive(extractor, reader, input, res.length, o, o.keyframeAfterUs, -1);' 'output = drive(extractor, reader, input, res.length, o, 0, -1);'
    mutate "probe: thumb: an MP4 read for its facts, then again for its frame" MediaProbe.java \
        'boolean mp4Frame = keyframeBytes > 0 && keyframeExtraReads && extractor instanceof Mp4Extractor;' 'boolean mp4Frame = false;'
    mutate "probe: thumb: an MP4's frame read with no extra reads allowed" MediaProbe.java \
        'boolean mp4Frame = keyframeBytes > 0 && keyframeExtraReads && extractor instanceof Mp4Extractor;' 'boolean mp4Frame = keyframeBytes > 0 && extractor instanceof Mp4Extractor;'
    mutate "probe: thumb: an fMP4 segment read with no extra reads allowed" MediaProbe.java \
        'if (frame && data != null && data.length > 0 && !keyframeExtraReads) {' 'if (frame && data != null && data.length > 0 && false) {'
    mutate "probe: thumb: an own read not reported" MediaProbe.java \
        '                res.keyframeExtra = true;
                keyframeExtraSpent = true;
                byte[] head' '                byte[] head'
    mutate "probe: thumb: a segment's in-memory seek taken as its end" MediaProbe.java \
        '                bytes.pos = (int) seek.position;' '                if (seeks > 0) break;
                bytes.pos = (int) seek.position;'
    mutate "probe: thumb: the last frame of a file not taken at its end" MediaProbe.java \
        '                output.inputWasWhole();
                stopReason = "eof";' '                stopReason = "eof";'
    mutate "probe: thumb: a TS seeked mid-GOP" MediaProbe.java \
        'long seekTo = e instanceof Mp4Extractor || e instanceof FragmentedMp4Extractor ? at : 0;' 'long seekTo = at;'
    mutate "probe: thumb: a SAMPLE-AES picture left encrypted" MediaProbe.java \
        '? keys.decryptH264(sample, 0, sample.length) : sample;' '? sample : sample;'
    mutate "probe: thumb: VP9 and AV1 without their codec record" KeyframeClip.java \
        'Format f = FiredownBoxes.withCsdFromSample(k.format, k.data);' 'Format f = k.format;'
    mutate "probe: thumb: MPEG-4 Part 2 without its headers" KeyframeClip.java \
        'byte[] config = mpeg4Config(k.data);' 'byte[] config = null;'
    mutate "probe: thumb: DASH from the largest Representation" MediaProbe.java \
        'DashManifest.Representation smallest = q.video.get(q.video.size() - 1);' 'DashManifest.Representation smallest = q.video.get(0);'
    mutate "probe: thumb: DASH from the first Period" MediaProbe.java \
        'return longest >= 0 ? longest : first;' 'return first;'
    mutate "probe: thumb: DASH WebM read" MediaProbe.java \
        'if (mime.contains("webm")) {' 'if (false) {'
fi
exit $status
