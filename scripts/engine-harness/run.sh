#!/bin/sh
# Drives the REAL DownloadEngine (the download queue extracted from the
# RunnableManager service) on a plain JVM: intents in, Host callbacks out.
# Checks the state machine end to end — start/queue/active promotion at the
# pool bound, natural finish → finished notification → idle, user Finish,
# delete of an active and of a queued task, restart of an errored row, a
# strategy error, a vault start placed in the safe folder (10c), the
# Android-15 FGS-timeout seal (ERROR + SYSTEM_TIMEOUT,
# and cancelAll must NOT stamp FINISHED over it), the vault/regular
# notification split, the filename-collision loop, the main-thread guard on
# filePathInTasks, the bottom bar's progress line per mode (section 16:
# equal shares, a finished download held at 100% until the group ends, no
# known total or nothing moved yet → indeterminate, vault vs regular), and a
# final leak sweep (every started download thread unwound, no handler
# exception swallowed).
#
#   sh scripts/engine-harness/run.sh                  # the suite (EngineHarness, then StaleIntentRepro)
#   sh scripts/engine-harness/run.sh stress [sec] [seed]   # randomized concurrency storm
#
# The stress mode (EngineStress) hammers the same real engine from several
# "UI" threads with a random mix of start / natural finish / user Finish /
# delete / restart / strategy error / FGS-timeout seal, with names chosen to
# collide, then drains and checks the invariants that must hold under any
# interleaving: no exception on the engine thread, no task in both lists or
# twice in one, every started thread unwound, every row terminal or deleted,
# no two live tasks on one path, path set empty at rest, idle reported.
#
# Real classes under test are COPIED from app/src at run time — never
# re-implemented. android.os.Handler/Looper/HandlerThread are a REAL
# queue-backed loop (the threading contract is part of what is tested), and
# DownloadTask/DownloadRunnable are collaborator stubs mirroring only the
# contract the engine relies on (the seal latch, the lifecycle messages) —
# the real ones drag in every strategy and Room. Section 13 drives
# DownloadIntents, the UI→service hand-off, under a stubbed Parcel: a request
# rides the Intent while small, a list as a list, one past the cap as a parked
# batch + token, a token read twice starts nothing and stops the service, a
# refused startService un-parks, the 17th park evicts the first. Needs only a JDK.
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT
SRC="$ROOT/app/src/main/java/com/solarized/firedown"
mkdir -p "$OUT/src/com/solarized/firedown/manager" "$OUT/src/com/solarized/firedown/data" \
         "$OUT/src/com/solarized/firedown/utils"
cp "$SRC/manager/DownloadEngine.java"  "$OUT/src/com/solarized/firedown/manager/"
cp "$SRC/manager/RecordingFiles.java"  "$OUT/src/com/solarized/firedown/manager/"
mkdir -p "$OUT/src/com/solarized/firedown/hls"
cp "$SRC/hls/Mp4Recovery.java"        "$OUT/src/com/solarized/firedown/hls/"
cp "$SRC/manager/DownloadIntents.java" "$OUT/src/com/solarized/firedown/manager/"
cp "$SRC/manager/ItemLists.java"       "$OUT/src/com/solarized/firedown/manager/"
cp "$SRC/manager/ServiceActions.java"  "$OUT/src/com/solarized/firedown/manager/"
cp "$SRC/IntentActions.java"           "$OUT/src/com/solarized/firedown/"
cp "$SRC/data/Download.java"           "$OUT/src/com/solarized/firedown/data/"
cp "$SRC/data/TaskEvent.java"          "$OUT/src/com/solarized/firedown/data/"
cp "$SRC/data/DownloadProgress.java"   "$OUT/src/com/solarized/firedown/data/"
cp "$SRC/manager/DownloadProgressGroup.java" "$OUT/src/com/solarized/firedown/manager/"
cp "$SRC/utils/DebugLog.java"          "$OUT/src/com/solarized/firedown/utils/"
javac -nowarn -d "$OUT/classes" -cp "$HERE/stub" \
      $(find "$HERE/stub" "$OUT/src" "$HERE/src" -name '*.java')
MODE="${1:-suite}"
if [ "$MODE" = "stress" ]; then
  shift
  # sh scripts/engine-harness/run.sh stress [seconds] [seed]
  java -cp "$OUT/classes" com.solarized.firedown.harness.EngineStress "$@"
else
  java -cp "$OUT/classes" com.solarized.firedown.harness.EngineHarness
  # Section 17: a STALE intent (Finish / Restart from a row copy read before
  # a delete or a finish) must not bring a deleted row back or rewrite a
  # finished one (DownloadEngineStressTest "deleted row still present").
  java -cp "$OUT/classes" com.solarized.firedown.harness.StaleIntentRepro
fi
