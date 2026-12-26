# Android companion

Share a destination from Google Maps -> pick the activity to record
-> extract coordinates -> Google Routes API walking/cycling route ->
simplify polyline -> send to the Instinct watch app, which records
the activity while navigating.

## Status

- Material 3 entry screen (issue #123): launching the app shows
  cards for place search, surrounding map, GPX follow and settings
  with large pill buttons, following the system light/dark theme.
  The share flow below is unchanged and adds its dialogs on top.
- Share intent receiver (`ACTION_SEND`, text/plain): implemented
- Activity picker (issue #23): on share, choose Walk (default) /
  Run / Trail run / Hike / Mountaineering / Cycling / Motorbike /
  No recording;
  the last choice is remembered. The type code rides in the
  protocol version 3 chunk header (`ActivityType.kt`,
  `RoutePayload.kt`) and the watch starts recording when the route
  arrives. Cancelling the picker sends nothing. An older watch
  app rejects version 3 chunks, so update the watch app before
  this app; a version 3 watch still accepts version 1/2 chunks
  from an old phone app (version 1 = no recording).
- Garmin course hand-off (issue #50, plan A): the activity
  picker's "Garmin course" button writes the route as a GPX 1.1
  track (`GpxCourse.kt`, simplified to <=200 points) into
  `cacheDir/courses` and opens it in Garmin Connect
  (`com.garmin.android.apps.connectmobile`) via FileProvider +
  `ACTION_VIEW` -- Garmin Connect does not appear in
  `ACTION_SEND` choosers for `application/gpx+xml`, but handles
  opening a .gpx file. Fallbacks are a VIEW chooser, then a SEND
  chooser. The user then saves it as a course in Garmin Connect
  (choosing the course type), sends it to the watch, and starts
  a native activity with the course under Navigation, so
  recording/saving/sync are Garmin's job. Trade-off: no road
  underlay (native navigation shows the route line only). The
  course name leads with a `MMdd-HHmm` timestamp because devices
  distinguish courses by the first 15 characters. Whether
  Garmin Connect accepts the GPX and how the course point limit
  affects turn guidance are real-device checks.
- Destination extraction from shared text / resolved short links: implemented, unit-tested.
  Multi-stop directions shares (issue #110) keep their ordered
  intermediate stops: coordinate stops go to the Routes API
  `intermediates` field and the watch shows one route line through
  them (no waypoint markers / arrival detection, no protocol
  change). A name-only stop fails closed instead of being dropped
  or guessed. A single name-only destination (station, shop or
  address, including a short link resolving to one, issue #58) is
  resolved with the Places API (New) text search already used by
  in-app place search (#105): candidates are shown with name,
  address, distance from here and coordinates, and the user must
  pick and confirm one before the activity picker -- a same-named
  place is never sent unconfirmed, and no candidate or a cancel
  sends nothing and guides a re-share. This needs Places API
  (New) enabled for the same API key (see #105); a rejected
  search shows that setup hint. Coordinate shares are unchanged
  and still go straight to the picker.
- GPX import (issue #106): the "GPXファイルを開く" button on the
  entry card, plus VIEW /
  SEND intent filters for `application/gpx+xml` (and XML types),
  so a GPX exported from a trail/route app can be opened or
  shared straight into this app. Track points win over route
  points, which win over bare waypoints; the line is simplified
  to at most 200 points (start/end kept, large files
  downsampled first) and sent through the unchanged protocol
  version 3 transfer with a best-effort road/trail underlay
  (paths/tracks included). No location permission or API key is
  needed for the GPX route itself. A broken, empty or oversized
  file shows the reason and sends nothing, so an old route is
  never restarted by a bad file. Waypoints in the file are
  counted but not drawn as separate markers yet.
- Go to start (issue #114): after a GPX file parses, choose
  "Go to start, then follow GPX" or "Send GPX route only".
  Go-to-start routes from the current position to the GPX
  start with Google Routes and combines approach + GPX into
  one route line in one transfer, so guidance/remaining
  distance run continuously over the junction and recording
  starts exactly once. Within 50 m of the start the approach
  (and the Routes call) is omitted. A failed approach route
  sends nothing instead of silently dropping the guidance.
  This path needs precise-location permission and the API
  key, like a Google share.
- In-app place search (issue #105): type a station, shop or
  address, pick a candidate (name, address, distance from here)
  and confirm it before the activity picker; a same-named place
  is never sent without that confirmation. Search uses the
  Google Places API (New) Text Search with the same user-owned
  key as routing and stores nothing. The key's Cloud project
  must have Places API (New) enabled and allowed in the key
  restrictions, or search fails with a setup hint.
- Google Routes API routing (WALK, BICYCLE for Cycling, DRIVE
  for Motorbike -- the Routes TWO_WHEELER mode is not offered in
  Japan, so DRIVE is the motorbike mode; no highway/toll
  avoidance by default) +
  Douglas-Peucker simplification:
  implemented, unit-tested. Needs an API key (see below).
- Road underlay: surrounding roads from the OpenStreetMap Overpass API
  (corridor query: the route split into ~1 km segment boxes with 500 m
  padding, one union request; minor highway classes dropped as the
  route grows), simplified to a 600-point total budget (issue #47), major roads
  first. Wide map (issue #113): coverage doubled (500 m corridor,
  1600 m surrounding box) at the same 600-point / 3-chunk budget
  (issue #111) by LOD thinning -- detail band near the route/center
  (250 m / 400 m) keeps every class at 5 m tolerance with a
  guaranteed 400-point share, the wide band keeps only the
  major-road/trail skeleton at 20 m tolerance with a guaranteed
  200-point share, and unused share flows to the other band. Implemented, unit-tested. Best-effort: a failed attempt
  retries against the next mirror endpoint at once, and an attempt
  still running after 4 s is hedged by the next mirror alongside it
  (at most 2 concurrent, 24 s total budget, issue #35). The route
  is sent first and the underlay fetch runs in parallel, following
  as a protocol version 5 update the watch merges only into that
  exact route (issue #65), so a slow or failing fetch cannot delay
  or lose the route; if every endpoint fails the final status says
  the route send itself succeeded and why there is no underlay
  (timeout / HTTP error / network error, issue #21). The
  surrounding map is unchanged: its roads are the content, so it
  still fetches before sending.
- Watch send (issue #3): implemented with the Connect IQ Mobile SDK
  for Android (`com.garmin.connectiq:ciq-companion-app-sdk:2.4.0@aar`,
  no transitive runtime dependencies). Traffic goes through Garmin
  Connect Mobile, which must be installed with the watch paired.
  The sender finds a connected device with the watch app installed
  (UUID from `../watch/manifest.xml`; a sideloaded build counts),
  prompts the watch to open Maps Route, then sends the route
  (protocol version 3, or 4 with detailed-map layers) followed by
  the road underlay as a version 5 update, as integer-meter
  coordinates in chunks of 480 ints, pipelined up to 4 chunks in flight with
  150 ms pacing between send starts instead of waiting for each
  chunk's delivery callback (~3.6 s per chunk on a real watch,
  issue #47), with bounded retries on send failures. The watch
  buffers out-of-order chunks. Watch acknowledgements are
  only a bonus signal (confirmation / missing-chunk re-send): Garmin
  Connect Mobile has a known bug where they never reach the phone,
  so delivery of every chunk counts as success (issue #24;
  `RoutePayload.kt` documents the wire format, `TransferSequencer.kt`
  the sequencing, and the watch side is
  `../watch/source/RouteReceiver.mc`). Progress and failures are
  shown in the app status text, and the final status carries a
  per-phase timing summary (resolve / route / roads with endpoint
  attempts / connect / send / ack wait / total, issue #35).
  Destination resolution and the current-location fix run in
  parallel.

## API key

Routing uses the Google Routes API (free tier: 10,000 requests/month).
The key is never committed. Create `android/secrets.properties` from
`android/secrets.properties.example` and fill in `GOOGLE_ROUTES_API_KEY`
with a key that has the Routes API enabled. Without it the app shows a
setup error instead of routing.

Restrict the key in Google Cloud Console to the Routes API and
Places API (New) only (place search, issue #105), set a
daily quota cap well below expected personal use, and enable usage
alerts. An API key embedded in an APK can be extracted by anyone who
has the APK, so never distribute an APK containing a personal key.

Automatic rerouting on the watch (issue #12) uses a second,
dedicated key: create another Google Cloud key restricted to the
Routes API only, with its own daily quota cap (personal use: e.g.
100-300 requests/day) and usage alerts, and fill in
`GOOGLE_REROUTE_API_KEY` in the same `secrets.properties`. It is
sent to the watch with each shared route and kept in watch memory
only (ADR-0008); the final status text says `auto-reroute ready`
or `auto-reroute off (no reroute key)`. Until distribution the
owner runs a single key (issue #146): leaving
`GOOGLE_REROUTE_API_KEY` unset falls back to the main key above,
and separating the keys is revisited before distributing the app.

## Build

With Android Studio or a local JDK 17 + Android SDK (platform 35):

```bash
cd android
./gradlew testDebugUnitTest lintDebug assembleDebug
```

The Gradle Wrapper is pinned to Gradle 8.9. CI runs the same Android
checks without a Google Routes API key; the key is only needed to
compute routes at runtime.

Install the debug APK directly on the phone (allow installs from that source),
make sure Garmin Connect Mobile is installed and the watch is paired and
connected, sideload the watch app (see `../watch/README.md`), then share a
place from Google Maps and pick "Send route to Instinct", choose the
activity to record, and tap "Send route". Accept the open-app
prompt on the watch if it appears.

## Notes

- One Google Routes API request per shared destination, and
  normally one Overpass request (extra mirror attempts only when an
  attempt fails or runs over the 4 s hedge delay, at most 2
  concurrent). The Overpass public servers are for personal-use
  frequency only.
- Short links (`maps.app.goo.gl`) are resolved by following the redirect
  chain (up to 5 hops). If the final URL is a place-name query with no
  coordinates, resolution fails (no geocoding yet). If Google changes the
  format, extraction may need updating.

## Garmin course (plan B, issue #53)

Tapping "Garmin course" in the activity picker serves the route
as a course FIT file from a one-shot HTTP server bound to
127.0.0.1 (random token path, stops after one download or
3 minutes) and notifies the watch app over Connect IQ. The
watch downloads the course through Garmin Connect Mobile,
imports it as PersistedContent, and offers Press Start, which
hands it to a native activity via `System.exitTo`. Recording
is then Garmin's job and the Garmin Connect save/send/select
steps of plan A (#50) disappear; plan A remains as the
fallback offered when the direct transfer fails. Whether
Instinct 2X accepts the FIT download over 127.0.0.1 is a
real-device check.
## Tests

Unit tests, Robolectric UI tests and the recorded-response
pipeline run in CI on every pull request; instrumented tests run
on an API 35 emulator in CI (and on the PC emulator once KVM
access is granted). See
[../docs/android-simulator-tests.md](../docs/android-simulator-tests.md).
