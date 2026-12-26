# google-maps-to-instinct

Share a Google Maps destination to a Garmin Instinct watch and see the route line on your wrist.

The official Google Maps Connect IQ app does not support the Instinct series. This project fills that gap:

1. Open a destination in Google Maps on Android and tap Share
2. Choose this app in the share sheet
3. The Android app extracts the destination, computes a walking or cycling route with the Google Routes API, and sends it to the watch via the Connect IQ Android SDK
4. The watch app draws the route line, your current position, and heading, and vibrates near turns

Without a destination, "Send surrounding map to watch" in the
Android app sends the roads around the current location (1600 m
box, OpenStreetMap, issue #113) as a route-less map: pan, zoom and heading-up
work the same, the subdisplay shows MAP and the map age, and
leaving the fetched area is marked OUT OF MAP instead of
presenting stale roads as current (issue #107). Sends are manual
only; there is no continuous re-fetch.

"Map layers" in the Android app selects detailed-map layers
(contours, railway, rivers, forest/water outlines, peaks, huts,
drinking water, cliffs, lifts) generated on the phone from
OpenStreetMap and elevation tiles and drawn under the route in
distinct line styles; see [docs/map-layers.md](docs/map-layers.md)
(issue #112).

## Components

- `android/` — Android companion app (share intent receiver, Google Routes API routing, Connect IQ communication). Distributed as a direct APK install.
- `watch/` — Connect IQ app (Monkey C) for Instinct 2X. Route line + current position rendering on the 176x176 monochrome display.

## Status

Personal prototype. Watch route display, turn vibration, road
underlay, activity recording, and the Android share -> Google
Routes API -> Overpass pipeline are implemented. The Android ->
watch send uses Connect IQ Mobile SDK protocol version 3 chunks (version 4 when a
detailed-map layer is selected; the route goes first and the road
underlay follows as a version 5 update, issue #65)
with pacing; watch acknowledgements are a bonus signal only
(issue #24), so the phone distinguishes watch-confirmed delivery
from unconfirmed delivery. See issues for the roadmap and the
remaining real-device checks. Key decisions and their trade-offs
are recorded as ADRs in [docs/adr/](docs/adr/README.md).

## Notes

- Free for personal use: Google Routes API free tier (10,000
  requests/month) with your own API key kept in a gitignored
  `android/secrets.properties`, plus OpenStreetMap data for the road
  underlay
- Road underlay: the Android app fetches surrounding roads from
  OpenStreetMap Overpass and the watch draws them as thin vector lines
  under the thick route line (no map tiles). Road data:
  © OpenStreetMap contributors, available under the Open Database
  License (ODbL). Contours are processed from Geospatial
  Information Authority of Japan (GSI) elevation tiles in Japan
  and Terrain Tiles on AWS elsewhere; full attribution is in
  [docs/map-layers.md](docs/map-layers.md).
- API key safety: restrict the Google Cloud key to the Routes API,
  set a daily quota cap, and monitor usage. A key embedded in a
  distributed APK can be extracted, so do not distribute an APK
  containing a personal key.
- License: no license has been selected yet; this public repository
  is a personal prototype and no reuse permission is granted until
  a `LICENSE` file is added. Public release and Google Routes API
  policy are tracked in issues #68 and #27.
- Not affiliated with Google or Garmin
