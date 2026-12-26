#!/usr/bin/env python3
"""Unit tests for chunk-file loading/generation (issue #100).

Pure functions only; runs in CI without a simulator.
"""

import json
import os
import tempfile
import unittest

import run_simulator_ui_tests as driver


def chunk(transfer_id, index, total, total_ints, payload):
    return [3, transfer_id, index, total, total_ints, 1] + payload


class TestChunkInjection(unittest.TestCase):
    def write_chunks(self, chunks):
        handle = tempfile.NamedTemporaryFile(
            "w", suffix=".jsonl", delete=False)
        for entry in chunks:
            handle.write(json.dumps(entry) + "\n")
        handle.close()
        self.addCleanup(os.unlink, handle.name)
        return handle.name

    def test_load_valid_chunks(self):
        path = self.write_chunks([
            chunk(42, 0, 2, 5, [10, 20, 30]),
            chunk(42, 1, 2, 5, [40, 50]),
        ])
        loaded = driver.load_chunks_file(path)
        self.assertEqual(len(loaded), 2)
        self.assertEqual(loaded[0][1], 42)

    def test_load_accepts_layer_protocol_v4(self):
        # Detailed-map layers (issue #112); v5 is still rejected.
        v4 = [4, 42, 0, 1, 2, 0, 10, 20]
        loaded = driver.load_chunks_file(self.write_chunks([v4]))
        self.assertEqual(loaded[0][0], 4)
        v5 = [5, 42, 0, 1, 2, 0, 10, 20]
        with self.assertRaises(driver.Failure):
            driver.load_chunks_file(self.write_chunks([v5]))

    def test_load_rejects_truncated_file(self):
        path = self.write_chunks([chunk(42, 0, 2, 5, [10, 20, 30])])
        with self.assertRaises(driver.Failure):
            driver.load_chunks_file(path)

    def test_load_rejects_header_mismatch(self):
        path = self.write_chunks([
            chunk(42, 0, 2, 5, [10, 20, 30]),
            chunk(43, 1, 2, 5, [40, 50]),
        ])
        with self.assertRaises(driver.Failure):
            driver.load_chunks_file(path)

    def test_load_rejects_payload_size_mismatch(self):
        path = self.write_chunks([chunk(42, 0, 1, 99, [10, 20])])
        with self.assertRaises(driver.Failure):
            driver.load_chunks_file(path)

    def test_render_injected_chunks_mc(self):
        first = [chunk(42, 0, 1, 2, [10, 20])]
        second = [chunk(43, 0, 1, 1, [30])]
        source = driver.render_injected_chunks_mc(first, second)
        self.assertIn("class InjectedChunks", source)
        self.assertIn("[3, 42, 0, 1, 2, 1, 10, 20]", source)
        self.assertIn("[3, 43, 0, 1, 1, 1, 30]", source)

    def test_render_empty_second(self):
        source = driver.render_injected_chunks_mc(
            [chunk(42, 0, 1, 1, [10])], [])
        self.assertIn("static function second()", source)


if __name__ == "__main__":
    unittest.main()
