#!/usr/bin/env python3
"""Unit tests for the pure image helpers (run in CI; no X server)."""

import os
import tempfile
import unittest

import x11_capture as xc


def solid(width, height, rgb):
    return width, height, bytes(rgb) * (width * height)


class TestImageHelpers(unittest.TestCase):
    def test_blank_frame_has_no_bbox(self):
        w, h, rgb = solid(8, 6, (0, 0, 0))
        self.assertIsNone(xc.content_bbox(w, h, rgb))
        stats = xc.image_stats(w, h, rgb)
        self.assertEqual(stats["non_background_fraction"], 0.0)

    def test_bbox_and_crop(self):
        w, h, rgb = solid(10, 10, (0, 0, 0))
        buf = bytearray(rgb)
        for y in range(2, 5):
            for x in range(3, 7):
                i = (y * w + x) * 3
                buf[i:i + 3] = b"\xff\xff\xff"
        box = xc.content_bbox(w, h, bytes(buf))
        self.assertEqual(box, (3, 2, 7, 5))
        cw, ch, crgb = xc.crop(w, h, bytes(buf), box)
        self.assertEqual((cw, ch), (4, 3))
        self.assertEqual(xc.image_stats(cw, ch, crgb)
                         ["non_background_fraction"], 1.0)

    def test_compare_identical_and_changed(self):
        a = solid(16, 16, (255, 255, 255))
        same = xc.compare(*a, *a)
        self.assertEqual(same["changed_fraction"], 0.0)
        self.assertEqual(same["changed_regions_4x4"], 0)
        buf = bytearray(a[2])
        for y in range(8):
            for x in range(8):
                i = (y * 16 + x) * 3
                buf[i:i + 3] = b"\x00\x00\x00"
        diff = xc.compare(*a, 16, 16, bytes(buf))
        self.assertAlmostEqual(diff["changed_fraction"], 0.25)
        self.assertGreaterEqual(diff["changed_regions_4x4"], 1)

    def test_compare_size_mismatch_is_full_change(self):
        diff = xc.compare(*solid(4, 4, (1, 2, 3)),
                          *solid(5, 4, (1, 2, 3)))
        self.assertFalse(diff["same_size"])
        self.assertEqual(diff["changed_fraction"], 1.0)

    def test_small_jitter_below_tolerance(self):
        a = solid(8, 8, (100, 100, 100))
        b = solid(8, 8, (110, 95, 105))
        self.assertEqual(xc.compare(*a, *b)["changed_fraction"], 0.0)

    def test_png_round_trip(self):
        w, h = 13, 9
        rgb = bytes((i * 37) % 256 for i in range(w * h * 3))
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "x.png")
            xc.write_png(path, w, h, rgb)
            self.assertEqual(xc.read_png(path), (w, h, rgb))


if __name__ == "__main__":
    unittest.main()
