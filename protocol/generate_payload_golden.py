#!/usr/bin/env python3
"""Generate the payload v2 golden fixture shared by both test suites.

Issue #40: the Android encoder (RoutePayload.kt) and the watch
receiver (RouteReceiver.mc / RouteData.mc) used to be tested only
against their own hand-built data, so a wire-format drift on one
side would still pass both suites. This script pins one fixed
transfer that both sides must agree on, byte for byte:

- protocol/payload-v2-golden.txt is the canonical fixture. The
  Android unit test (RoutePayloadGoldenTest.kt) reads it directly
  and asserts RoutePayload.encode() reproduces its chunks exactly
  for the documented input geometry.
- watch/source/PayloadGoldenFixture.mc is a generated copy of the
  same ints, because Monkey C tests running in the simulator
  cannot read repository files. RouteReceiverTest.mc feeds those
  chunks to RouteReceiver and asserts the reassembled route,
  roads and activity code.

The integer computation below mirrors RoutePayload.encode()
(meters east/north of the origin, round half up like Kotlin's
Double.roundToInt). It is intentionally a second implementation:
if it and the Kotlin encoder ever disagree, the Android golden
test fails, which is the point. The watch test then proves the
watch accepts exactly the ints the phone produces.

Usage:
    python3 protocol/generate_payload_golden.py           # rewrite both files
    python3 protocol/generate_payload_golden.py --check   # fail if either drifted

To change the fixture (e.g. a protocol v3), edit the input
geometry here and in RoutePayloadGoldenTest.kt, re-run this
script, and update the literal expectations in
RouteReceiverTest.mc. Review the regenerated diff like any other
wire-format change.
"""

import math
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
TXT_PATH = REPO_ROOT / "protocol" / "payload-v2-golden.txt"
MC_PATH = REPO_ROOT / "watch" / "source" / "PayloadGoldenFixture.mc"

# --- Fixed input geometry (mirrored in RoutePayloadGoldenTest.kt) ---
# Origin near Kanamachi, Tokyo, same as the existing tests/sample.
ORIGIN_LAT = 35.7638
ORIGIN_LON = 139.8698
ROUTE_POINT_COUNT = 120
ROAD_LENGTHS = [40, 37, 42, 35, 46]  # 200 road points in total
DISTANCE_METERS_INPUT = 5432.1  # encoder rounds to 5432
TRANSFER_ID = 40
ACTIVITY_CODE = 3  # ActivityType.TRAIL_RUN / ActivityRecorder CODE_TRAIL_RUN
VERSION = 2
CHUNK_INTS = 240


def route_points():
    points = []
    for i in range(ROUTE_POINT_COUNT):
        lat = ORIGIN_LAT + i * 0.0001 + ((i * 7) % 5) * 0.00001
        lon = ORIGIN_LON + i * 0.00012 + ((i * 3) % 4) * 0.00001
        points.append((lat, lon))
    return points


def roads():
    all_roads = []
    for r, length in enumerate(ROAD_LENGTHS):
        points = []
        for j in range(length):
            lat = ORIGIN_LAT - 0.002 + r * 0.001 + j * 0.00012
            lon = ORIGIN_LON - 0.0015 + r * 0.0007 + j * 0.00005 - (j % 4) * 0.00001
            points.append((lat, lon))
        all_roads.append(points)
    return all_roads


def round_half_up(value):
    """Kotlin Double.roundToInt(): nearest, ties toward +infinity.

    Also guards the fixture against values landing so close to a
    .5 boundary that a 1-ulp difference between this script's libm
    cos() and the JVM's Math.cos() could flip the rounded int.
    """
    margin = abs((value - math.floor(value)) - 0.5)
    if margin < 1e-6:
        raise ValueError(f"value {value!r} too close to a rounding boundary")
    return math.floor(value + 0.5)


def encode_stream():
    """Mirror of RoutePayload.encode()'s flat int stream."""
    route = route_points()
    road_list = roads()
    meters_per_deg_lat = 111320.0
    meters_per_deg_lon = meters_per_deg_lat * max(
        math.cos(math.radians(ORIGIN_LAT)), 0.01
    )

    def xy(point):
        lat, lon = point
        return (
            round_half_up((lon - ORIGIN_LON) * meters_per_deg_lon),
            round_half_up((lat - ORIGIN_LAT) * meters_per_deg_lat),
        )

    road_point_count = sum(len(road) for road in road_list)
    stream = [
        len(route),
        len(road_list),
        road_point_count,
        round_half_up(DISTANCE_METERS_INPUT),
        round_half_up(ORIGIN_LAT * 1_000_000),
        round_half_up(ORIGIN_LON * 1_000_000),
    ]
    stream.extend(len(road) for road in road_list)
    for point in route:
        stream.extend(xy(point))
    for road in road_list:
        for point in road:
            stream.extend(xy(point))
    return stream


def encode_chunks(stream):
    total_chunks = (len(stream) + CHUNK_INTS - 1) // CHUNK_INTS
    chunks = []
    for index in range(total_chunks):
        part = stream[index * CHUNK_INTS:(index + 1) * CHUNK_INTS]
        header = [VERSION, TRANSFER_ID, index, total_chunks,
                  len(stream), ACTIVITY_CODE]
        chunks.append(header + part)
    return chunks


def render_txt(stream, chunks):
    lines = [
        "# Payload v2 golden fixture (issue #40). DO NOT EDIT BY HAND:",
        "# regenerate with protocol/generate_payload_golden.py.",
        "#",
        "# One fixed phone -> watch transfer that both test suites pin:",
        "# RoutePayloadGoldenTest.kt asserts the Android encoder produces",
        "# exactly these chunks for the input below, and the watch Run No",
        "# Evil tests feed the same ints (via the generated",
        "# watch/source/PayloadGoldenFixture.mc) to RouteReceiver and",
        "# assert the reassembled route, roads and activity code.",
        "#",
        "# Input geometry (origin 35.7638, 139.8698 near Kanamachi):",
        "#   route i in 0..119:",
        "#     lat = 35.7638 + i*0.0001 + ((i*7) % 5)*0.00001",
        "#     lon = 139.8698 + i*0.00012 + ((i*3) % 4)*0.00001",
        "#   roads r in 0..4, lengths 40/37/42/35/46, point j:",
        "#     lat = 35.7638 - 0.002 + r*0.001 + j*0.00012",
        "#     lon = 139.8698 - 0.0015 + r*0.0007 + j*0.00005",
        "#           - (j % 4)*0.00001",
        "#   distanceMeters input 5432.1 (rounds to 5432),",
        "#   transferId 40, activity TRAIL_RUN (code 3).",
        "# Road highway labels are not part of the wire format.",
        "#",
        "# Chunk format: [version, transferId, chunkIndex, totalChunks,",
        "# totalInts, activityCode, stream ints...] with at most 240",
        "# stream ints per chunk. Stream format: see RoutePayload.kt.",
        f"version {VERSION}",
        f"transferId {TRANSFER_ID}",
        f"activityCode {ACTIVITY_CODE}",
        f"routePointCount {stream[0]}",
        f"roadCount {stream[1]}",
        f"roadPointCount {stream[2]}",
        f"distanceMeters {stream[3]}",
        f"totalInts {len(stream)}",
        f"chunkCount {len(chunks)}",
    ]
    for index, chunk in enumerate(chunks):
        lines.append(f"chunk {index}: " + " ".join(str(v) for v in chunk))
    return "\n".join(lines) + "\n"


def render_mc_array(values, indent):
    lines = []
    for start in range(0, len(values), 12):
        part = ", ".join(str(v) for v in values[start:start + 12])
        suffix = "," if start + 12 < len(values) else ""
        lines.append(f"{indent}{part}{suffix}")
    return lines


def render_mc(stream, chunks):
    lines = [
        "import Toybox.Lang;",
        "",
        "// GENERATED by protocol/generate_payload_golden.py from the",
        "// canonical fixture protocol/payload-v2-golden.txt (issue",
        "// #40). Do not edit by hand; Monkey C tests cannot read",
        "// repository files in the simulator, so the same ints the",
        "// Android encoder is pinned to are embedded here for",
        "// RouteReceiverTest.mc. Regenerate and review the diff",
        "// whenever the wire format changes intentionally.",
        "//",
        "// The (:test) annotation keeps this class (and its ~1300",
        "// ints) out of normal builds; without it the sideloaded",
        "// .prg grows by about 18 KB of test-only data.",
        "(:test)",
        "class PayloadGoldenFixture {",
        "    // The full chunk messages, headers included, in send",
        "    // order.",
        "    static function chunks() as Array<Array<Number>> {",
        "        return [",
    ]
    for index, chunk in enumerate(chunks):
        lines.append("            [")
        lines.extend(render_mc_array(chunk, "                "))
        lines.append("            ]" + ("," if index + 1 < len(chunks) else ""))
    lines.extend([
        "        ] as Array<Array<Number>>;",
        "    }",
        "",
        "    // The flat stream the chunks reassemble into (chunk",
        "    // payloads concatenated).",
        "    static function stream() as Array<Number> {",
        "        return [",
    ])
    lines.extend(render_mc_array(stream, "            "))
    lines.extend([
        "        ] as Array<Number>;",
        "    }",
        "",
        "    // Whole-stream comparison after receipt. Lives here so",
        "    // no non-test code references this (:test) class.",
        "    static function streamMatches(data as RouteData)",
        "            as Boolean {",
        "        var expected = stream();",
        "        if (data.stream.size() != expected.size()) {",
        "            return false;",
        "        }",
        "        for (var i = 0; i < expected.size(); i += 1) {",
        "            if (data.stream[i] != expected[i]) {",
        "                return false;",
        "            }",
        "        }",
        "        return true;",
        "    }",
        "}",
    ])
    return "\n".join(lines) + "\n"


def main():
    stream = encode_stream()
    chunks = encode_chunks(stream)
    outputs = [(TXT_PATH, render_txt(stream, chunks)),
               (MC_PATH, render_mc(stream, chunks))]
    if "--check" in sys.argv[1:]:
        drifted = [str(path) for path, content in outputs
                   if not path.exists()
                   or path.read_text(encoding="utf-8") != content]
        if drifted:
            print("golden fixture drifted, regenerate with "
                  "protocol/generate_payload_golden.py:", file=sys.stderr)
            for path in drifted:
                print(f"  {path}", file=sys.stderr)
            return 1
        print("golden fixture up to date")
        return 0
    for path, content in outputs:
        path.write_text(content, encoding="utf-8")
        print(f"wrote {path.relative_to(REPO_ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
