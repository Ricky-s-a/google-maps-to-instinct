# makeWebRequest probe (issue #117)

Standalone Connect IQ watch-app that measures
`Communications.makeWebRequest()` from the simulator against OSRM,
Overpass, and Google Routes (dummy key only — never put a real API
key in this code). It does not touch the main watch app.

Purpose after the 2026-12-26 direction change: the Android companion
app stays. This probe exists to learn what the watch can fetch by
itself (auto-reroute, on-watch recalculation, surrounding-map fetch),
not to replace the companion.

## Run

```bash
tools/makewebrequest-probe/run-probe.sh
# env: CIQ_SDK_BIN, DEVELOPER_KEY (default ../../watch/developer_key.der),
#      DEVICE (default instinct2x), TIMEOUT_S (default 240)
```

Results print as `PROBE|...` lines. The probe hits public endpoints
(OSRM demo server, overpass-api.de) once per case; do not loop it.

## Measured 2026-12-26 (simulator, instinct2x, watchApp memory 94,024 B)

PC-side response sizes measured with curl/python from the same
coordinates (Kanamachi area); watch times/memory from the simulator.

| Case | PC size | Watch result | Time | Memory after |
| --- | ---: | --- | ---: | ---: |
| OSRM foot ~4 km, overview only | 1,087 B | 200, geometry 486 chars | 839 ms | used 13,640 |
| OSRM foot ~7.6 km, steps=true | 14,922 B | 200 | 1,128 ms | used 59,448 |
| Overpass 100 m box, major roads, `out skel geom` | 8,045 B | 200, 8 ways / 98 pts | 813 ms | used 30,552 |
| Overpass 200 m box, major roads | 21,528 B | 200, 28 ways / 249 pts | 1,134 ms | used 63,256 |
| Overpass 250 m box, major roads | 34,544 B | **-403** NETWORK_RESPONSE_OUT_OF_MEMORY | 1,239 ms | — |
| Overpass 300 m box, major roads | 43,269 B | **-403** | 1,413 ms | — |
| Overpass 300 m box, all highways | 94,106 B | **-402** NETWORK_RESPONSE_TOO_LARGE | 1,451 ms | — |
| Google Routes POST, dummy key, custom headers | 569 B error JSON | **400** `API_KEY_INVALID`, error JSON parsed | 79 ms | used 31,064 |
| Polyline decode, 486 chars / 191 points | — | 9 ms per decode | — | — |

Takeaways:

- POST with JSON body and custom headers (`X-Goog-Api-Key`,
  `X-Goog-FieldMask`) works from the watch; Google answered with a
  parsed `API_KEY_INVALID` error, so the request shape is accepted.
  A real-key success case still needs a real device + the owner's key.
- Route-only responses are tiny (about 1 KB). Direct route fetching
  from the watch (auto-reroute) is comfortably feasible.
- Overpass JSON explodes: even a 300 m urban box is 43–94 KB and
  fails on the watch (-403/-402). The practical ceiling in this
  simulator run was between 21.5 KB (OK) and 34.5 KB (-403), and a
  21.5 KB response already pushed used memory to 63 KB of 94 KB.
  Road underlay / detailed map data must keep being shaped on the
  Android side (or a server), not fetched raw by the watch.
- Dictionary expansion is the real cost: a 14.9 KB OSRM steps
  response left 59 KB used. Avoid `steps=true`-style payloads.
- Polyline decoding on-watch is cheap (9 ms for 191 points), but a
  tight loop of 20 decodes in one callback tripped the watchdog;
  keep per-callback work small or yield between chunks.

Simulator caveat: response-size enforcement in the simulator is
known to differ from real devices (Garmin forum CIQQA-3928), and BLE
transfer time / Garmin Connect Mobile behaviour are not measured
here. Real-device confirmation is still required before relying on
the exact byte boundary.
