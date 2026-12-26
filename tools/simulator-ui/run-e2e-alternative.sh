#!/bin/bash
# E2E substitute (issue #100): Android-generated payload ->
# watch simulator, without a phone, watch, API key or account.
#
# 1. Robolectric mock-injection tests drive the real
#    MainActivity (share intent -> picker -> recorded
#    Routes/Overpass -> payload) and write the chunk files to
#    android/app/build/e2e-fixture/.
# 2. The simulator UI harness replays those exact chunks into
#    the Connect IQ simulator through RouteReceiver -- route
#    transfer first, then its protocol v5 road-underlay
#    follow-up (issue #65), whose merge on the watch is
#    asserted -- including a consecutive second share
#    replacing the first route, and asserts on screenshots.
#
# The direct TETHERED transport (Android emulator -> watch
# simulator over adb forward tcp:7381) needs a PC emulator with
# KVM access; see docs/android-simulator-tests.md.  This script
# is the file hand-off equivalent that works without it.
set -eu
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
cd "$REPO_ROOT"

if [ -z "${JAVA_HOME:-}" ] && [ -d "$HOME/opt/jdk17" ]; then
    export JAVA_HOME="$HOME/opt/jdk17"
fi
if [ -z "${ANDROID_HOME:-}" ] && [ -d "$HOME/opt/android-sdk" ]; then
    export ANDROID_HOME="$HOME/opt/android-sdk"
fi
export DEVELOPER_KEY="${DEVELOPER_KEY:-$HOME/git/google-maps-to-instinct/watch/developer_key.der}"

cd android
./gradlew --no-daemon --max-workers=2 testDebugUnitTest \
    --tests "*MockInjectionRobolectricTest"
cd "$REPO_ROOT"

FIXTURE="android/app/build/e2e-fixture"
test -s "$FIXTURE/route-payload-chunks.jsonl"
test -s "$FIXTURE/route-payload-chunks-2.jsonl"

exec "$SCRIPT_DIR/run-simulator-ui-tests.sh" \
    --chunks-file "$FIXTURE/route-payload-chunks.jsonl" \
    --chunks-file-2 "$FIXTURE/route-payload-chunks-2.jsonl" \
    "$@"
