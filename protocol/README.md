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
