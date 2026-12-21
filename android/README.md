# Android companion (prototype)

Share a destination from Google Maps -> extract coordinates -> Google
Routes API walking route -> simplify polyline -> send to the Instinct
watch app.

## Status

- Share intent receiver (`ACTION_SEND`, text/plain): implemented
- Destination extraction from shared text / resolved short links: implemented, unit-tested
- Google Routes API routing (WALK) + Douglas-Peucker simplification:
  implemented, unit-tested. Needs an API key (see below).
- Road underlay: surrounding roads from the OpenStreetMap Overpass API
  (route bounding box + 250 m padding; minor highway classes dropped as
  the box grows), simplified to a 1,500-point total budget, major roads
  first. Implemented, unit-tested. Best-effort: if Overpass fails or is
  slow, the route is still sent without an underlay.
- Watch send: **stub only** (`StubGarminRouteSender`). The Connect IQ Mobile SDK
  for Android is on Maven Central (`com.garmin.connectiq:ciq-companion-app-sdk:2.4.0`)
  and traffic goes through Garmin Connect Mobile. The dependency is
  intentionally not declared yet: nothing uses it while the sender is a stub,
  and the `@aar` notation does not resolve transitive dependencies, so it
  should be added (and its transitive dependencies verified) when the sender
  is wired. Wiring also needs the watch app UUID from `../watch/manifest.xml`
  and on-device verification.

## API key

Routing uses the Google Routes API (free tier: 10,000 requests/month).
The key is never committed. Create `android/secrets.properties` from
`android/secrets.properties.example` and fill in `GOOGLE_ROUTES_API_KEY`
with a key that has the Routes API enabled. Without it the app shows a
setup error instead of routing.

## Build

Not yet built in CI or on the dev environments used so far (no JDK/Android SDK
there). With Android Studio or a local JDK 17 + Android SDK:

```bash
cd android
# gradle wrapper is not committed yet; generate it once with a local Gradle, or open in Android Studio
gradle wrapper --gradle-version 8.9
./gradlew testDebugUnitTest assembleDebug
```

Install the debug APK directly on the phone (allow installs from that source),
then share a place from Google Maps and pick "Send route to Instinct".

## Notes

- One Google Routes API request and one Overpass request per shared
  destination, no retries. The Overpass public server is for
  personal-use frequency only.
- Short links (`maps.app.goo.gl`) are resolved by following the redirect
  chain (up to 5 hops). If the final URL is a place-name query with no
  coordinates, resolution fails (no geocoding yet). If Google changes the
  format, extraction may need updating.
