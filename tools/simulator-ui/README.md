# Simulator UI tests (issue #43)

Headless screenshot tests for the watch app: build, start Xvfb and
the Connect IQ simulator, push the app with `monkeydo`, send button
presses with `xdotool`, screenshot the Xvfb display, and assert on
pixel differences between screens. The goal is to catch layout /
safe-area / overlay regressions before a real-device check, the way
`watch/run-tests-headless.sh` catches logic regressions.

```sh
tools/simulator-ui/run-simulator-ui-tests.sh
# screenshots, logs and results.json land in tools/simulator-ui/out/
# (gitignored; --out-dir / OUT_DIR overrides)
```

## What is covered

Production build (`watch/monkey.jungle`, unchanged):

| Screen | How it is reached | Assertion |
|---|---|---|
| Map + version/commit label | launch | non-blank, colour spread |
| Zoom out / back | Down, then Up | redraws, then returns near the map |
| Heading-up / north-up | Enter, then Enter | redraws, then returns near the map |
| Pan mode | `m` (Menu), Down, `m` | redraws / returns; recorded as skipped if the simulator does not deliver Menu |
| Exit confirmation | Back, Down, Back | overlay opens, selection move redraws, Back returns |

The route-menu, pan and exit-confirmation screenshots also
carry the Enter button hint (issue #96); the exit page
carries the question title icon.

The Exit step deliberately never presses Enter on the overlay:
what Enter selects is the Exit screen's own contract (issue #96),
so this harness only pins open / move / return, not the final form
of that screen.

Injection build (`inject-app/`, test-only, never sideload): a
separate entry point that reuses the production sources unchanged
and, 3 s after launch, feeds a synthetic route through the real
`RouteReceiver.handleMessage` chunk path in the order chunk 1,
duplicate chunk 1, delayed chunk 0 (the chunk-0 recovery case of
issue #61), with activity code 1 so recording starts. Then:

| Screen | How it is reached | Assertion |
|---|---|---|
| Injected route (no REC/elapsed on the map, issue #102) | chunk injection | console marker `SIMUI injected`, screen differs from the sample map |
| Off-route + automatic reroute (issues #109, #12) | sustained far position, recorded Routes response, second excursion and return (synthetic route only) | console markers `Off route`, `Reroute requested`, `Reroute succeeded`, `Back on route`; REROUTING banner screenshot differs from rerouted and back-on-route screenshots. No network: the injection app disables the reroute transport and feeds a recorded response with a dummy key |
| Finish confirmation | Back, Down, Back | overlay opens, selection move redraws, Back cancels |
| Recording menu | `m` (Menu), Down, Back | opens / redraws / closes; skipped-with-note if Menu is not delivered |
| Activity data screen | `m`, Enter (Data preselected), Down/Up pages, Enter pause/resume, `m`, Back | console markers `ActivityScreen: open`, `Recording paused/resumed`; page switch (incl. page 4 TIME OF DAY clock, issue #133) and paused banner redraw; Menu reaches the recording menu; map returns |
| Completion toasts | route injection; recording menu Down x3, Enter (Lap) | console markers `Toast: Received`, `Toast: Lap`; toast screenshots (issue #96) |
| Course prompt | inject app pushes a ready course status at 178 s (synthetic mode), Back | console marker `SIMUI course prompt`; prompt page replaces the map, Back returns (issues #53, #96) |

Assertions are pixel statistics, not golden images: each capture
must be non-blank (size, non-background fraction, sampled unique
colours, 4x4 region hashes in `results.json`), a transition must
change at least 0.08% of the cropped simulator window, and
returning to a screen must land within 1% of it. No reference
screenshots are committed: elapsed timers, GPS jitter and
simulator chrome move a few pixels between runs, so exact-match
goldens would be brittle noise; the screenshots of the latest run
are the evidence, kept outside git.

## Prerequisites

Same as `watch/run-tests-headless.sh` (Connect IQ SDK, instinct2x
device definition and fonts under `~/.Garmin/ConnectIQ`, signing
key at `watch/developer_key.der`, Xvfb, legacy WebKit2GTK libs via
`CIQ_COMPAT_LIBS`), plus `xdotool` for button presses (Escape=Back, Return=Enter,
Up/Down, `m`=Menu; holding Up does not deliver Menu) and
`python3` (stdlib only; screenshots are taken with a small X11
GetImage client in `x11_capture.py`, no Pillow needed).

Without sudo, xdotool can live in user space; the driver looks in
`~/opt/x-tools/root/usr/bin` (and adds its lib dir) automatically:

```sh
mkdir -p ~/opt/x-tools/debs && cd ~/opt/x-tools/debs
apt-get download xdotool libxdo3
for deb in *.deb; do dpkg-deb -x "$deb" ~/opt/x-tools/root; done
```

Environment overrides mirror the headless test script
(`CIQ_SDK_BIN`, `DEVICE`, `DEVELOPER_KEY`, `XVFB_BIN`,
`CIQ_COMPAT_LIBS`, `DISPLAY_NUM`, `JAVA_HOME`), plus `XDOTOOL_BIN`,
`SIM_WAIT_SECONDS` and `OUT_DIR`.

Only one Connect IQ simulator can run on the PC at a time --
`monkeydo` would otherwise push to somebody else's simulator -- so
the driver takes an flock (`/tmp/gmi-simulator-ui.lock`), waits up
to `SIM_WAIT_SECONDS` (default 180) for a foreign simulator to
exit, and always stops the Xvfb/simulator it started, also on
failure. Keep parallel simulator work serialised the same way.

## Chunk injection and the official companion route

Watch-side injection (above) covers receiver -> view -> recording
without a phone. Since issue #100 the harness can also replay
Android-generated chunks instead of the synthetic route:

```sh
tools/simulator-ui/run-simulator-ui-tests.sh \
    --chunks-file route-payload-chunks.jsonl \
    --chunks-file-2 route-payload-chunks-2.jsonl
# or the whole hand-off, generating the files first:
tools/simulator-ui/run-e2e-alternative.sh
```

The chunk file is one JSON array per chunk message in send
order, as written by the Android debug mock seam's file sender
(or the recorded-pipeline tests). Since issue #65 that is a
route transfer (protocol v3, or v4 with detailed-map layers)
followed by its road-underlay follow-up as a second, protocol
v5 transfer appended after the route chunks (own transfer id,
no recording request, same route points). The driver validates
each transfer's chunk headers and stream, including that the
v5 underlay carries the preceding route (the watch silently
drops one that does not), generates a copy of the inject app
carrying the exact arrays, and feeds them through
`RouteReceiver` in send order; the scenario asserts the
watch's `Underlay applied` marker so a dropped underlay cannot
pass unnoticed (issue #158). With `--chunks-file-2` a second
share (route plus its own v5 follow-up) follows 33 s in and
must visibly replace the first route (consecutive re-share);
its transfer ids must differ from the first file's.

The official end-to-end alternative is Garmin's ADB simulator
connection: the Android debug build's mock seam has a TETHERED
transport (`IQConnectType.TETHERED`), run
`adb forward tcp:7381 tcp:7381`, then start the connection from
the simulator's Connection menu (Ctrl-F1); the companion then
talks to the simulator app through the normal Communications APIs
(<https://developer.garmin.com/connect-iq/core-topics/communicating-with-mobile-apps>).
That path is implemented but not yet exercised: it needs a PC
Android emulator with KVM access or a real device (see
docs/android-simulator-tests.md). The file hand-off above is
the substitute that works without it.

## GPS / FIT playback

The simulator can set a GPS position and play back FIT/GPX
activity data from its Simulation menu, but Garmin documents no
CLI or config file for it, and driving the GUI menu with xdotool
coordinates would be brittle across SDK versions. It is therefore
not automated here. Heading-source switching, turn detection and
the subdisplay distances stay covered by the Run No Evil tests
(`watch/run-tests-headless.sh`); real compass/GPS behaviour,
vibration, BLE transfer/ACKs and FIT save -> Garmin Connect sync
still need a real-device check.

## CI

GitHub Actions has no Connect IQ SDK, no device definition
(download requires a Garmin login) and no signing key, so the
simulator run itself is PC-local only, like the watch unit tests.
CI shellchecks the wrapper, byte-compiles the driver and runs the
image-helper and chunk-injection unit tests
(`test_x11_capture.py`, `test_chunk_injection.py`).
