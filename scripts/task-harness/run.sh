#!/bin/sh
# Drives the REAL TaskManager (the media/vault task service), TaskRunnable,
# TaskRepository and all three tasks (audio extraction, vault lock, vault
# unlock) on a plain JVM. JDK only. The audio task's AudioExtractor is the
# harness's own (stub/com/solarized/firedown/hls: the real class's public API
# and contract, scripted by FakeExtractor): Media3 is not on this classpath.
#
#   sh scripts/task-harness/run.sh                      # the suite + the mutants
#   sh scripts/task-harness/run.sh stress [sec] [seed]  # randomized storm (default 20 s, seed 1)
#   sh scripts/task-harness/run.sh group <n>            # one group of the suite
#   sh scripts/task-harness/run.sh mutants              # only the teeth checks
#
# Groups (one JVM each, so one process per group, as on a phone):
#   1  each task's happy path: Started -> Progress -> Finished(<action>) with
#      the produced entity, the output on disk, TaskRepository in flight
#      during and not after, foreground with the right title/icon/type and
#      a Cancel that starts TaskManager, the file's name (or the count, for
#      anything in the Safe Folder) on every re-post, left at the end (the
#      running job's entity renamed at the first Progress, which the line
#      must not follow), a partial wake lock held during and released after,
#      stopped by stopSelfResult(newest id). The audio result is a NEW row
#      beside the source, named after it with the extractor's Kind (.m4a /
#      audio/mp4 by default; 1k mp3 and opus), the source file and row as
#      they were, the extractor fed the source's bytes, its output, the
#      scratch dir and MediaTags' tags, published unless in the Safe Folder;
#      1n the output name taken on disk and by a row: the next free one.
#      Every case: every source ParcelFileDescriptor and extractor closed
#   2  each task cancelled mid-work, by its own cancel action and by the
#      notification's CANCEL_CURRENT: prompt, the cancel result, partial
#      output deleted, sources intact, no row, no fd left open, end state;
#      2e the ERROR result of each extraction failure, ONE Finished with its
#      message (no audio track / unsupported codec, at open and mid-file /
#      a track with no samples / an IOException in the constructor, open or
#      before the first sample / no space left); 2f a source cut short after
#      some audio: ONE Finished(ERROR, task_audio_cut_short), the output kept
#      and listed with no duration; 2g an unreadable source (openReadOnly
#      null): read_failed, no extractor; 2h an encrypted Safe Folder source;
#      2i the video's folder takes no new file: task_audio_failed, nothing
#      extracted
#   3  cancels in the windows before the work: before run() (as runJob takes
#      the wake lock), at Started (before the extractor exists:
#      AudioEncodeTask.stop() must not touch the null field), inside
#      AudioExtractor's constructor (the field still null) and inside open()
#      (stop() reaches the extractor); 3d an empty entity list (run()'s own
#      stop() after an early return)
#   4  input snapshots: a second start accepted after the first became the
#      current task, before it read its file list (4a audio, 4b lock), and
#      mid-copy (4c unlock), does not change the first one's files; 4d a
#      cancel stops the running task, not the queued one
#   5  the orphan: the system destroys the service mid-task; a SECOND
#      instance receives the cancel (the static current runnable); 5d a new
#      instance created while the old instance's task still unwinds
#   6  onTimeout(int,int) (SDK 35) and onTimeout(int) (SDK 34) mid-task
#   7  startForeground refused (always / at start), the app going to the
#      background mid-task and with a task queued
#   8  service lifetime: a start arriving while the last job finishes, a
#      cancel / null / unknown intent with nothing running, other intents
#      during a task, two starts and one stop, another kind of task's cancel
#   11 what the UI observer receives (every event, in order, with the main
#      thread busy), a null entity, a vault lock with a missing source, a
#      read error mid-copy, a lock of 800 rows by ItemLists token; 11g the
#      running task a screen reads mid-task
#      (there during, kept through the browser's Cancelled, gone after)
#   9  a short stress (3 s); `stress` runs it longer
# Then the MUTANTS (Prepare.java edits the copied source in the temp dir):
#   M1 the static current runnable as an instance field  -> 5b/5c must fail
#   M2 getQueueList reading the LATEST start's file list -> 4a/4b must fail
#   M3 TaskRunnable.run() resetting the stop flag         -> 3a must fail
#   M4 AudioEncodeTask.stop() without its null check on
#      the extractor                                      -> 3b/3d audio must fail
#   M5 a Safe Folder file's name in the notification       -> 1 vault cases must fail
#   M6 the notification line read at every re-post        -> 1.audio foreground must fail
#   M7 a UI Cancelled clearing the running task            -> 11g must fail
#   M8 a source cut short also announced as a success     -> 2f must fail
#   M9 the source's ParcelFileDescriptor never closed     -> 1 audio must fail
#   M10 the audio row keeping the video row's id          -> 1 audio must fail
#
# The system side (android.app.Sys) models ActivityManager for one service:
# startIds handed out on startService, delivery later on a main looper,
# stopSelfResult only on the newest id, startForeground refused from the
# background, a parcelled copy of every intent. The JVM runs from /, like an
# Android app process.
# COMMONS_IO_JAR=<jar> picks the commons-io jar; COMMONS_IO_STUB=1 forces the
# fallback stub (stub-commons-io/).
set -u
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT

find_commons_io() {
  if [ -n "${COMMONS_IO_STUB:-}" ]; then return; fi
  if [ -n "${COMMONS_IO_JAR:-}" ] && [ -f "$COMMONS_IO_JAR" ]; then echo "$COMMONS_IO_JAR"; return; fi
  for j in $(find "$HOME/.gradle/caches/modules-2/files-2.1/commons-io" -name 'commons-io-2*.jar' 2>/dev/null | grep -v -e sources -e javadoc | sort | tail -1) \
           $(ls /opt/gradle*/lib/commons-io-*.jar 2>/dev/null | tail -1) \
           $(ls "$HOME"/.m2/repository/commons-io/commons-io/*/commons-io-*.jar 2>/dev/null | grep -v sources | tail -1); do
    if [ -f "$j" ]; then echo "$j"; return; fi
  done
}
CIO=$(find_commons_io)
if [ -n "$CIO" ]; then
  echo "commons-io: $CIO"
else
  echo "commons-io: not found, using the stub (stub-commons-io/)"
fi
TIMEOUT=""
if command -v timeout >/dev/null 2>&1; then TIMEOUT="timeout 600"; fi

# build <name> [--mutate=x]
build() {
  name=$1; shift
  mkdir -p "$OUT/$name"
  if ! java "$HERE/tools/Prepare.java" "$ROOT" "$OUT/$name/gen" "$@" >"$OUT/$name.prep" 2>&1; then
    grep -v '^Picked up JAVA_TOOL_OPTIONS' "$OUT/$name.prep" >&2
    return 1
  fi
  grep -v '^Picked up JAVA_TOOL_OPTIONS' "$OUT/$name.prep" >&2
  if [ -n "$CIO" ]; then
    CP="$HERE/stub:$CIO"; EXTRA=""
  else
    CP="$HERE/stub"; EXTRA=$(find "$HERE/stub-commons-io" -name '*.java')
  fi
  # shellcheck disable=SC2046,SC2086
  if ! javac -nowarn -d "$OUT/$name/classes" -cp "$CP" $(find "$HERE/stub" "$OUT/$name/gen" "$HERE/src" -name '*.java') $EXTRA \
       >"$OUT/$name.javac" 2>&1; then
    grep -v '^Picked up JAVA_TOOL_OPTIONS' "$OUT/$name.javac" >&2
    return 1
  fi
}

# runjvm <build> <args...>, from / (an app process's working directory)
runjvm() {
  b=$1; shift
  CPR="$OUT/$b/classes"
  if [ -n "$CIO" ]; then CPR="$CPR:$CIO"; fi
  (cd / && $TIMEOUT java -cp "$CPR" com.solarized.firedown.harness.TaskHarness "$@")
}

FAILS=0
LOG="$OUT/all.log"
: > "$LOG"

suite_group() {
  echo
  echo "== group $1 =="
  runjvm real "$@" 2>&1 | grep -v '^Picked up JAVA_TOOL_OPTIONS' | tee -a "$LOG"
}

# mutant <label> <mutation> <groups> <must-fail-regex> <what>
mutant() {
  label=$1; mut=$2; groups=$3; must=$4; what=$5
  echo
  echo "== mutant $label: $what =="
  if ! build "m-$mut" "--mutate=$mut" 2>"$OUT/m-$mut.err"; then
    cat "$OUT/m-$mut.err"
    echo "FAIL  10.$label.builds  [the mutant did not build: the anchor moved?]" | tee -a "$LOG"
    return
  fi
  : > "$OUT/m-$mut.log"
  for g in $groups; do
    runjvm "m-$mut" "$g" 2>&1 | grep -v '^Picked up JAVA_TOOL_OPTIONS' >> "$OUT/m-$mut.log"
  done
  hits=$(grep -E "^FAIL  ($must)" "$OUT/m-$mut.log" | cut -c7- | cut -d' ' -f1 | tr '\n' ' ')
  if [ -n "$hits" ]; then
    echo "PASS  10.$label.has-teeth  [fails on the mutant: $hits]" | tee -a "$LOG"
  else
    echo "FAIL  10.$label.has-teeth  [no check matching /$must/ failed on the mutant]" | tee -a "$LOG"
  fi
  all=""
  for c in $(grep '^FAIL' "$OUT/m-$mut.log" | cut -c7- | cut -d' ' -f1); do
    if grep -q "^FAIL  $c " "$LOG"; then all="$all $c(also-real)"; else all="$all $c"; fi
  done
  echo "      every check failing on this mutant:$all"
}

run_mutants() {
  mutant M1 instance-runnable "5 4" "5b\.audio\.second-instance-cancel|5c\.audio\.second-instance-cancel" \
    "sCurrentRunnable as an instance field"
  echo "INFO  10.M1  group 4 is expected to PASS on M1: its starts all land on ONE instance, where an instance field and a static one are the same; M2 is group 4's mutant"
  mutant M2 shared-inputs "4" "4a\.|4b\." \
    "getQueueList reads the LATEST start's file list"
  mutant M3 reset-stop "3" "3a\." \
    "TaskRunnable.run() resets the stop flag"
  mutant M4 audio-stop-npe "3" "3b\.audio\.no-exception-on-stop|3d\.audio\.empty-list\.no-exception" \
    "AudioEncodeTask.stop() without the null check (the shipped NPE)"
  mutant M5 vault-names "1" "1\.audio\.vault-source\.foreground|1\.lock\.files1\.foreground|1\.unlock\.files1\.foreground" \
    "a Safe Folder file's name in the notification"
  mutant M6 live-text "1" "1\.audio\.foreground|1\.audio\.sdk34\.foreground" \
    "the notification's file line read at every re-post"
  mutant M7 cancel-clears-running "11" "11g\.audio-running-task\.ui-cancelled-keeps-it" \
    "the browser's Cancelled clearing the running task"
  mutant M8 cutshort-announces "2" "2f\.audio\.cut-short\.one-error-result" \
    "a source cut short announced as a success too"
  mutant M9 pfd-leak "1" "1\.audio(\.sdk34|\.vault-source)?\.source-descriptors-and-extractors-closed" \
    "the source's ParcelFileDescriptor never closed"
  mutant M10 audio-same-id "1" "1\.audio\.result|1k\.audio\." \
    "the audio row keeping the video row's id"
}

summary() {
  p=$(grep -c '^PASS' "$LOG")
  f=$(grep -c '^FAIL' "$LOG")
  echo
  echo "== $p passed, $f failed =="
  if [ "$f" -gt 0 ]; then
    grep '^FAIL' "$LOG" | cut -c7- | cut -d' ' -f1 | sed 's/^/  failed: /'
    exit 1
  fi
  exit 0
}

MODE="${1:-suite}"
case "$MODE" in
  stress)
    build real || exit 2
    suite_group 9 "${2:-20}" "${3:-1}"
    summary
    ;;
  group)
    build real || exit 2
    suite_group "${2:-1}"
    summary
    ;;
  mutants)
    run_mutants
    summary
    ;;
  suite)
    build real || exit 2
    for g in 1 2 3 4 5 6 7 8 11; do suite_group "$g"; done
    suite_group 9 3 1
    run_mutants
    summary
    ;;
  *)
    echo "usage: run.sh [suite | stress [sec] [seed] | group <n> | mutants]"
    exit 2
    ;;
esac
