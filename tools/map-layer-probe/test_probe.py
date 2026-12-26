#!/usr/bin/env python3
"""Synthetic-fixture tests for probe.py (issue #111)."""

import unittest

import probe


class ProbeTest(unittest.TestCase):
    def test_simplify_keeps_endpoints_and_drops_collinear(self):
        line = [(0, 0), (10, 0), (20, 0), (30, 5)]
        self.assertEqual(probe.simplify(line, 1.0),
                         [(0, 0), (20, 0), (30, 5)])

    def test_cap_polylines_respects_point_budget(self):
        lines = [[(0, 0), (1, 1)], [(0, 0), (1, 1), (2, 2)],
                 [(0, 0), (1, 1)]]
        kept = probe.cap_polylines(lines, 4)
        self.assertLessEqual(sum(len(line) for line in kept), 4)

    def test_contours_of_cone_are_closedish_and_bounded(self):
        size = 65
        grid = [[100 - ((x - 32) ** 2 + (y - 32) ** 2) ** 0.5
                 for x in range(size)] for y in range(size)]
        result = probe.contours(grid, 10, cell_m=10.0,
                                tolerance_m=2.0, max_points=600)
        self.assertGreater(result["raw_segments"], 0)
        self.assertGreater(len(result["kept"]), 0)
        self.assertLessEqual(
            sum(len(line) for line in result["kept"]), 600)

    def test_gsi_nodata_and_negative_elevation(self):
        rows = [[(128, 0, 0), (255, 255, 255), (0, 3, 232)]]
        self.assertEqual(probe.gsi_grid(rows), [[0.0, -0.01, 10.0]])

    def test_terrarium_decoding(self):
        # 100 m = R*256 + G + B/256 - 32768 with R=128, G=100, B=0.
        self.assertEqual(probe.terrarium_grid([[(128, 100, 0)]]),
                         [[100.0]])

    def test_synthetic_cases_fit_watch_memory(self):
        for case in probe.synthetic_cases():
            self.assertTrue(case["fits_memory"], case["case"])
            self.assertLessEqual(case["total_points"], 600, case["case"])


if __name__ == "__main__":
    unittest.main()
