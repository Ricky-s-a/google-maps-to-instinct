# Watch app (Connect IQ)

Prototype for issues #1 and #5: draws a sample route polyline (3px)
over a thin road underlay (1px), plus the current GPS position and
heading, on the Instinct 2X (176x176 monochrome).
Up/down buttons zoom (200m / 400m / 800m / 1600m across the screen).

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

## Status

- Code written against Connect IQ SDK 8.4.0 APIs
- Not yet compiled: device definitions require Garmin developer login,
  which was not available in the build environment used for this
  prototype. First build + on-device check is the next step.
