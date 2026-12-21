# Watch app (Connect IQ)

Prototype for issues #1, #4, #5 and #10: draws a sample route
polyline (3px) over a thin road underlay (1px), plus the current GPS
position and heading, on the Instinct 2X (176x176 monochrome).
Up/down buttons zoom (200m / 400m / 800m / 1600m across the screen).

The top-right circular subdisplay (62x62) shows distances along the
route: "NEXT" and the distance to the next turn on top, the remaining
distance to the destination below the divider (a "GOAL" label does
not fit next to the value). Distances come from projecting the GPS
position onto the nearest route segment, so they follow the route
instead of straight-line distance. Without a GPS fix both read "--";
past the last turn the next-turn line reads "--". Values are rounded
to the nearest 10m below 1km, then shown as km with one decimal
(whole km from 10km).

Turn vibration (issue #4): route vertices where the bearing changes
by at least 30 degrees (with both adjacent segments at least 20m
long) count as turns. Coming within 50m of a turn vibrates once:
two short pulses for a left turn, one long pulse for a right turn.
The same turn does not vibrate again until you have moved more
than 100m away from it and come back. Detection lives in
`source/TurnDetector.mc`; alert firing also prints
`Turn alert: left/right` to the console, which is how firing is
confirmed in the simulator (vibration cannot be felt there).

The sample route and sample roads are hardcoded in
`source/RouteView.mc`; they will be replaced by coordinates sent from
the Android companion app (issue #3), with the underlay coming from
OpenStreetMap Overpass via the Android side (issue #5, `setRoads()`).

Note: if GPS puts you far from the sample route (more than twice the
visible width beyond the route), the view centers on the route
instead of your position, so a sideload check away from Kanamachi
still shows the line; the position marker only appears when it falls
inside the visible area.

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
  -y developer_key.der -w -l 2
# Copy bin/route.prg to GARMIN/APPS/ on the watch over USB,
# then launch "Maps Route" from the watch app list.
```

## Unit tests

`source/TurnDetectorTest.mc` holds Run No Evil tests for turn
detection (sample-route turn count, left/right direction,
alert-once-until-re-armed, straight/gentle/short-segment routes) and
for the subdisplay distances (remaining/next-turn along the route,
projection onto the route, distance formatting).
They are excluded from normal builds:

```sh
monkeyc -f monkey.jungle -d instinct2x -o bin/route-test.prg \
  -y developer_key.der -w -l 2 -t
# With the simulator running:
monkeydo bin/route-test.prg instinct2x -t
```

## Status

- Builds with Connect IQ SDK 8.4.0 for instinct2x
  (`monkeyc -w -l 2`; only warning is the pre-existing launcher
  icon size mismatch).
- Simulator verified: route line display, zoom in/out
  (200m-1600m), the subdisplay distance readout, and the 13 Run No
  Evil tests above, including a `Turn alert: left` firing through
  `RouteView.onPosition`.
- Real device verified 2026-12-21: sideload launch, route line and
  zoom. Not yet verified on a real device: actual vibration feel,
  GPS-driven alerts while walking, and the subdisplay readout.
