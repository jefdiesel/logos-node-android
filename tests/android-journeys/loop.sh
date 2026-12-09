#!/bin/bash
# One round of the fix loop, from the MacBook: build the debug APK from this checkout's last commit, install it on
# the emulator on the Mac mini, run every journey, write the report.
#
#   tests/android-journeys/loop.sh round-1                 # build, install, run all, report
#   SKIP_BUILD=1 tests/android-journeys/loop.sh round-1b   # run all on the APK already installed
#
# Report: /Volumes/Bitcoin/logos-build/journeys/<round>/REPORT.md (and report.json, shots/, logs/).
# The emulator must be up (see /Volumes/exos162/logos/dev/emu/README.md on the Mini); this script never starts or
# stops it and never touches the real phones on the same adb server.
set -euo pipefail
ROUND=${1:?usage: loop.sh <round name, e.g. round-1>}
REPO=$(git -C "$(dirname "$0")" rev-parse --show-toplevel)
B=/Volumes/Bitcoin/logos-build
APKDIR=$B/debug-out
OUT=$B/journeys/$ROUND
HOST=${JOURNEY_HOST:-minim4}
EMU=/Volumes/exos162/logos/dev/emu
[ -d "$B" ] || { echo "loop.sh: /Volumes/Bitcoin is not mounted: nothing goes on the internal disk" >&2; exit 3; }
[ -e "$OUT" ] && { echo "loop.sh: $OUT exists already; pick a new round name" >&2; exit 2; }
cd "$REPO"

if [ -z "${SKIP_BUILD:-}" ]; then
  # 1. build (the commit as committed: uncommitted changes are not in it)
  ANDROID_HOME=$B/android-sdk ~/logos/laptop-build.sh scripts/build-debug.sh "$APKDIR"
  # 2. install on the emulator (only emulator-5554)
  scp "$APKDIR/logos-node-debug.apk" "$HOST:$EMU/apk/logos-node-debug.apk"
  ssh "$HOST" "source $EMU/env.sh >/dev/null 2>&1; adb -s emulator-5554 install -r $EMU/apk/logos-node-debug.apk"
fi

# 3. run every journey and write the report; exit with run.mjs's code (0 all pass or blocked, 1 a step failed, 3 the runner stopped)
set +e
node tests/android-journeys/run.mjs --journey all --round "$ROUND" --apk-info "$APKDIR/logos-node-debug.txt" --out "$OUT"
code=$?
set -e
echo "loop.sh: $OUT/REPORT.md (run.mjs exit $code)"
exit "$code"
