#!/bin/sh
# Drives the REAL P2P share LAN plumbing on a plain JVM:
#   - P2pHttp (the request-head parser both tiny servers share): the exact
#     CRLFCRLF stop (a body right behind the head arrives byte-exact — the
#     stray-\n bug that once corrupted deflate codes), query/header parse,
#     the head cap, Content-Length edge cases.
#   - P2pLanServer (the sender's /answer): token gate
#     (403), method/route gate (404),
#     body cap (400), handler verdicts (204 vs 409), the declined body.
#     Plus the connection deadline (a trickling client is cut, not served
#     forever), the bounded worker pool (others served meanwhile; one past
#     the pool dropped at once), the exact-bytes token compare, and one
#     winner among simultaneous answers.
#   - RelayCredsPolicy: a cached TURN credential is reused only with enough
#     life for the offer window + a transfer, and the still-valid fallback;
#     the network gate (no network / captive portal skip, "no internet"
#     still tries).
#   - P2pFileNames: a received file's name, bounded and correct without an
#     extension (the old loop spun forever on the shared disk executor).
#     The in-progress partial is a hidden .<name>.part (a visible one was
#     opened mid-transfer and stalled).
#   - P2pSessionPolicy: attach / start / busy when a share screen opens.
#   - P2pCountdown: the minutes an offer stays open, rounded up, repainted
#     exactly when the number changes.
#   Planted bugs must each fail (MUTANTS=0 skips).
#
#   sh scripts/p2p-harness/run.sh
#
# Real classes are COPIED from app/src at run time — never re-implemented.
# android.util.Log / BuildConfig / the annotations are stubs. Needs a JDK.
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT
mkdir -p "$OUT/src/com/solarized/firedown/p2pshare"
for f in P2pHttp P2pLanServer RelayCredsPolicy P2pFileNames P2pSessionPolicy P2pCountdown; do
  cp "$ROOT/app/src/main/java/com/solarized/firedown/p2pshare/$f.java" "$OUT/src/com/solarized/firedown/p2pshare/"
done
javac -nowarn -d "$OUT/classes" -cp "$HERE/stub" \
      $(find "$HERE/stub" "$OUT/src" "$HERE/src" -name '*.java')
java -cp "$OUT/classes" com.solarized.firedown.p2pshare.P2pHarness

# Mutants: each planted bug must fail the harness (MUTANTS=0 skips). The
# fourth argument names the class.
if [ "${MUTANTS:-1}" != "0" ]; then
  run_mutant() {
    name=$1; from=$2; to=$3; cls=$4
    SRC="$ROOT/app/src/main/java/com/solarized/firedown/p2pshare/$cls.java"
    M=$(mktemp -d)
    cp -r "$OUT/src" "$M/src"
    python3 - "$SRC" "$M/src/com/solarized/firedown/p2pshare/$cls.java" "$from" "$to" <<'PY'
import sys
s = open(sys.argv[1]).read()
if sys.argv[3] not in s:
    sys.exit("mutant pattern not found: " + sys.argv[3])
open(sys.argv[2], "w").write(s.replace(sys.argv[3], sys.argv[4], 1))
PY
    javac -nowarn -d "$M/classes" -cp "$HERE/stub" $(find "$HERE/stub" "$M/src" "$HERE/src" -name '*.java')
    if java -cp "$M/classes" com.solarized.firedown.p2pshare.P2pHarness > "$M/log" 2>&1; then
      echo "MUTANT SURVIVED: $name"; rm -rf "$M"; exit 1
    fi
    echo "mutant killed: $name ($(grep -c '^FAIL' "$M/log") checks)"
    rm -rf "$M"
  }
  run_mutant "countdown rounds down" "(expiresAt - now + MINUTE_MS - 1) / MINUTE_MS" "(expiresAt - now) / MINUTE_MS" P2pCountdown
  run_mutant "countdown reaches 0" "Math.max(1, " "Math.max(0, -1 + " P2pCountdown
  run_mutant "tick a minute apart whatever is left" "rest == 0 ? 1 : rest" "MINUTE_MS" P2pCountdown
  run_mutant "any token answers" "if (!tokenMatches(" "if (false && !tokenMatches(" P2pLanServer
  run_mutant "partial in plain sight" '"." + name + PART_SUFFIX' 'name + PART_SUFFIX' P2pFileNames
  run_mutant "partial name over 255 bytes" 'while (utf8Length(name) > budget)' 'while (utf8Length(name) > budget + 64)' P2pFileNames
  run_mutant "partial cut mid-character" 'name.offsetByCodePoints(name.length(), -1)' 'name.length() - 1' P2pFileNames
fi
