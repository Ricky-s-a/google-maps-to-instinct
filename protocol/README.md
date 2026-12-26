# Phone -> watch protocol fixtures

The wire format itself is documented where it is implemented:
`android/app/src/main/java/com/ricky/mapsinstinct/RoutePayload.kt`
(encoder) and `watch/source/RouteReceiver.mc` /
`watch/source/RouteData.mc` (receiver). This directory holds the
shared test fixture that keeps the two sides honest (issue #40).

## Golden fixture (payload v3)

`payload-v3-golden.txt` pins one fixed transfer — 120 route
points, 5 roads (200 road points), 5,432 m, activity code 3
(trail run), 651 stream ints split into 2 chunks — as the exact
chunk messages the phone sends, headers included.

Both test suites verify the same ints:

- Android: `RoutePayloadGoldenTest.kt` reads the `.txt` directly
  and asserts `RoutePayload.encode()` reproduces the chunks
  exactly for the input geometry documented in the fixture
  header.
- Watch: Monkey C tests in the simulator cannot read repository
  files, so the same ints are embedded in the generated
  `watch/source/PayloadGoldenFixture.mc`, as a `(:test)` class so
  the fixture ints stay out of normal (sideloaded) builds. The Run No Evil tests
  in `watch/source/RouteReceiverTest.mc` feed the chunks to
  `RouteReceiver` and assert the acknowledgement sequence, the
  reassembled stream, route/road points and the activity code.

## Version 5 underlay follow-up (issue #65)

The route transfer above is unchanged. After it succeeds, the
phone sends the same route plus the fetched road underlay as a
version 5 transfer (version 4 stream layout, kinds always
present, activity code 0). The watch merges it only when the
route points exactly match the route on screen, preserving
navigation and recording state, and drops it otherwise. This
shape is pinned by unit tests on both sides
(`RoutePayloadTest`, `GarminRouteSenderTest`,
`RouteReceiverTest`, `RouteViewTest`) rather than a golden
fixture, because the route part must stay byte-identical to
the route-only transfer, which those tests assert directly.

## Regenerating

Never edit the fixture ints by hand. `generate_payload_golden.py`
recomputes them from the fixed input geometry (mirroring the
Kotlin encoder's meter conversion and rounding) and rewrites
both the `.txt` and the generated `.mc`:

```sh
python3 protocol/generate_payload_golden.py          # rewrite
python3 protocol/generate_payload_golden.py --check  # drift check
```

The generator is deliberately a second implementation of the
encoding arithmetic: if it and `RoutePayload.kt` ever disagree,
the Android golden test fails. When the wire format changes on
purpose, update the encoder, the receiver, the geometry/inputs
in the generator and `RoutePayloadGoldenTest.kt`, regenerate,
update the literal expectations in `RouteReceiverTest.mc`, and
review the fixture diff like any other protocol change.
