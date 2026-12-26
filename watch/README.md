# Watch app (Connect IQ)

Draws the route polyline (3px) over a thin road underlay (1px),
with flag markers at the start (hollow) and goal (filled), plus
the current GPS position and heading, on the Instinct 2X
(176x176 monochrome). Up/down buttons zoom
(200m / 400m / 800m / 1600m / 3200m / 6400m across the screen;
6400m is the wide-map overview, issue #113).
Enter toggles heading-up (map rotates so the smoothed heading
points up, with a north indicator badge top-left) and
north-up (issue #22). The heading comes from GPS at 0.5 m/s
and above and from the compass below that, so the map still
rotates while standing still at a corner; compass jitter is
held back by a small deadband, and source switches turn the
map over a few updates instead of snapping. Holding Menu
(Up) enters pan mode (issue #28): Up/Down/Enter/Back pan the
view up/down/right/left in screen direction by a quarter of
the visible width per press, with a center cross and a PAN
label; holding Menu again, or 20 seconds without a press,
returns to the current position. The mode label at the
bottom left reads N-UP, HDG, or PAN. The subdisplay is never
rotated. Button allocation is documented in
`source/RouteDelegate.mc`.

Activity recording (issue #23): the phone picks the activity
type at share time (walk / run / trail run / hike /
mountaineering / cycling / no recording) and sends its code in
the protocol version 3 chunk header. When the route arrives and
validates, `source/ActivityRecorder.mc` starts a FIT session of
that type in this app (heart-rate sensor enabled first, GPS
already continuous), so the activity syncs to Garmin Connect
while the map keeps showing. The map itself shows no REC,
PAUSE or elapsed time (ADR-0004); those live on the activity
data screen reached from the recording menu.
While recording, holding Menu opens a menu (Data / Pan / Pause
or Resume / Lap / Reverse / Finish; Up/Down move, Enter
selects, Back closes) instead of entering pan directly, and
Back opens the
Save / Discard / Cancel confirmation instead of exiting, so a
stray press cannot lose the activity. With no recording active,
Back likewise opens an Exit / Cancel confirmation defaulting
to Cancel instead of exiting at once. The timer pauses during
the confirmation. A route re-sent during an active recording
only swaps the displayed route; the running session keeps its
type and timer. Protocol version 1/2 chunks from an old phone app
are still accepted (version 1 means no recording); an older watch
app rejects version 3 chunks, so update the watch app before the
phone app.

Routes arrive from the Android companion app over Connect IQ phone
messages (issue #3): `source/RouteReceiver.mc` reassembles the
chunked integer-meter payload (acknowledging every chunk as a bonus
signal; the phone pipelines chunks with pacing and does not wait
for acknowledgements, issues #24/#47, and this receiver buffers
out-of-order chunks), `source/RouteData.mc` validates and
holds it, and the view swaps it in. Messages queued while the app
is not running are delivered when it opens. Until the first route
arrives, a "no route" prompt is shown (issue #107).

Persistence (issue #70): the received route (or surrounding
map), including a reversed or rerouted form, is stored in
Application Storage (`source/RouteStore.mc`, chunked across
keys under the 8 KB per-value limit, two alternating slots
with a checksum) and restored on the next launch. Restoring
never auto-starts a recording. Freshness (issue #64): the
phone sends its share time bound to the transfer
(type 5) ahead of the chunks. A route
whose sent time is within 30 minutes (5 minutes of future
clock skew allowed) auto-starts recording as before; an
older route -- queued in the mailbox while the app was
closed, or restored later -- and a route with no sent time
(old phone app, lost message) show an OLD ROUTE banner and
never auto-start. Their activity type, when they have one,
can still be started deliberately from the route menu
(Menu, then Start). A sent time arriving after the route
re-judges it the same way. A recording that was
active when the app exited is adopted again from its
persisted snapshot (a finish confirmation open at exit comes
back as paused), so it can be resumed or saved/discarded
instead of being stranded; the snapshot clears only after a
successful save/discard. Storage or recovery failures show a
NOT SAVED / NOT RESTORED banner instead of failing silently.
The reroute API key is never persisted (memory only,
issue #119), so a restored route cannot auto-reroute until
the phone shares again. Whether the FIT session and Storage
behave this way on a real watch still needs a device check;
the simulator only proves the logic.

The top-right circular subdisplay (62x62) shows distances along the
route: a bent arrow pointing the way the next turn goes (straight
when no turn remains) over the distance to that turn, and a flag
next to the remaining distance to the destination below the divider
(issue #19; text labels do not fit, since values measure up to 45px
wide and the smallest fonts are 23px tall on this device). The flag
and value are centered as a unit using the measured text width, so
the flag stays inside the circle instead of hiding at its edge.
Distances come from projecting the GPS position onto the nearest route segment, so they follow the route
instead of straight-line distance. Without a GPS fix both read "--";
past the last turn the next-turn line reads "--". Values are rounded
to the nearest 10m below 1km, then shown as km with one decimal
(whole km from 10km).

Turn vibration (issues #4, #63): route vertices where the bearing
changes by at least 30 degrees (with both adjacent segments at
least 20m long) count as turns. A corner within 20m of the route
start also counts when it is at least 8m along the route with a
long outgoing segment, since its incoming segment is short only
because the route just began. Only the next unpassed turn is an
alert candidate: it vibrates once when it comes within 50m ahead
along the route (two short pulses for a left turn, one long pulse
for a right turn), and passing it (progress more than 2m beyond
the corner) moves the candidate to the following turn, so close
consecutive corners vibrate in route order, once each. A corner
jumped over between GPS fixes is passed silently instead of
vibrating late. The same turn does not vibrate again until you
have backtracked more than 100m before it along the route and
come back; while you are more than 50m from the route line, turn
alert state is frozen until you are back near the route.
Detection lives in `source/TurnDetector.mc`; alert firing also
prints `Turn alert: left/right` to the console, which is how
firing is confirmed in the simulator (vibration cannot be felt
there).

Using the Routes API maneuver data instead of geometry was
evaluated for issue #63 and deferred: Compute Routes can return
per-step `navigationInstruction.maneuver` values, but both call
sites (phone `GoogleRoutesRouter`, watch reroute) currently
request only distance/duration/polyline in the field mask, so
adopting maneuvers means a field-mask change, a phone-to-watch
protocol addition to carry the turn list, and watch memory for
it, while GPX/imported and watch-rerouted routes would still need
the geometry detector as a fallback. The geometry detector with
next-turn sequencing covers the observed failures; revisit
maneuvers if real walks show missed or phantom turns that
geometry cannot distinguish.


Note: if GPS puts you far from the sample route (more than twice the
visible width beyond the route), the view centers on the route
instead of your position, so a sideload check away from Kanamachi
still shows the line; the position marker only appears when it falls
inside the visible area. The same applies to a received route when
GPS is far from it.

Personality UI partial adoption (issue #96, ADR-0005): the
Exit confirmation is a prompt page built from the
instinct2x personality selectors, and the plan B course
status (Downloading / Press Start / failure, issue #53)
is a prompt page in the same selectors' geometry (title
left of the subwindow, system title icon inside it:
question / check / warning, body below it; the failure
diagnostics page with Up/Down, Back dismisses the course
prompt and a ready course stays startable from the map).
The course prompt is drawn by RouteView instead of a
layout-XML page of its own: a separate view, delegate and
layout cost about 4 kB of the 91.8 kB heap and pushed
route-chunk injection into OOM in the simulator. Completion toasts (`WatchUi.showToast` with a system
icon) announce the few completions that had no watch-side
signal -- route received, lap, saved, discarded -- and
nothing else, so they do not become running noise. The
Enter button hint (the only `hint_button_*` position this
device defines) shows only where Enter is the next step:
overlay select, pan, Press Start, and the prompt pages;
never on the plain map. The recording menu / finish
confirmation stay the self-drawn overlay (three choices do
not fit the system confirmation; Menu2/ActionMenu were
judged against the existing button allocation), and the
map, route line and subdisplay stay self-drawn. Toast
timing and hint visibility while running are real-device
checks; the simulator proves layout and transitions.

Off-route detection and automatic rerouting (issues #109, #12):
staying more than 40 m from the route for 10 s shows an inverted
OFF ROUTE banner and vibrates three long pulses; returning within
25 m clears it. When the phone provisioned a dedicated reroute
API key with the route (memory only, ADR-0008), the watch then
asks the Google Routes API directly for a new route from the
current position to the original destination (banner reads
REROUTING), and a validated answer replaces the route, shifts the
road underlay to match, and vibrates one short pulse. Failures
keep the old route and banner, with a 60 s cooldown, doubling
backoff, movement requirement and a 5-attempt cap per excursion
so quota is not burned. Without a key, rerouting is disabled and
manual re-share from the phone is the fallback. Recording is
never touched by a reroute.

## Build

Requirements: JDK 17+, Connect IQ SDK, a developer signing key, and
the Instinct 2X device definition.

The SDK zip itself is a public download (no login):
https://developer.garmin.com/downloads/connect-iq/sdks/sdks.json lists
the current files, e.g.
`connectiq-sdk-lin-8.4.0-2025-12-03-5122605dc.zip`.

Device definitions, however, are downloaded through the SDK Manager
and require a Garmin developer login:

```sh
# Option A: Garmin SDK Manager GUI (sign in, download SDK + instinct2x device)
# Option B: headless CLI
go install github.com/lindell/connect-iq-sdk-manager-cli@latest
connect-iq-sdk-manager agreement accept
connect-iq-sdk-manager login
connect-iq-sdk-manager sdk set 8.4.0
connect-iq-sdk-manager device download --device instinct2x
```

Generate a signing key once (keep it private, do not commit):

```sh
openssl genrsa -out developer_key.pem 4096
openssl pkcs8 -topk8 -inform PEM -outform DER \
  -in developer_key.pem -out developer_key.der -nocrypt
```

Build and sideload:

```sh
monkeyc -f monkey.jungle -d instinct2x -o bin/route.prg \
  -y developer_key.der -w -l 2 -O 2
# -O 2 (fast optimizations) is required, not cosmetic: watch
# heap is tight enough that the default level OOMs route
# chunk injection in the simulator (issue #96).
# Copy bin/route.prg to GARMIN/APPS/ on the watch over USB,
# then launch "Maps Route" from the watch app list.
```

On Linux, `deploy-route.sh` does the copy, `sync`, and unmount in
one command (issue #32). Connect the watch over USB and answer Yes
to "Use mass storage?" on the watch first:

```sh
watch/deploy-route.sh
# The source defaults to watch/bin/route.prg, never /tmp/route.prg,
# so a stale temporary build cannot be deployed by accident.
# Source and mount point can be overridden:
#   watch/deploy-route.sh path/to/route.prg
#   ROUTE_PRG=path/to/route.prg GARMIN_MOUNT=/run/media/$USER/GARMIN watch/deploy-route.sh
```

The script prints the source size, modification time, and SHA-256,
copies it, verifies the copied file has the same SHA-256, then syncs
and unmounts. The root `deploy-route.sh` is only a wrapper around
this canonical script.

## Unit tests

`source/TurnDetectorTest.mc` holds Run No Evil tests for turn
detection (sample-route turn count, left/right direction,
alert-once-until-re-armed, straight/gentle/short-segment routes)
and for the subdisplay distances (remaining/next-turn along the
route, projection onto the route, distance formatting).
`source/RouteViewTest.mc` covers the heading-up rotation and
pan transforms (angle normalization, heading smoothing across
north, world/screen conversion, pan offset and exit) and the
recording menu items/actions and indicator/overlay layout.
`source/RouteReceiverTest.mc` covers chunk reassembly
(single/multi-chunk, duplicates, out-of-order restart, invalid
payloads, version 2 activity codes) and the payload v3 golden
fixture shared with the Android encoder tests (issue #40; see
`../protocol/README.md`).
`source/ActivityRecorderTest.mc` covers the activity code to
sport/sub-sport mapping, the recording state transitions
(including save/discard being unreachable without the finish
confirmation), and the real FIT session flow in the simulator
(createSession -> start -> lap -> pause/resume -> finish
confirmation/cancel -> save, discard from paused, and every
activity code 1-7; issues #42, #105). The real-session tests
save/discard simulator sessions, so run the test build in the
simulator only, never sideloaded on a real watch (the save
would create a real activity). Test functions are excluded
from normal builds:

```sh
monkeyc -f monkey.jungle -d instinct2x -o bin/route-test.prg \
  -y developer_key.der -w -l 2 -O 2 -t
# With the simulator running:
monkeydo bin/route-test.prg instinct2x -t
```

Headless (no display, no Docker): one command builds the test prg,
starts Xvfb and the simulator, retries monkeydo until the simulator
accepts the connection, and reports PASSED/FAILED from the output
marker (monkeydo exits non-zero even when every test passes):

```sh
watch/run-tests-headless.sh
```

Prerequisites: Xvfb, the device definition and simulator fonts under
`~/.Garmin/ConnectIQ`, and the signing key. On Linux the simulator
also links against legacy WebKit2GTK libraries; if they are not
installed system-wide, point `CIQ_COMPAT_LIBS` at a directory
containing them (default `$HOME/opt/ciq-compat-libs`, empty string
disables). `CIQ_SDK_BIN`, `DEVICE`, `DEVELOPER_KEY`, `XVFB_BIN`,
`DISPLAY_NUM`, and `JAVA_HOME` can also be overridden; see the
script header. This covers unit/internal-integration checks only:
BLE transfer and ACKs, compass behaviour, vibration, and FIT save
to Garmin Connect sync still need a real-device E2E run.

Simulator UI tests (issue #43) screenshot the representative
screens headlessly -- map/version, zoom, heading-up, pan, Exit
confirmation, and, via a test-only injection app that feeds chunks
through the real receiver, the injected route with REC indicator,
Finish confirmation and recording menu -- and assert on pixel
differences between screens:

```sh
tools/simulator-ui/run-simulator-ui-tests.sh
```

See `tools/simulator-ui/README.md` for prerequisites (xdotool),
the assertion model, and what still needs a real device. Like the
unit tests, this runs PC-locally only: GitHub Actions has no
Connect IQ SDK, device definition or signing key.

## Status

- Builds with Connect IQ SDK 8.4.0 for instinct2x
  (`monkeyc -w -l 2`; only warning is the pre-existing launcher
  icon size mismatch).
- Simulator verified: route line display, zoom in/out, the
  subdisplay distance readout, and the Run No Evil tests above
  (50 tests, including walking every zoom level 200m-3200m and
  the 3200m scale label), including a `Turn alert: left`
  firing through `RouteView.onPosition`, chunked route
  reassembly, and the real activity-recording session flow
  (createSession -> start -> lap -> pause/resume -> finish
  confirmation/cancel -> save/discard) for every activity
  code (issue #42).
- Real device verified (2026-12-21): sideload launch, sample
  route display, and zoom.
- Not yet verified: real phone-to-watch route transfer, actual
  vibration feel, GPS-driven alerts while walking, and the
  subdisplay readout. For recording, the simulator tests prove
  the session calls and state flow, but not the saved FIT
  contents (sport/sub-sport, name, lap markers, heart-rate and
  GPS samples -- there is no test API to read the file back),
  its Garmin Connect sync after save, the heart-rate sensor
  actually switching to activity rate, or adopting a session
  left unsaved by a previous app run (app killed
  mid-recording); those need a real-device check: record a
  short activity with a lap and a pause, save it, and confirm
  the activity, lap, heart-rate, and GPS track in Garmin
  Connect, plus a discard leaving nothing behind.
