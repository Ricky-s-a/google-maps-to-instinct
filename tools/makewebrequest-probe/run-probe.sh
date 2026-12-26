#!/bin/bash
# Issue #117 probe runner: build -> Xvfb -> simulator -> monkeydo -> PROBE lines.
# Env: CIQ_SDK_BIN, DEVELOPER_KEY, DEVICE (default instinct2x), TIMEOUT_S (default 240)
set -u
cd "$(dirname "$0")" || exit 1
DEVICE="${DEVICE:-instinct2x}"
CIQ_SDK_BIN="${CIQ_SDK_BIN:-$HOME/opt/connectiq-sdk/bin}"
DEVELOPER_KEY="${DEVELOPER_KEY:-$(pwd)/../../watch/developer_key.der}"
TIMEOUT_S="${TIMEOUT_S:-240}"
XVFB_BIN="$(command -v Xvfb || echo "$HOME/opt/xvfb-debs/root/usr/bin/Xvfb")"
[ -n "${JAVA_HOME:-}" ] || { [ -x "$HOME/opt/jdk17/bin/java" ] && JAVA_HOME="$HOME/opt/jdk17" && PATH="$JAVA_HOME/bin:$PATH" && export PATH; }
[ -d "$HOME/opt/ciq-compat-libs" ] && LD_LIBRARY_PATH="$HOME/opt/ciq-compat-libs${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" && export LD_LIBRARY_PATH
mkdir -p bin
echo "== monkeyc probe build ($DEVICE) =="
"$CIQ_SDK_BIN/monkeyc" -f monkey.jungle -d "$DEVICE" -o bin/probe.prg -y "$DEVELOPER_KEY" -w -l 2 || exit 1
DISPLAY_NUM=99
while [ -e "/tmp/.X$DISPLAY_NUM-lock" ] || [ -S "/tmp/.X11-unix/X$DISPLAY_NUM" ]; do DISPLAY_NUM=$((DISPLAY_NUM+1)); done
"$XVFB_BIN" ":$DISPLAY_NUM" -screen 0 1024x768x24 >/dev/null 2>&1 &
XVFB_PID=$!
export DISPLAY=":$DISPLAY_NUM"
sleep 1
"$CIQ_SDK_BIN/connectiq" >/dev/null 2>&1 &
SIM_PID=$!
cleanup() { kill "$SIM_PID" "$XVFB_PID" 2>/dev/null; wait 2>/dev/null; }
trap cleanup EXIT INT TERM
echo "== simulator on $DISPLAY, monkeydo (timeout ${TIMEOUT_S}s) =="
# monkeydo may need retries while the simulator comes up; the probe app
# prints PROBE|ALL_DONE when finished, then we stop monkeydo.
OUT="$(mktemp)"
for try in 1 2 3 4 5; do
  timeout "$TIMEOUT_S" "$CIQ_SDK_BIN/monkeydo" bin/probe.prg "$DEVICE" >"$OUT" 2>&1 &
  MD_PID=$!
  waited=0
  while kill -0 "$MD_PID" 2>/dev/null; do
    if grep -q 'PROBE|ALL_DONE' "$OUT"; then kill "$MD_PID" 2>/dev/null; break; fi
    sleep 2; waited=$((waited+2))
    [ "$waited" -gt "$TIMEOUT_S" ] && break
  done
  wait "$MD_PID" 2>/dev/null
  if grep -q 'PROBE|' "$OUT"; then break; fi
  echo "attempt $try: no PROBE output yet, retrying..."
  sleep 3
done
cat "$OUT"
if grep -q 'PROBE|ALL_DONE' "$OUT"; then echo "RESULT: PROBE COMPLETE"; exit 0; fi
echo "RESULT: PROBE INCOMPLETE" >&2; exit 1
