#!/usr/bin/env python3
"""Unit tests for chunk-file loading/generation (issues #100, #158).

Pure functions only; runs in CI without a simulator.  The
fixtures are real wire-format streams (see RoutePayload.kt):
a route transfer (versions 1-4), optionally followed by its
protocol version 5 road-underlay follow-up (issue #65).
"""

import json
import os
import tempfile
import unittest

import run_simulator_ui_tests as driver

ROUTE_XY = [0, 0, 500, 100, 1000, 0]
DISTANCE = 2600
ORIGIN_LAT = 35763800
ORIGIN_LON = 139869800


def stream(version, roads=(), route_xy=None, distance=DISTANCE,
           origin_lat=ORIGIN_LAT, origin_lon=ORIGIN_LON):
    """One payload stream; roads is a list of (length, kind)."""
    if route_xy is None:
        route_xy = ROUTE_XY
    road_points = sum(length for length, _kind in roads)
    result = [len(route_xy) // 2, len(roads), road_points,
              distance, origin_lat, origin_lon]
    result += [length for length, _kind in roads]
    if version >= 4:
        result += [kind for _length, kind in roads]
    result += route_xy
    for length, _kind in roads:
        for point in range(length):
            result += [point * 10, 50]
    return result


def make_chunks(version, transfer_id, payload, activity=1):
    """Splits a stream into chunk messages like RoutePayload."""
    chunk_ints = 240 if version <= 2 else 480
    total = (len(payload) + chunk_ints - 1) // chunk_ints
    chunks = []
    for index in range(total):
        part = payload[index * chunk_ints:(index + 1) * chunk_ints]
        if version == 1:
            header = [version, transfer_id, index, total,
                      len(payload)]
        else:
            header = [version, transfer_id, index, total,
                      len(payload), activity]
        chunks.append(header + part)
    return chunks


def route_chunks(transfer_id=42, version=3, activity=1, **kwargs):
    return make_chunks(version, transfer_id,
                       stream(version, **kwargs), activity)


def underlay_chunks(transfer_id=43, activity=0, **kwargs):
    kwargs.setdefault("roads", [(2, 0)])
    return make_chunks(5, transfer_id, stream(5, **kwargs),
                       activity)


class TestChunkInjection(unittest.TestCase):
    def write_chunks(self, chunks):
        handle = tempfile.NamedTemporaryFile(
            "w", suffix=".jsonl", delete=False)
        for entry in chunks:
            handle.write(json.dumps(entry) + "\n")
        handle.close()
        self.addCleanup(os.unlink, handle.name)
        return handle.name

    def load(self, chunks):
        return driver.load_chunks_file(self.write_chunks(chunks))

    def assert_rejected(self, chunks):
        with self.assertRaises(driver.Failure):
            self.load(chunks)

    def test_load_valid_route_only(self):
        loaded = self.load(route_chunks())
        self.assertEqual(len(loaded), 1)
        self.assertEqual(loaded[0][:6], [3, 42, 0, 1, 12, 1])

    def test_load_route_plus_v5_underlay(self):
        # The E2E fixture shape since issue #65: route line(s)
        # first, v5 underlay line(s) appended after them.  This
        # used to fail with "declares 1 chunks but has 2 lines"
        # (issue #158).
        chunks = route_chunks() + underlay_chunks()
        loaded = self.load(chunks)
        self.assertEqual(loaded, chunks)
        summary = driver.summarize_chunk_transfers(loaded)
        self.assertEqual(
            [(entry["version"], entry["transfer_id"],
              entry["activity_code"], entry["road_count"])
             for entry in summary],
            [(3, 42, 1, 0), (5, 43, 0, 1)])

    def test_load_multi_chunk_route_plus_v5_underlay(self):
        # A road long enough to push both transfers past one
        # 480-int chunk: splitting must follow each transfer's
        # declared chunk count, not the file's line count.
        route = make_chunks(
            3, 42, stream(3, roads=[(300, 0)]), activity=1)
        underlay = underlay_chunks(roads=[(300, 0)])
        self.assertEqual(len(route), 2)
        self.assertEqual(len(underlay), 2)
        loaded = self.load(route + underlay)
        self.assertEqual(len(loaded), 4)
        summary = driver.summarize_chunk_transfers(loaded)
        self.assertEqual([entry["chunks"] for entry in summary],
                         [2, 2])

    def test_load_accepts_layer_protocol_v4_route(self):
        # Detailed-map layers (issue #112) as the route
        # transfer, with a v5 follow-up for the same route.
        route = route_chunks(version=4, roads=[(2, 1)])
        loaded = self.load(route + underlay_chunks())
        self.assertEqual(loaded[0][0], 4)
        self.assertEqual(loaded[1][0], 5)

    def test_load_accepts_legacy_v1_and_v2(self):
        # v1 has a 5-int header (no activity code); v2 chunks
        # carry 240 payload ints.
        v1 = route_chunks(version=1)
        self.assertEqual(len(v1[0]), 5 + 12)
        self.assertEqual(self.load(v1), v1)
        summary = driver.summarize_chunk_transfers(v1)
        self.assertEqual(summary[0]["activity_code"], 0)
        v2 = route_chunks(version=2)
        self.assertEqual(self.load(v2), v2)

    def test_load_rejects_lone_v5_underlay(self):
        # A v5 follow-up without the route it merges into is
        # dropped by the watch; reject it here instead.
        self.assert_rejected(underlay_chunks())

    def test_load_rejects_unknown_version(self):
        chunk = route_chunks()[0]
        chunk[0] = 6
        self.assert_rejected([chunk])

    def test_load_rejects_truncated_route(self):
        route = make_chunks(
            3, 42, stream(3, roads=[(300, 0)]), activity=1)
        self.assert_rejected(route[:1])

    def test_load_rejects_truncated_underlay(self):
        underlay = underlay_chunks(roads=[(300, 0)])
        self.assertEqual(len(underlay), 2)
        self.assert_rejected(route_chunks() + underlay[:1])

    def test_load_rejects_header_mismatch_within_transfer(self):
        route = make_chunks(
            3, 42, stream(3, roads=[(300, 0)]), activity=1)
        route[1][1] = 99
        self.assert_rejected(route)

    def test_load_rejects_payload_size_mismatch(self):
        chunk = route_chunks()[0]
        chunk[4] = 99
        self.assert_rejected([chunk])
        chunk = route_chunks()[0][:-1]
        self.assert_rejected([chunk])

    def test_load_rejects_second_route_transfer(self):
        # Only a v5 follow-up may follow the route in one file;
        # a second route belongs in --chunks-file-2.
        self.assert_rejected(
            route_chunks() + route_chunks(transfer_id=43))

    def test_load_rejects_third_transfer(self):
        self.assert_rejected(
            route_chunks() + underlay_chunks()
            + underlay_chunks(transfer_id=44))

    def test_load_rejects_underlay_for_other_route(self):
        # The watch silently drops an underlay whose route
        # differs from the one on screen; the driver must not
        # let that pass as a successful replay.
        self.assert_rejected(
            route_chunks()
            + underlay_chunks(route_xy=[0, 0, 500, 200, 1000, 0]))
        self.assert_rejected(
            route_chunks() + underlay_chunks(distance=9999))
        self.assert_rejected(
            route_chunks()
            + underlay_chunks(origin_lat=ORIGIN_LAT + 1))

    def test_load_rejects_underlay_reusing_route_transfer_id(self):
        self.assert_rejected(
            route_chunks() + underlay_chunks(transfer_id=42))

    def test_load_rejects_underlay_requesting_recording(self):
        self.assert_rejected(
            route_chunks() + underlay_chunks(activity=1))

    def test_load_rejects_invalid_stream(self):
        # Road lengths that do not sum to the header's road
        # point count: the watch would ack -1 and show nothing.
        payload = stream(3, roads=[(2, 0)])
        payload[2] = 5
        self.assert_rejected(make_chunks(3, 42, payload))

    def test_consecutive_files_must_not_reuse_transfer_ids(self):
        first = route_chunks() + underlay_chunks()
        second = (route_chunks(transfer_id=44)
                  + underlay_chunks(transfer_id=45))
        driver.validate_consecutive_chunk_files(first, second)
        reused = (route_chunks(transfer_id=43)
                  + underlay_chunks(transfer_id=45))
        with self.assertRaises(driver.Failure):
            driver.validate_consecutive_chunk_files(first, reused)

    def test_render_injected_chunks_mc(self):
        first = route_chunks() + underlay_chunks()
        second = route_chunks(transfer_id=44)
        source = driver.render_injected_chunks_mc(first, second)
        self.assertIn("class InjectedChunks", source)
        self.assertIn("[3, 42, 0, 1, 12, 1,", source)
        self.assertIn("[5, 43, 0, 1,", source)
        self.assertIn("[3, 44, 0, 1, 12, 1,", source)

    def test_render_empty_second(self):
        source = driver.render_injected_chunks_mc(
            route_chunks(), [])
        self.assertIn("static function second()", source)


if __name__ == "__main__":
    unittest.main()
