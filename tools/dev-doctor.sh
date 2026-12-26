#!/bin/bash
# Diagnose the development environment without printing secret values.
# Usage: tools/dev-doctor.sh
# Exit code: 0 = everything needed for a full build is present,
#            1 = something is missing (see [NG] lines).
set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
fail=0
ok()   { printf '[OK] %s\n' "$1"; }
ng()   { printf '[NG] %s\n' "$1"; fail=1; }
warn() { printf '[--] %s\n' "$1"; }

echo "== repository =="
if git -C "$ROOT" rev-parse --short HEAD >/dev/null 2>&1; then
  ok "git checkout at $(git -C "$ROOT" rev-parse --short HEAD)"
else
  ng "not a git checkout: $ROOT"
fi

echo "== Android =="
if command -v java >/dev/null 2>&1; then
  ok "java: $(java -version 2>&1 | head -1)"
elif [ -x "$HOME/opt/jdk17/bin/java" ]; then
  ok "java: $HOME/opt/jdk17 (not on PATH; export JAVA_HOME)"
else
  ng "JDK 17 not found (PATH or ~/opt/jdk17)"
fi
if [ -x "$ROOT/android/gradlew" ]; then
  ok "Gradle Wrapper present"
else
  ng "android/gradlew missing"
fi
if [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME" ]; then
  ok "ANDROID_HOME=$ANDROID_HOME"
elif [ -d "$HOME/opt/android-sdk" ]; then
  ok "Android SDK at ~/opt/android-sdk (set ANDROID_HOME)"
else
  warn "Android SDK not found; CI can still build, local APK cannot"
fi
if [ -f "$ROOT/android/secrets.properties" ]; then
  if grep -q '^GOOGLE_ROUTES_API_KEY=.\+' "$ROOT/android/secrets.properties"; then
    ok "android/secrets.properties present with a key (value not shown)"
  else
    warn "android/secrets.properties present but key empty; routing will fail"
  fi
else
  warn "android/secrets.properties absent; APK builds but routing fails"
fi

echo "== Watch (Connect IQ) =="
if command -v monkeyc >/dev/null 2>&1; then
  ok "monkeyc on PATH"
elif [ -x "$HOME/opt/connectiq-sdk/bin/monkeyc" ]; then
  ok "Connect IQ SDK at ~/opt/connectiq-sdk"
else
  ng "Connect IQ SDK not found (PATH or ~/opt/connectiq-sdk)"
fi
if [ -d "$HOME/.Garmin/ConnectIQ/Devices/instinct2x" ]; then
  ok "instinct2x device definition present"
else
  ng "instinct2x device definition missing under ~/.Garmin/ConnectIQ/Devices (SDK Manager, Garmin login)"
fi
if [ -f "$ROOT/watch/developer_key.der" ]; then
  ok "watch signing key present (contents not shown)"
else
  ng "watch/developer_key.der missing; generate per watch/README.md and back it up"
fi
if command -v Xvfb >/dev/null 2>&1 || [ -x "$HOME/opt/xvfb-debs/root/usr/bin/Xvfb" ]; then
  ok "Xvfb available for headless simulator tests"
else
  warn "Xvfb not found; headless watch tests cannot run"
fi

echo "== tools =="
for t in git gh python3 shellcheck; do
  if command -v "$t" >/dev/null 2>&1; then ok "$t"; else warn "$t not found"; fi
done

if [ "$fail" -eq 0 ]; then
  echo "RESULT: ready for a full build"
else
  echo "RESULT: missing pieces above; see docs/dev-environment.md"
fi
exit "$fail"
