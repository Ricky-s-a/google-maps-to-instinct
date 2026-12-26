#!/bin/bash
# Release builds must not contain the debug mock injection seam
# (issue #100): no extra keys, no file sender, no mock status
# text.  The seam lives in the debug source set; the release
# source set has a stub that never injects.  This scan is the
# static proof, run in CI after assembleRelease.
set -eu
APK="${1:-android/app/build/outputs/apk/release/app-release-unsigned.apk}"
if [ ! -f "$APK" ]; then
    echo "error: release APK not found: $APK" >&2
    exit 1
fi
python3 - "$APK" <<'PYEOF'
import sys
import zipfile

apk = sys.argv[1]
needles = [
    b"com.ricky.mapsinstinct.mock.",
    b"FileRouteSender",
    b"mock file",
    b"route-payload-chunks",
]
found = []
with zipfile.ZipFile(apk) as archive:
    dex_names = [n for n in archive.namelist()
                 if n.startswith("classes") and n.endswith(".dex")]
    if not dex_names:
        print("error: no dex in %s" % apk, file=sys.stderr)
        sys.exit(1)
    for name in dex_names:
        data = archive.read(name)
        for needle in needles:
            if needle in data:
                found.append((name, needle.decode()))
if found:
    for name, needle in found:
        print("error: %r found in %s of %s" % (needle, name, apk),
              file=sys.stderr)
    sys.exit(1)
print("release dex clean of mock seam: %s (%s)"
      % (apk, ", ".join(dex_names)))
PYEOF
