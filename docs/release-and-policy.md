# Release and data-policy decisions

Status: personal prototype. No public release, sale, or license has
been decided yet. This document records the constraints and the
decisions that must be made before distribution; it does not grant
permission to reuse the code.

## Current data flow

1. The user shares a Google Maps destination to the Android app.
2. The Android app sends the current location and destination to the
   Google Routes API and receives a walking/cycling route.
3. The Android app fetches surrounding road geometry from
   OpenStreetMap Overpass for the road underlay.
4. The route and underlay are sent to the watch over Connect IQ.
5. Plan A/B prototypes convert the route to a GPX/FIT course for a
   native Garmin activity.

## Constraints to resolve before public release or sale

- Google Routes API results displayed on a map must be shown on a
  Google Map under Google's Routes API policies. This app displays
  the route over OpenStreetMap-derived roads or as a Garmin course,
  so public distribution needs a policy decision: personal use only,
  a Google-compliant presentation, or a different routing provider.
- Google Maps content must not be cached, stored, extracted,
  exported, or redistributed outside the permitted services except
  as the applicable terms allow. Saving a route as a GPX/FIT course
  does not by itself resolve this question.
- An API key embedded in a distributed APK can be extracted. A
  public build must not contain a personal key; options include
  user-supplied keys, a server-side proxy with its own abuse and
  cost controls, or a routing provider that permits the intended
  distribution model.
- OpenStreetMap road data is © OpenStreetMap contributors under the
  ODbL. Attribution must remain visible in documentation and, before
  public release, be considered for in-app display as well.
- Public Overpass servers are suitable only for personal-use
  frequency. A public release needs its own capacity plan or a
  different road-data source.
- No `LICENSE` has been selected. Adding one is a deliberate
  decision, not a default.

## Options

| Option | What changes | Main cost |
| --- | --- | --- |
| Personal prototype only | Keep current architecture and personal API key | No distribution |
| Google-compliant public app | Redesign presentation and key handling around Google terms | Largest product change |
| OSM routing provider | Replace Google Routes with OSRM, Valhalla, GraphHopper, or a hosted equivalent | Route quality, hosting, and provider terms must be evaluated |
| User-supplied API key | Each user creates and restricts their own Google key | Setup friction; policy presentation question remains |

## Release checklist

- [ ] Decide personal-only, free public release, or sale (#68)
- [ ] Decide routing provider and map presentation (#68)
- [ ] Decide API-key model, quota caps, and abuse controls (#27, #71)
- [ ] Decide license (#71)
- [ ] Decide distribution route: direct APK, GitHub Releases, and/or
      Connect IQ Store (#27)
- [ ] Decide signing-key custody and update procedure (#27)
- [ ] Show matching Android/watch version and commit on device (#67)
- [x] Decide whether a received route persists across app restart,
      and its expiry if it does (#70): it persists, 30-minute
      freshness window, restoration never auto-starts recording
- [ ] Complete real-device checks for transfer, recording save,
      sync, and native-course start (#49, #61, #72)

## Route persistence decision (#70)

Decided and implemented in #70: the received route (or
surrounding map) persists in Application Storage and is
restored on launch. Restoration never auto-starts a
recording; a route older than 30 minutes shows OLD ROUTE and
its activity can only be started manually from the route
menu. A recording active at exit is adopted again from its
snapshot (finish confirmation comes back as paused) and can
be resumed or saved/discarded. Storage/recovery failures
show NOT SAVED / NOT RESTORED instead of failing silently.
The reroute API key stays memory-only, so a restored route
cannot auto-reroute until a fresh share. Real-device
confirmation of FIT-session survival and Storage behavior
is still open.
