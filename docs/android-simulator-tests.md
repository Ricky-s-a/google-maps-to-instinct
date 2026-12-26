# Android simulator / emulator tests

How the Android companion is tested without a phone, a Google
account, an API key, Garmin Connect Mobile, or a watch (issue
#43). Three layers, cheapest first:

| Layer | Where | Runs | Covers |
|---|---|---|---|
| JVM unit tests | `android/app/src/test` (plain JUnit) | every CI run, PC | parsers, payload, sequencing, recorded-response pipeline |
| Robolectric | `MainActivityRobolectricTest` | every CI run, PC | share-intent UI path on the JVM: permission states, picker, cancel, recreate, rotation config change, consecutive shares (`onNewIntent`), rendered picker screenshot PNG |
| Instrumented (Espresso / ActivityScenario) | `android/app/src/androidTest` | CI emulator job; PC emulator when KVM is available | the same UI path in the real Android runtime, UiAutomation screenshot, payload file written on-device |

Since issue #100 the activity itself can be driven past the
picker in debug builds: a mock injection seam (debug source
set only; the release source set stubs it out and CI scans the
release dex for mock strings) accepts recorded Routes/Overpass
responses, an injected origin and a transport switch via intent
extras. `MockInjectionRobolectricTest` and
`MockInjectionInstrumentedTest` run share -> picker -> recorded
pipeline -> chunk file through the real `MainActivity`,
including a consecutive re-share replacing the chunk file. The
parts after the picker are additionally covered without the
activity:

- Routes / Overpass: recorded-format response bodies through the
  real parsers and the real `OverpassRoads` fetch loop with a
  scripted `queryPoster` (`RecordedRoutePipelineTest` on the JVM,
  `RecordedPayloadInstrumentedTest` on the emulator).
- Payload: `RoutePayload.encode` output is verified chunk by
  chunk and written out for watch-side replay (next section).
- Connect IQ send: the existing fake-gateway tests drive the
  real sender state machine (`GarminRouteSenderTest`).
- GPX (A案) generation lives on the unmerged PR #52 branch with
  its own `GpxCourseTest` (9 tests); it is not part of `main`
  and is not duplicated here.

## Payload file: phone -> watch injection point

Both recorded-pipeline tests write the exact chunk messages the
phone would send, one JSON array per chunk in send order:

- JVM: `android/app/build/payload-fixture/route-payload-chunks.jsonl`
  plus `route-payload-summary.txt`
- Emulator: app external files
  `payload/route-payload-chunks.jsonl`, pulled by
  `tools/android-emulator.sh test` and by the CI workflow into
  its artifact.

The watch side replays these arrays into the Connect IQ
simulator to exercise `RouteReceiver` without a phone: each
JSON array is exactly one chunk message in the format
`RouteReceiver.handleMessage` consumes. Since issue #100,
`tools/simulator-ui/run-e2e-alternative.sh` does the whole
hand-off: Robolectric mock-injection tests generate the chunk
files through the real activity, then the simulator UI harness
(`--chunks-file` / `--chunks-file-2`) replays them, including a
consecutive second transfer replacing the first route, with
screenshot assertions.

The debug seam also has a TETHERED transport
(`ConnectIQ.IQConnectType.TETHERED` with
`adb forward tcp:7381 tcp:7381`, simulator Connection menu
started) so an Android emulator can talk to the watch
simulator directly, replacing the file hand-off. That path is
implemented and debug-only, but not yet exercised end to end:
it needs a PC emulator with KVM access (below) or a real
device. CI's emulator cannot reach the PC watch simulator, and
GitHub Actions has no Connect IQ SDK, so CI covers the seam
via Robolectric, the instrumented tests and the release-dex
scan instead.

## CI emulator job

`.github/workflows/android-emulator.yml` runs the instrumented
tests on pull requests touching `android/**` and on manual
dispatch. GitHub-hosted Linux x64 runners expose `/dev/kvm`; the
workflow grants the job user access with GitHub's documented
udev recipe, installs the official `emulator` package and the
`system-images;android-35;google_apis;x86_64` image via
`sdkmanager`, boots headless with SwiftShader (measured
26-33 s to `sys.boot_completed` on the runner), installs the
app and test APKs, and runs the instrumented tests with
`am instrument` — manually rather than via
`connectedDebugAndroidTest`, which uninstalls the app and
deletes the evidence files before they can be pulled.
Screenshots, the payload file, the instrument log and the
emulator log are uploaded as a 7-day artifact. The whole job
takes about 4 minutes.

The `google_apis` image is sufficient: the app needs no Google
account, Play Store, or Play services sign-in, and no Routes API
key is injected. Do not switch to a `google_apis_playstore`
image or sign in with a real account for these tests.

## PC emulator

`tools/android-emulator.sh` is the entry point:

```bash
tools/android-emulator.sh setup        # once: SDK + AVD under ~/opt
tools/android-emulator.sh accel-check
tools/android-emulator.sh test         # boot, instrumented tests, artifacts, stop
tools/android-emulator.sh start        # boot and keep running
tools/android-emulator.sh share        # adb ACTION_SEND share intent
tools/android-emulator.sh screenshot /tmp/shot.png
tools/android-emulator.sh stop
```

It installs into a dedicated SDK root
(`~/opt/android-emulator-sdk`, override with
`ANDROID_EMULATOR_SDK`) so the build SDK in `~/opt/android-sdk`
is untouched, creates AVD `gmi-api35` (Pixel 6 profile, API 35
google_apis x86_64), caps the guest at 2 cores / 2 GiB
(`GMI_EMULATOR_CORES`, `GMI_EMULATOR_MEMORY_MB`) plus a systemd
user scope (`CPUQuota`, `MemoryMax`, `TasksMax`) when available,
and `test` always stops an emulator it started. Gradle runs with
`--max-workers=2`. Keep one emulator at a time on this PC; it
shares 8 threads / 7.5 GiB with everything else.

### KVM permission (one-time, PC owner)

x86_64 emulation requires hardware acceleration. Measured on
the PC on 2026-12-26 with emulator 37.3.10.0 and the API 35
google_apis x86_64 image (revision 9):

- `emulator -accel-check` exits 11: "This user doesn't have
  permissions to use KVM (/dev/kvm)" (`muse` is not in the `kvm`
  group and has no ACL on the device).
- `-accel on` exits immediately with "x86_64 emulation currently
  requires hardware acceleration!".
- `-accel off` is refused unless `ANDROID_I_WANT_MY_TCG=yes`;
  with TCG forced (2 cores, 2 GiB, SwiftShader), `adb` still
  reported `device offline` and `sys.boot_completed` was never
  reached within a 120 s budget. Software emulation is not a
  usable path on this PC.

The smallest fix is a per-user ACL, run once by the PC owner
(not by the agent). It disappears on reboot:

```bash
sudo setfacl -m u:muse:rw /dev/kvm   # grant
sudo setfacl -x u:muse /dev/kvm      # undo
```

If that works and should survive reboots, persist it with a
udev rule instead of adding `muse` to the `kvm` group (the ACL
keeps the grant scoped to the one user):

```bash
# /etc/udev/rules.d/99-kvm-muse.rules
KERNEL=="kvm", RUN+="/usr/bin/setfacl -m u:muse:rw /dev/kvm"
```

then `sudo udevadm control --reload-rules && sudo udevadm trigger --name-match=kvm`.

Honest limit: once `muse` can open `/dev/kvm`, arbitrary VM
launch is possible in principle. The resource caps and the
stop-after-test behaviour in the script are accident prevention
and resource management, not a security boundary against the
`muse` user itself.

After the ACL is granted, `tools/android-emulator.sh test`
should boot in well under a minute and run the same
instrumented suite as CI; record the measured boot time here
when that first happens.

### Optional rootless-Docker form

Google's hosted emulator container images
(`us-docker.pkg.dev/android-emulator-268719/images/...`) only
cover old API levels (newest is `30-google-x64`), so they cannot
test the API 35 target/edge-to-edge behaviour. The host-SDK
form above is therefore the default. For a locally built,
digest-pinned image, `tools/android-emulator.sh docker` runs it
under rootless Docker with `--device=/dev/kvm`,
`--cap-drop=ALL`, `--security-opt=no-new-privileges`,
`--read-only` plus a tmpfs, CPU/memory/pids limits, and adb
published on `127.0.0.1` only. Reproducibility is the benefit;
it is not required, and the same KVM caveat applies.
