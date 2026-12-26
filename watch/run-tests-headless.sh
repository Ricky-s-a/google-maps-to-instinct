#!/bin/bash
# Run the watch Run No Evil unit tests headlessly:
#   monkeyc test build -> Xvfb -> Connect IQ simulator -> monkeydo -> verdict
#
# Usage:
#   watch/run-tests-headless.sh
#
# Environment overrides:
#   CIQ_SDK_BIN     Directory containing monkeyc/monkeydo/connectiq.
#                   Default: found on PATH, else $HOME/opt/connectiq-sdk/bin
#   DEVICE          Device id to simulate. Default: instinct2x
#   DEVELOPER_KEY   Signing key (.der). Default: watch/developer_key.der
#   XVFB_BIN        Xvfb executable. Default: found on PATH, else
#                   $HOME/opt/xvfb-debs/root/usr/bin/Xvfb (user-space install)
#   CIQ_COMPAT_LIBS Directory with legacy WebKit2GTK libraries the Linux
#                   simulator links against. Prepended to LD_LIBRARY_PATH
#                   when it exists. Default: $HOME/opt/ciq-compat-libs
#                   Set to an empty string to disable.
#   DISPLAY_NUM     X display number for Xvfb. Default: 99 (retries upward)
#   JAVA_HOME       JDK home. Default: java on PATH, else $HOME/opt/jdk17
#   MONKEYDO_RETRIES  monkeydo connection attempts. Default: 15
#
# Prerequisites: Connect IQ SDK, the device definition and simulator fonts
# under ~/.Garmin/ConnectIQ (downloaded via SDK Manager, Garmin login
# required), a developer signing key, and Xvfb. No Docker, no sudo.
#
# Note: monkeydo exits non-zero even when every test passes, so the verdict
# comes from the PASSED/FAILED marker in its output, not the exit code.
# What this cannot verify (real-device E2E still required): BLE transfer
# and ACKs, compass behaviour, vibration, FIT save -> Garmin Connect sync,
# real heart-rate readings.

set -u

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$SCRIPT_DIR" || exit 1

DEVICE="${DEVICE:-instinct2x}"
DEVELOPER_KEY="${DEVELOPER_KEY:-$SCRIPT_DIR/developer_key.der}"
DISPLAY_NUM="${DISPLAY_NUM:-99}"
MONKEYDO_RETRIES="${MONKEYDO_RETRIES:-15}"
CIQ_COMPAT_LIBS="${CIQ_COMPAT_LIBS-$HOME/opt/ciq-compat-libs}"

# --- locate tools -----------------------------------------------------------
if [ -z "${CIQ_SDK_BIN:-}" ]; then
  if command -v monkeyc >/dev/null 2>&1; then
    CIQ_SDK_BIN="$(dirname "$(command -v monkeyc)")"
  elif [ -x "$HOME/opt/connectiq-sdk/bin/monkeyc" ]; then
    CIQ_SDK_BIN="$HOME/opt/connectiq-sdk/bin"
  else
    echo "error: monkeyc not found. Set CIQ_SDK_BIN to the SDK bin directory." >&2
    exit 1
  fi
fi

if [ -z "${XVFB_BIN:-}" ]; then
  if command -v Xvfb >/dev/null 2>&1; then
    XVFB_BIN="$(command -v Xvfb)"
  elif [ -x "$HOME/opt/xvfb-debs/root/usr/bin/Xvfb" ]; then
    XVFB_BIN="$HOME/opt/xvfb-debs/root/usr/bin/Xvfb"
  else
    echo "error: Xvfb not found. Install xvfb or set XVFB_BIN." >&2
    exit 1
  fi
fi

if ! command -v java >/dev/null 2>&1; then
  if [ -z "${JAVA_HOME:-}" ] && [ -x "$HOME/opt/jdk17/bin/java" ]; then
    JAVA_HOME="$HOME/opt/jdk17"
  fi
  if [ -n "${JAVA_HOME:-}" ]; then
    PATH="$JAVA_HOME/bin:$PATH"
    export PATH
  fi
fi

if [ ! -f "$DEVELOPER_KEY" ]; then
  echo "error: signing key not found: $DEVELOPER_KEY" >&2
  echo "Generate one (see watch/README.md) or set DEVELOPER_KEY." >&2
  exit 1
fi

if [ -n "$CIQ_COMPAT_LIBS" ] && [ -d "$CIQ_COMPAT_LIBS" ]; then
  LD_LIBRARY_PATH="$CIQ_COMPAT_LIBS${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
  export LD_LIBRARY_PATH
fi

# --- build the test prg -----------------------------------------------------
mkdir -p bin
echo "== monkeyc test build ($DEVICE) =="
if ! "$CIQ_SDK_BIN/monkeyc" -f monkey.jungle -d "$DEVICE" \
      -o bin/route-test.prg -y "$DEVELOPER_KEY" -w -l 2 -O 2 -t; then
  echo "error: monkeyc test build failed" >&2
  exit 1
fi

# --- start Xvfb and the simulator -------------------------------------------
XVFB_PID=""
SIM_PID=""
# Invoked indirectly through the EXIT/INT/TERM trap below.
# shellcheck disable=SC2317
cleanup() {
  [ -n "$SIM_PID" ] && kill "$SIM_PID" 2>/dev/null
  [ -n "$XVFB_PID" ] && kill "$XVFB_PID" 2>/dev/null
  wait 2>/dev/null
}
trap cleanup EXIT INT TERM

display_taken() {
  [ -e "/tmp/.X$1-lock" ] || [ -S "/tmp/.X11-unix/X$1" ]
}

attempt=0
while [ "$attempt" -lt 10 ]; do
  if display_taken "$DISPLAY_NUM"; then
    DISPLAY_NUM=$((DISPLAY_NUM + 1))
    attempt=$((attempt + 1))
    continue
  fi
  "$XVFB_BIN" ":$DISPLAY_NUM" -screen 0 1024x768x24 >/dev/null 2>&1 &
  XVFB_PID=$!
  sleep 1
  if kill -0 "$XVFB_PID" 2>/dev/null; then
    break
  fi
  XVFB_PID=""
  DISPLAY_NUM=$((DISPLAY_NUM + 1))
  attempt=$((attempt + 1))
done

if [ -z "$XVFB_PID" ]; then
  echo "error: could not start Xvfb" >&2
  exit 1
fi
export DISPLAY=":$DISPLAY_NUM"
echo "== Xvfb on $DISPLAY, starting simulator =="

"$CIQ_SDK_BIN/connectiq" >/dev/null 2>&1 &
SIM_PID=$!

# --- run the tests, retrying while the simulator comes up -------------------
echo "== monkeydo (up to $MONKEYDO_RETRIES attempts) =="
output=""
try=1
while [ "$try" -le "$MONKEYDO_RETRIES" ]; do
  output="$("$CIQ_SDK_BIN/monkeydo" bin/route-test.prg "$DEVICE" -t 2>&1)"
  if printf '%s\n' "$output" | grep -qE 'PASSED|FAILED'; then
    break
  fi
  echo "attempt $try: simulator not ready yet, retrying..."
  sleep 3
  try=$((try + 1))
done

printf '%s\n' "$output"

if printf '%s\n' "$output" | grep -q 'FAILED'; then
  echo "RESULT: FAILED" >&2
  exit 1
fi
if printf '%s\n' "$output" | grep -q 'PASSED'; then
  echo "RESULT: PASSED"
  exit 0
fi
echo "error: no PASSED/FAILED marker after $MONKEYDO_RETRIES attempts" >&2
exit 1
