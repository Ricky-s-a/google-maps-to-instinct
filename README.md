# google-maps-to-instinct

Share a Google Maps destination to a Garmin Instinct watch and see the route line on your wrist.

The official Google Maps Connect IQ app does not support the Instinct series. This project fills that gap:

1. Open a destination in Google Maps on Android and tap Share
2. Choose this app in the share sheet
3. The Android app extracts the destination, computes a route with OSRM (free), and sends it to the watch via the Connect IQ Android SDK
4. The watch app draws the route line, your current position, and heading, and vibrates near turns

## Components

- `android/` — Android companion app (share intent receiver, OSRM routing, Connect IQ communication). Distributed as a direct APK install.
- `watch/` — Connect IQ app (Monkey C) for Instinct 2X. Route line + current position rendering on the 176x176 monochrome display.

## Status

Planning / prototype stage. See issues for the roadmap.

## Notes

- Free to build and run: OSRM public server, OpenStreetMap data, no paid APIs
- A simple road map underlay (OpenStreetMap vector lines via Overpass) is planned as a second phase
- Not affiliated with Google or Garmin
