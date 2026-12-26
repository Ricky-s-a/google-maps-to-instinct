#!/usr/bin/env bash
# Android emulator for instrumented tests and share-intent checks
# (issue #43). See docs/android-simulator-tests.md for the full
# picture, including the one-time KVM permission step.
#
# Everything lives under the home directory: a dedicated SDK root
# (default ~/opt/android-emulator-sdk) so the build SDK is left
# alone, and an AVD named gmi-api35. No Google account is used;
# the google_apis system image needs no sign-in.
#
# Resource use is capped (2 cores / 2 GiB guest RAM by default,
# plus a systemd user scope when available) and `test` always
# stops the emulator it started.
set -euo pipefail

SDK_ROOT="${ANDROID_EMULATOR_SDK:-$HOME/opt/android-emulator-sdk}"
BOOTSTRAP_SDK="${ANDROID_HOME:-$HOME/opt/android-sdk}"
AVD_NAME="${GMI_AVD_NAME:-gmi-api35}"
PORT="${GMI_EMULATOR_PORT:-5556}"
CORES="${GMI_EMULATOR_CORES:-2}"
MEMORY_MB="${GMI_EMULATOR_MEMORY_MB:-2048}"
SYSTEM_IMAGE="system-images;android-35;google_apis;x86_64"
PID_FILE="/tmp/gmi-emulator-${PORT}.pid"
LOG_FILE="/tmp/gmi-emulator-${PORT}.log"
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

export ANDROID_HOME="$SDK_ROOT"
export ANDROID_SDK_ROOT="$SDK_ROOT"
# Pin the AVD location so avdmanager and the emulator always
# agree on where the AVD lives.
export ANDROID_AVD_HOME="${ANDROID_AVD_HOME:-$HOME/.android/avd}"
if [ -z "${JAVA_HOME:-}" ] && [ -d "$HOME/opt/jdk17" ]; then
    export JAVA_HOME="$HOME/opt/jdk17"
    PATH="$JAVA_HOME/bin:$PATH"
fi

emulator_bin() { echo "$SDK_ROOT/emulator/emulator"; }
adb_bin() { echo "$SDK_ROOT/platform-tools/adb"; }
sdkmanager_bin() {
    if [ -x "$SDK_ROOT/cmdline-tools/latest/bin/sdkmanager" ]; then
        echo "$SDK_ROOT/cmdline-tools/latest/bin/sdkmanager"
    else
        echo "$BOOTSTRAP_SDK/cmdline-tools/latest/bin/sdkmanager"
    fi
}
avdmanager_bin() { echo "$SDK_ROOT/cmdline-tools/latest/bin/avdmanager"; }

require_kvm() {
    if [ -r /dev/kvm ] && [ -w /dev/kvm ]; then
        return 0
    fi
    cat >&2 <<'EOF'
/dev/kvm is not readable/writable by this user, and x86_64
emulation requires hardware acceleration (software TCG does not
finish booting in a useful time on this PC).

One-time fix, run by the PC owner (temporary, gone after reboot):
  sudo setfacl -m u:muse:rw /dev/kvm
Undo:
  sudo setfacl -x u:muse /dev/kvm
If that works and should survive reboots, add a udev rule instead
(see docs/android-simulator-tests.md).

Set GMI_ALLOW_TCG=1 to force software emulation anyway.
EOF
    [ "${GMI_ALLOW_TCG:-0}" = "1" ]
}

cmd_setup() {
    mkdir -p "$SDK_ROOT" "$ANDROID_AVD_HOME"
    yes | "$(sdkmanager_bin)" --sdk_root="$SDK_ROOT" --licenses >/dev/null
    "$(sdkmanager_bin)" --sdk_root="$SDK_ROOT" \
        "cmdline-tools;latest" \
        "emulator" \
        "platform-tools" \
        "$SYSTEM_IMAGE"
    echo no | "$(avdmanager_bin)" create avd \
        -n "$AVD_NAME" \
        -k "$SYSTEM_IMAGE" \
        --device "pixel_6" \
        --path "$ANDROID_AVD_HOME/$AVD_NAME.avd" \
        --force
    "$(emulator_bin)" -list-avds | grep -qx "$AVD_NAME"
    "$(emulator_bin)" -version | head -n 1
    echo "AVD $AVD_NAME ready in $SDK_ROOT"
}

cmd_accel_check() {
    "$(emulator_bin)" -accel-check
}

emulator_running() {
    [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null
}

cmd_start() {
    if emulator_running; then
        echo "emulator already running (pid $(cat "$PID_FILE"), port $PORT)"
        return 0
    fi
    require_kvm
    local accel_args=(-accel on)
    if [ "${GMI_ALLOW_TCG:-0}" = "1" ]; then
        export ANDROID_I_WANT_MY_TCG=yes
        accel_args=(-accel off)
    fi
    local emu_args=(
        -avd "$AVD_NAME"
        -no-window -no-audio -no-boot-anim -no-metrics
        "${accel_args[@]}"
        -cores "$CORES" -memory "$MEMORY_MB"
        -gpu swiftshader_indirect
        -port "$PORT"
        -no-snapshot
    )
    # Cap host resources as well as guest size when systemd user
    # scopes are available; fall back to a plain nice'd process.
    if command -v systemd-run >/dev/null 2>&1 &&
        systemd-run --user --scope --quiet true 2>/dev/null; then
        systemd-run --user --scope --quiet \
            -p "CPUQuota=$((CORES * 100))%" \
            -p "MemoryMax=$((MEMORY_MB + 1024))M" \
            -p "TasksMax=512" \
            nice -n 5 "$(emulator_bin)" "${emu_args[@]}" \
            >"$LOG_FILE" 2>&1 &
    else
        nice -n 5 "$(emulator_bin)" "${emu_args[@]}" >"$LOG_FILE" 2>&1 &
    fi
    echo $! >"$PID_FILE"
    echo "emulator starting (pid $(cat "$PID_FILE"), port $PORT, log $LOG_FILE)"
    cmd_wait
}

cmd_wait() {
    local timeout_seconds="${1:-300}"
    local started
    started="$(date +%s)"
    if ! timeout 120 "$(adb_bin)" wait-for-device; then
        echo "emulator did not appear on adb within 120s" >&2
        tail -n 30 "$LOG_FILE" >&2 || true
        return 1
    fi
    while true; do
        local booted
        booted="$("$(adb_bin)" -s "emulator-$PORT" shell \
            getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)"
        if [ "$booted" = "1" ]; then
            echo "boot completed in $(( $(date +%s) - started ))s"
            return 0
        fi
        if [ $(( $(date +%s) - started )) -ge "$timeout_seconds" ]; then
            echo "emulator did not finish booting in ${timeout_seconds}s" >&2
            tail -n 30 "$LOG_FILE" >&2 || true
            return 1
        fi
        sleep 5
    done
}

cmd_stop() {
    "$(adb_bin)" -s "emulator-$PORT" emu kill >/dev/null 2>&1 || true
    if [ -f "$PID_FILE" ]; then
        local pid
        pid="$(cat "$PID_FILE")"
        for _ in $(seq 1 20); do
            kill -0 "$pid" 2>/dev/null || break
            sleep 1
        done
        kill "$pid" >/dev/null 2>&1 || true
        rm -f "$PID_FILE"
    fi
    echo "emulator stopped"
}

cmd_status() {
    if emulator_running; then
        echo "running pid=$(cat "$PID_FILE") port=$PORT"
        "$(adb_bin)" -s "emulator-$PORT" shell getprop sys.boot_completed \
            2>/dev/null | tr -d '\r' || true
    else
        echo "not running"
    fi
    ls -l /dev/kvm || true
}

cmd_test() {
    local started_here=0
    if ! emulator_running; then
        cmd_start
        started_here=1
    fi
    # Always stop an emulator this command started, pass or fail.
    if [ "$started_here" = "1" ]; then
        trap cmd_stop EXIT
    fi
    "$(adb_bin)" -s "emulator-$PORT" shell settings put global \
        window_animation_scale 0
    "$(adb_bin)" -s "emulator-$PORT" shell settings put global \
        transition_animation_scale 0
    "$(adb_bin)" -s "emulator-$PORT" shell settings put global \
        animator_duration_scale 0
    # Install and instrument manually: connectedDebugAndroidTest
    # uninstalls the app afterwards, deleting the screenshot and
    # payload files the tests wrote before they can be pulled.
    (cd "$REPO_ROOT/android" &&
        ./gradlew --no-daemon --max-workers=2 \
            assembleDebug assembleDebugAndroidTest)
    "$(adb_bin)" -s "emulator-$PORT" install -r \
        "$REPO_ROOT/android/app/build/outputs/apk/debug/app-debug.apk"
    "$(adb_bin)" -s "emulator-$PORT" install -r \
        "$REPO_ROOT/android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
    local out_dir="${GMI_EMULATOR_ARTIFACTS:-/tmp/gmi-emulator-artifacts}"
    mkdir -p "$out_dir"
    # am instrument exits 0 even on test failure; parse its summary.
    "$(adb_bin)" -s "emulator-$PORT" shell am instrument -w -r \
        com.ricky.mapsinstinct.test/androidx.test.runner.AndroidJUnitRunner \
        | tee "$out_dir/instrument.log"
    grep -q "^OK (" "$out_dir/instrument.log"
    "$(adb_bin)" -s "emulator-$PORT" pull \
        /sdcard/Android/data/com.ricky.mapsinstinct/files/screenshots \
        "$out_dir/"
    "$(adb_bin)" -s "emulator-$PORT" pull \
        /sdcard/Android/data/com.ricky.mapsinstinct/files/payload \
        "$out_dir/"
    echo "artifacts in $out_dir"
}

cmd_share() {
    # adb equivalent of sharing a place from Google Maps.
    local text="${1:-Tokyo Station https://www.google.com/maps/place/Tokyo/@35.68,139.76,17z/data=!3d35.681236!4d139.767125}"
    "$(adb_bin)" -s "emulator-$PORT" shell pm grant \
        com.ricky.mapsinstinct android.permission.ACCESS_FINE_LOCATION || true
    "$(adb_bin)" -s "emulator-$PORT" shell pm grant \
        com.ricky.mapsinstinct android.permission.ACCESS_COARSE_LOCATION || true
    # adb joins shell arguments with spaces, so the extra value
    # must be single-quoted for the device shell or a value with
    # spaces is split apart there.
    local quoted_text="'${text//\'/\'\\\'\'}'"
    "$(adb_bin)" -s "emulator-$PORT" shell am start \
        -a android.intent.action.SEND \
        -t text/plain \
        --es android.intent.extra.TEXT "$quoted_text" \
        -n com.ricky.mapsinstinct/.MainActivity
}

cmd_screenshot() {
    local out_file="${1:-/tmp/gmi-emulator-screenshot.png}"
    "$(adb_bin)" -s "emulator-$PORT" exec-out screencap -p >"$out_file"
    echo "$out_file"
}

cmd_docker() {
    # Optional rootless-Docker form. Google's hosted images only
    # cover old API levels (30-google-x64), so this requires a
    # locally built or otherwise pinned image via EMULATOR_IMAGE,
    # ideally digest-pinned (name@sha256:...). The host-SDK form
    # above is the default because it tracks API 35 directly.
    : "${EMULATOR_IMAGE:?set EMULATOR_IMAGE to a digest-pinned emulator image}"
    require_kvm
    docker run --rm -d \
        --name gmi-android-emulator \
        --device=/dev/kvm \
        --cap-drop=ALL \
        --security-opt=no-new-privileges \
        --read-only \
        --tmpfs /tmp:rw,noexec,nosuid,size=512m \
        --cpus="$CORES" \
        --memory="$((MEMORY_MB + 1024))m" \
        --pids-limit=512 \
        --publish "127.0.0.1:${PORT}:5555/tcp" \
        "$EMULATOR_IMAGE"
    echo "container started; adb connect 127.0.0.1:$PORT"
    echo "stop with: docker stop gmi-android-emulator"
}

usage() {
    cat <<'EOF'
Usage: tools/android-emulator.sh <command>

  setup        Install emulator + API 35 google_apis image and create the AVD
  accel-check  Report KVM acceleration status
  start        Start the emulator (resource-capped) and wait for boot
  wait [sec]   Wait for sys.boot_completed
  test         Run connectedDebugAndroidTest, pull artifacts, stop if started here
  share [text] Send an ACTION_SEND share intent via adb
  screenshot [file]
  status
  stop
  docker       Optional rootless-Docker form (needs EMULATOR_IMAGE, digest-pinned)
EOF
}

case "${1:-}" in
    setup) cmd_setup ;;
    accel-check) cmd_accel_check ;;
    start) cmd_start ;;
    wait) shift; cmd_wait "$@" ;;
    test) cmd_test ;;
    share) shift; cmd_share "$@" ;;
    screenshot) shift; cmd_screenshot "$@" ;;
    status) cmd_status ;;
    stop) cmd_stop ;;
    docker) cmd_docker ;;
    *) usage; exit 2 ;;
esac
