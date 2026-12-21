# google-maps-to-instinct

Share a Google Maps destination to a Garmin Instinct watch and see the route line on your wrist.

The official Google Maps Connect IQ app does not support the Instinct series. This project fills that gap:

1. Open a destination in Google Maps on Android and tap Share
2. Choose this app in the share sheet
3. The Android app extracts the destination, computes a walking route with the Google Routes API, and sends it to the watch via the Connect IQ Android SDK
4. The watch app draws the route line, your current position, and heading, and vibrates near turns

## Components

- `android/` — Android companion app (share intent receiver, Google Routes API routing, Connect IQ communication). Distributed as a direct APK install.
- `watch/` — Connect IQ app (Monkey C) for Instinct 2X. Route line + current position rendering on the 176x176 monochrome display.

## Status

Prototype. Watch route display, turn vibration, road underlay and
the Android share/OSRM/Overpass pipeline are implemented; the
Android -> watch send (Connect IQ Mobile SDK, chunked in order
with pacing; watch acknowledgements are a bonus signal only,
issue #24) is implemented and simulator-tested,
with real phone-to-watch transfer verification still pending.
See issues for the roadmap.

## Notes

- Free for personal use: Google Routes API free tier (10,000
  requests/month) with your own API key kept in a gitignored
  `android/secrets.properties`, plus OpenStreetMap data for the road
  underlay
- Road underlay: the Android app fetches surrounding roads from
  OpenStreetMap Overpass and the watch draws them as thin vector lines
  under the thick route line (no map tiles)
- Not affiliated with Google or Garmin
