#!/usr/bin/env python3
"""Map-layer size / contour probe (issue #111).

Standard library only. Two kinds of input:

* Synthetic representative cases (default): an urban grid, a
  mountain trail area with analytic terrain, and a long route
  corridor. Deterministic, no network, no personal data. These
  bound the watch payload / memory / drawing cost of each layer
  under the current protocol caps.
* Real elevation tiles (--terrarium-png / --gsi-png): decode one
  256x256 elevation PNG downloaded beforehand, generate contour
  polylines with marching squares, simplify them, and report the
  same numbers. Downloading is deliberately left to the caller so
  this tool never hammers a public endpoint in a loop.

Watch model (Instinct 2X, measured in issue #117): watchApp
memory limit 94,024 B. The payload stream is one flat array of
ints; a Monkey C Number array element is modelled as 4 B plus
array/object overhead, which is an estimate, not a measurement.
Transfer uses 480-int chunks (protocol v3); per-chunk wall time
on a real watch is dominated by Garmin Connect Mobile and is
reported as a range, not a promise.
"""

import argparse
import json
import math
import struct
import sys
import time
import zlib
from collections import defaultdict

WATCH_MEMORY_LIMIT = 94024
CHUNK_INTS = 480
# Current protocol caps (RoutePayload.kt / RouteData.mc).
MAX_ROAD_POINTS = 600
MAX_ROADS = 750
# Proposed layer budget used by this probe: every non-route layer
# together must fit in the road-underlay budget the watch already
# survives, unless a layer replaces the underlay.
LAYER_POINT_BUDGET = 600


def simplify(points, tolerance):
    """Douglas-Peucker, iterative. points: list[(x, y)] meters."""
    if len(points) < 3 or tolerance <= 0:
        return list(points)
    keep = [False] * len(points)
    keep[0] = keep[-1] = True
    stack = [(0, len(points) - 1)]
    while stack:
        lo, hi = stack.pop()
        ax, ay = points[lo]
        bx, by = points[hi]
        dx, dy = bx - ax, by - ay
        length = math.hypot(dx, dy)
        worst, worst_i = -1.0, -1
        for i in range(lo + 1, hi):
            px, py = points[i]
            if length == 0:
                dist = math.hypot(px - ax, py - ay)
            else:
                dist = abs(dy * px - dx * py + bx * ay - by * ax) / length
            if dist > worst:
                worst, worst_i = dist, i
        if worst > tolerance and worst_i > 0:
            keep[worst_i] = True
            stack.append((lo, worst_i))
            stack.append((worst_i, hi))
    return [p for p, k in zip(points, keep) if k]


def cap_polylines(lines, max_points, max_lines=MAX_ROADS):
    """Keep whole lines (in priority order) until the budget fills."""
    kept, used = [], 0
    for line in lines:
        if len(line) < 2 or len(kept) >= max_lines:
            continue
        if used + len(line) > max_points:
            continue
        kept.append(line)
        used += len(line)
    return kept


def stream_ints(route_points, lines):
    points = sum(len(line) for line in lines)
    return 6 + len(lines) + 2 * (route_points + points)


def payload_report(name, route_points, layers):
    """layers: dict name -> list of polylines (already simplified)."""
    report = {"case": name, "route_points": route_points, "layers": {}}
    total_lines = []
    for layer, lines in layers.items():
        points = sum(len(line) for line in lines)
        report["layers"][layer] = {
            "lines": len(lines),
            "points": points,
            "segments": sum(max(0, len(line) - 1) for line in lines),
        }
        total_lines.extend(lines)
    ints = stream_ints(route_points, total_lines)
    chunks = math.ceil(ints / CHUNK_INTS)
    report.update(
        total_lines=len(total_lines),
        total_points=sum(len(line) for line in total_lines),
        stream_ints=ints,
        chunks=chunks,
        # Flat int array at 4 B/int plus a generous fixed overhead
        # for the RouteData object, turn detector and view state.
        est_stream_bytes=ints * 4,
        est_watch_bytes=ints * 4 + 8192,
        watch_limit=WATCH_MEMORY_LIMIT,
        fits_memory=ints * 4 + 8192 < WATCH_MEMORY_LIMIT,
        # Real-watch chunk pacing is seconds per chunk (#47);
        # report a planning range only.
        transfer_seconds_range=[chunks * 1, chunks * 4],
    )
    return report


def draw_cost(lines, width_m=800.0, screen_px=176, repeats=20):
    """Time the projection/culling loop the watch runs per frame.

    Python timing does not predict Monkey C timing; the segment
    count after culling/collapse is the portable number.
    """
    meters_per_pixel = width_m / screen_px
    half = screen_px / 2
    drawn = 0
    started = time.perf_counter()
    for _ in range(repeats):
        drawn = 0
        for line in lines:
            prev = None
            for x, y in line:
                px = int(half + x / meters_per_pixel)
                py = int(half - y / meters_per_pixel)
                if prev is not None:
                    off = ((prev[0] < 0 and px < 0)
                           or (prev[0] >= screen_px and px >= screen_px)
                           or (prev[1] < 0 and py < 0)
                           or (prev[1] >= screen_px and py >= screen_px))
                    if not off and (px, py) != prev:
                        drawn += 1
                prev = (px, py)
    elapsed_ms = (time.perf_counter() - started) * 1000 / repeats
    return {"drawn_segments_at_800m": drawn,
            "python_projection_ms_per_frame": round(elapsed_ms, 3)}


# --- marching squares contours -------------------------------------------

def contour_segments(grid, interval, cell_m):
    """grid[y][x] elevations; returns segments in meters, origin
    at the grid center, y north. Linear interpolation on edges."""
    height = len(grid)
    width = len(grid[0])
    lo = min(min(row) for row in grid)
    hi = max(max(row) for row in grid)
    first = math.ceil(lo / interval) * interval
    segments = []
    for level in range(int(first), int(hi) + 1, int(interval)):
        for y in range(height - 1):
            for x in range(width - 1):
                corners = [
                    (x, y, grid[y][x]),
                    (x + 1, y, grid[y][x + 1]),
                    (x + 1, y + 1, grid[y + 1][x + 1]),
                    (x, y + 1, grid[y + 1][x]),
                ]
                crossings = []
                for i in range(4):
                    x0, y0, v0 = corners[i]
                    x1, y1, v1 = corners[(i + 1) % 4]
                    if (v0 < level <= v1) or (v1 < level <= v0):
                        t = (level - v0) / (v1 - v0)
                        crossings.append((x0 + t * (x1 - x0),
                                          y0 + t * (y1 - y0)))
                # 2 crossings: one segment. 4 (saddle): pair them
                # in edge order; good enough for a size probe.
                for i in range(0, len(crossings) - 1, 2):
                    a, b = crossings[i], crossings[i + 1]
                    segments.append((
                        ((a[0] - width / 2) * cell_m,
                         (height / 2 - a[1]) * cell_m),
                        ((b[0] - width / 2) * cell_m,
                         (height / 2 - b[1]) * cell_m),
                    ))
    return segments


def chain_segments(segments, snap_m=1.0):
    """Join segments sharing endpoints into polylines."""
    def key(point):
        return (round(point[0] / snap_m), round(point[1] / snap_m))

    by_endpoint = defaultdict(list)
    for index, (a, b) in enumerate(segments):
        by_endpoint[key(a)].append(index)
        by_endpoint[key(b)].append(index)
    used = [False] * len(segments)
    lines = []
    for index, (a, b) in enumerate(segments):
        if used[index]:
            continue
        used[index] = True
        line = [a, b]
        for at_head in (False, True):
            while True:
                end = line[0] if at_head else line[-1]
                nxt = None
                for cand in by_endpoint[key(end)]:
                    if not used[cand]:
                        nxt = cand
                        break
                if nxt is None:
                    break
                used[nxt] = True
                p, q = segments[nxt]
                far = q if key(p) == key(end) else p
                if at_head:
                    line.insert(0, far)
                else:
                    line.append(far)
        if len(line) >= 2:
            lines.append(line)
    # Longest first: when the budget cuts, major contours survive.
    lines.sort(key=lambda line: -len(line))
    return lines


def contours(grid, interval, cell_m, tolerance_m, max_points):
    segments = contour_segments(grid, interval, cell_m)
    lines = chain_segments(segments)
    simplified = [simplify(line, tolerance_m) for line in lines]
    simplified = [line for line in simplified if len(line) >= 2]
    return {
        "raw_segments": len(segments),
        "chained_lines": len(lines),
        "simplified_points": sum(len(line) for line in simplified),
        "kept": cap_polylines(simplified, max_points),
    }


# --- PNG elevation tiles (stdlib decoder) --------------------------------

def read_png_rgb(path):
    """Decode a non-interlaced 8-bit RGB/RGBA PNG to rows of (r,g,b)."""
    data = open(path, "rb").read()
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        raise ValueError("not a PNG")
    pos = 8
    width = height = bit_depth = color_type = interlace = None
    idat = b""
    while pos < len(data):
        length = struct.unpack(">I", data[pos:pos + 4])[0]
        kind = data[pos + 4:pos + 8]
        body = data[pos + 8:pos + 8 + length]
        if kind == b"IHDR":
            (width, height, bit_depth, color_type, _comp, _filt,
             interlace) = struct.unpack(">IIBBBBB", body)
        elif kind == b"IDAT":
            idat += body
        pos += 12 + length
    if bit_depth != 8 or color_type not in (2, 6) or interlace != 0:
        raise ValueError(
            f"unsupported PNG: depth={bit_depth} type={color_type} "
            f"interlace={interlace}")
    channels = 3 if color_type == 2 else 4
    raw = zlib.decompress(idat)
    stride = width * channels
    rows = []
    prev = bytearray(stride)
    offset = 0
    for _y in range(height):
        filter_type = raw[offset]
        offset += 1
        line = bytearray(raw[offset:offset + stride])
        offset += stride
        for i in range(stride):
            left = line[i - channels] if i >= channels else 0
            up = prev[i]
            up_left = prev[i - channels] if i >= channels else 0
            if filter_type == 1:
                line[i] = (line[i] + left) & 0xFF
            elif filter_type == 2:
                line[i] = (line[i] + up) & 0xFF
            elif filter_type == 3:
                line[i] = (line[i] + (left + up) // 2) & 0xFF
            elif filter_type == 4:
                p = left + up - up_left
                pa, pb, pc = abs(p - left), abs(p - up), abs(p - up_left)
                pred = left if pa <= pb and pa <= pc else (
                    up if pb <= pc else up_left)
                line[i] = (line[i] + pred) & 0xFF
            elif filter_type != 0:
                raise ValueError(f"bad PNG filter {filter_type}")
        rows.append([(line[i], line[i + 1], line[i + 2])
                     for i in range(0, stride, channels)])
        prev = line
    return rows


def terrarium_grid(rows):
    return [[r * 256 + g + b / 256 - 32768 for r, g, b in row]
            for row in rows]


def gsi_grid(rows):
    grid = []
    for row in rows:
        out = []
        for r, g, b in row:
            x = r * 65536 + g * 256 + b
            if x == 2 ** 23:
                out.append(0.0)  # nodata (sea etc.): treat as 0 m
            elif x > 2 ** 23:
                out.append((x - 2 ** 24) * 0.01)
            else:
                out.append(x * 0.01)
        grid.append(out)
    return grid


# --- synthetic representative cases ---------------------------------------

def urban_grid(half_m=400, spacing_m=40):
    """Dense city blocks: roads every spacing_m with a vertex at
    every other crossing, clipped to the surrounding-map box.
    At 40 m spacing an 800 m box holds about 41 lines per
    direction; the 600-point budget cuts the minor streets."""
    lines = []
    coords = list(range(-half_m, half_m + 1, spacing_m))
    along = list(range(-half_m, half_m + 1, spacing_m * 2))
    for c in coords:
        lines.append([(a, c) for a in along])
        lines.append([(c, a) for a in along])
    return lines


def mountain_terrain(size=129, extent_m=1600):
    """Analytic ridge + valley terrain, elevation in meters."""
    grid = []
    for iy in range(size):
        row = []
        y = (iy / (size - 1) - 0.5) * extent_m
        for ix in range(size):
            x = (ix / (size - 1) - 0.5) * extent_m
            ridge = 420 * math.exp(-((x - 0.35 * y) ** 2) / (2 * 260 ** 2))
            hill = 180 * math.exp(-((x + 420) ** 2 + (y - 300) ** 2)
                                  / (2 * 340 ** 2))
            row.append(120 + ridge + hill + 0.05 * y)
        grid.append(row)
    return grid, extent_m / (size - 1)


def corridor_roads(length_m=10000, spacing_m=200):
    """Roads crossing a long route corridor (250 m padding)."""
    lines = []
    for x in range(0, length_m + 1, spacing_m):
        lines.append([(x, -250), (x, 0), (x, 250)])
    lines.append([(0, -120), (length_m // 2, -120), (length_m, -120)])
    lines.append([(0, 120), (length_m // 2, 120), (length_m, 120)])
    return lines


def synthetic_cases():
    cases = []

    urban = cap_polylines(urban_grid(), LAYER_POINT_BUDGET)
    cases.append(payload_report(
        "urban surrounding map, 800m box, roads only", 0,
        {"roads": urban}))
    cases[-1]["draw"] = draw_cost(urban)

    grid, cell = mountain_terrain()
    contour_by_interval = {}
    for interval in (10, 20, 50):
        result = contours(grid, interval, cell, tolerance_m=5.0,
                          max_points=LAYER_POINT_BUDGET)
        contour_by_interval[str(interval)] = {
            k: v for k, v in result.items() if k != "kept"}
        contour_by_interval[str(interval)]["kept_points"] = sum(
            len(line) for line in result["kept"])
        contour_by_interval[str(interval)]["kept_lines"] = len(
            result["kept"])
    trails = [[(-700, -600), (-300, -200), (0, 100), (350, 450),
               (650, 700)]]
    kept20 = contours(grid, 20, cell, 5.0, 400)["kept"]
    cases.append(payload_report(
        "mountain 1600m box, trails + 20m contours (400pt budget)",
        0, {"trails": trails, "contours20m": kept20}))
    cases[-1]["contour_intervals"] = contour_by_interval
    cases[-1]["draw"] = draw_cost(trails + kept20)

    corridor = cap_polylines(corridor_roads(), MAX_ROAD_POINTS)
    cases.append(payload_report(
        "long route 10km corridor, route 200pt + roads", 200,
        {"roads": corridor}))
    cases[-1]["draw"] = draw_cost(corridor)

    # Everything on at once in the mountain box: the layer budget
    # is shared, so this is the worst case the watch must survive.
    everything = cap_polylines(
        trails + kept20 + urban_grid(half_m=800, spacing_m=200),
        LAYER_POINT_BUDGET)
    cases.append(payload_report(
        "mountain box, all layers sharing 600pt budget", 0,
        {"all": everything}))
    cases[-1]["draw"] = draw_cost(everything)
    return cases


def tile_case(path, kind, zoom, lat_deg, intervals, crop_m=0, tolerance_m=5.0):
    rows = read_png_rgb(path)
    grid = terrarium_grid(rows) if kind == "terrarium" else gsi_grid(rows)
    # Web-mercator ground size of one tile pixel.
    tile_m = (40075016.686 * math.cos(math.radians(lat_deg))
              / (2 ** zoom))
    cell_m = tile_m / len(rows[0])
    if crop_m and crop_m < tile_m:
        keep = max(8, int(len(rows[0]) * crop_m / tile_m))
        start = (len(rows[0]) - keep) // 2
        grid = [row[start:start + keep] for row in grid[start:start + keep]]
        tile_m = keep * cell_m
    elevations = [v for row in grid for v in row]
    result = {
        "file": path, "kind": kind, "zoom": zoom,
        "tile_ground_m": round(tile_m), "cell_m": round(cell_m, 2),
        "elevation_min_m": round(min(elevations), 1),
        "elevation_max_m": round(max(elevations), 1),
        "intervals": {},
    }
    for interval in intervals:
        contour = contours(grid, interval, cell_m, tolerance_m=tolerance_m,
                           max_points=LAYER_POINT_BUDGET)
        kept = contour.pop("kept")
        contour["kept_points"] = sum(len(line) for line in kept)
        contour["kept_lines"] = len(kept)
        contour["payload"] = payload_report(
            f"{kind} z{zoom} contours {interval}m", 0,
            {"contours": kept})
        contour["draw"] = draw_cost(kept)
        result["intervals"][str(interval)] = contour
    return result


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--terrarium-png", action="append", default=[])
    parser.add_argument("--gsi-png", action="append", default=[])
    parser.add_argument("--zoom", type=int, default=14)
    parser.add_argument("--lat", type=float, default=35.6)
    parser.add_argument("--intervals", default="10,20,50")
    parser.add_argument("--crop-m", type=float, default=0,
                        help="crop tile center to this ground size")
    parser.add_argument("--tolerance-m", type=float, default=5.0)
    args = parser.parse_args(argv)
    intervals = [int(v) for v in args.intervals.split(",") if v]
    output = {"synthetic": synthetic_cases(), "tiles": []}
    for path in args.terrarium_png:
        output["tiles"].append(
            tile_case(path, "terrarium", args.zoom, args.lat, intervals, args.crop_m, args.tolerance_m))
    for path in args.gsi_png:
        output["tiles"].append(
            tile_case(path, "gsi", args.zoom, args.lat, intervals, args.crop_m, args.tolerance_m))
    json.dump(output, sys.stdout, indent=1, ensure_ascii=False)
    print()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
