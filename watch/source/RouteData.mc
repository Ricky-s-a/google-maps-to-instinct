import Toybox.Lang;
import Toybox.Math;

// A route plus road underlay, or a route-less surrounding map
// (issue #107), in the phone -> watch wire format (protocol
// version 3, see RoutePayload.kt on the Android side; version 1
// chunks are still accepted, with no recording).
//
// routePointCount == 0 means surrounding-map mode: there is no
// route, no next turn and no remaining distance. The origin is
// the map center (the phone's location when it fetched the
// roads) and distanceMeters carries the coverage radius in
// meters instead of a route distance, so the view can tell when
// the current position has left the fetched area. An older watch
// app rejects route-less streams (its routePointCount >= 2 check
// fails) and acknowledges -1, so update the watch app first.
//
// Everything lives in one flat Array<Number> stream to keep memory
// and allocation low on the 96 KB watch-app budget:
//
//   [routePointCount, roadCount, roadPointCount, distanceMeters,
//    originLatMicrodegrees, originLonMicrodegrees,
//    roadLengths..., routeXY..., roadXY...]
//
// Coordinates are integer meters east (x) / north (y) of the origin,
// which is the first route point. Drawing and turn detection work
// directly in meters; only the GPS fix is converted from lat/lon.
class RouteData {
    const STREAM_HEADER_INTS = 6;
    const MAX_ROUTE_POINTS = 500;
    const MAX_ROADS = 750;
    const MAX_ROAD_POINTS = 1500;
    const MAX_COORDINATE_METERS = 1000000;

    var stream as Array<Number>;
    var routePointCount as Number;
    var roadCount as Number;
    var roadPointCount as Number;
    var distanceMeters as Number;
    var originLatMicrodegrees as Number;
    var originLonMicrodegrees as Number;
    // Activity to record while navigating (issue #23): an
    // ActivityRecorder CODE_* value from the chunk header, 0 for
    // no recording. Not part of the stream itself.
    var activityCode as Number = 0;
    // Stream index of the first route XY pair / first road XY pair.
    var routeOffset as Number;
    var roadsOffset as Number;
    // Route bounding-box center and radius in meters, cached for the
    // GPS-vs-route centering decision in RouteView.
    var centerX as Float;
    var centerY as Float;
    var radiusMeters as Float;

    function initialize(streamIn as Array<Number>) {
        stream = streamIn;
        routePointCount = stream[0];
        roadCount = stream[1];
        roadPointCount = stream[2];
        distanceMeters = stream[3];
        originLatMicrodegrees = stream[4];
        originLonMicrodegrees = stream[5];
        routeOffset = RouteData.STREAM_HEADER_INTS + roadCount;
        roadsOffset = routeOffset + routePointCount * 2;

        // Bounding box over the route points, or over the road
        // points in surrounding-map mode, or empty (0, 0).
        var pointCount = routePointCount > 0
            ? routePointCount : roadPointCount;
        var pointOffset = routePointCount > 0
            ? routeOffset : roadsOffset;
        if (pointCount == 0) {
            centerX = 0.0;
            centerY = 0.0;
            radiusMeters = 0.0;
            return;
        }
        var minX = stream[pointOffset];
        var maxX = minX;
        var minY = stream[pointOffset + 1];
        var maxY = minY;
        for (var i = 1; i < pointCount; i += 1) {
            var x = stream[pointOffset + i * 2];
            var y = stream[pointOffset + i * 2 + 1];
            if (x < minX) { minX = x; }
            if (x > maxX) { maxX = x; }
            if (y < minY) { minY = y; }
            if (y > maxY) { maxY = y; }
        }
        centerX = (minX + maxX) / 2.0;
        centerY = (minY + maxY) / 2.0;
        var halfWidth = (maxX - minX) / 2.0;
        var halfHeight = (maxY - minY) / 2.0;
        radiusMeters = Math.sqrt(halfWidth * halfWidth
                                 + halfHeight * halfHeight).toFloat();
    }

    // True when this payload carries a route to navigate;
    // false for a surrounding map (issue #107) and for the
    // empty initial state.
    function hasRoute() as Boolean {
        return routePointCount >= 2;
    }

    // Coverage radius of a surrounding map in meters (the
    // distanceMeters field, reused in route-less mode).
    function mapRadiusMeters() as Number {
        return hasRoute() ? 0 : distanceMeters;
    }

    function routeX(index as Number) as Number {
        return stream[routeOffset + index * 2];
    }

    function routeY(index as Number) as Number {
        return stream[routeOffset + index * 2 + 1];
    }

    function roadLength(roadIndex as Number) as Number {
        return stream[RouteData.STREAM_HEADER_INTS + roadIndex];
    }

    // The same route walked backwards (issue #115): route
    // points in reverse order, with the coordinate origin moved
    // to the old goal (the new start) so the first point is
    // again (0, 0) and GPS conversion stays consistent. Road
    // points keep their order and shift by the same amount;
    // counts, distance and activity code carry over. Works for
    // any route the watch holds, shared or GPX. A route-less
    // surrounding map has nothing to reverse and returns
    // itself. Reversing twice restores the exact integer
    // points; the origin returns within a couple of
    // microdegrees (the meters->degrees rounding), about 0.2m.
    function reversed() as RouteData {
        if (!hasRoute()) {
            return self;
        }
        var goalX = routeX(routePointCount - 1);
        var goalY = routeY(routePointCount - 1);
        var out = new Array<Number>[stream.size()];
        out[0] = routePointCount;
        out[1] = roadCount;
        out[2] = roadPointCount;
        out[3] = distanceMeters;
        var originLat = originLatMicrodegrees / 1000000.0;
        out[4] = originLatMicrodegrees
            + roundToNumber(goalY / 111320.0 * 1000000.0);
        out[5] = originLonMicrodegrees
            + roundToNumber(goalX
                / (111320.0
                   * Math.cos(originLat * Math.PI / 180.0))
                * 1000000.0);
        for (var r = 0; r < roadCount; r += 1) {
            out[RouteData.STREAM_HEADER_INTS + r] = roadLength(r);
        }
        for (var i = 0; i < routePointCount; i += 1) {
            var source = routePointCount - 1 - i;
            out[routeOffset + i * 2] = routeX(source) - goalX;
            out[routeOffset + i * 2 + 1] = routeY(source) - goalY;
        }
        for (var k = 0; k < roadPointCount; k += 1) {
            out[roadsOffset + k * 2]
                = stream[roadsOffset + k * 2] - goalX;
            out[roadsOffset + k * 2 + 1]
                = stream[roadsOffset + k * 2 + 1] - goalY;
        }
        var result = new RouteData(out);
        result.activityCode = activityCode;
        return result;
    }

    // Round to the nearest integer, halves away from zero
    // (toNumber truncates toward zero).
    static function roundToNumber(value as Float) as Number {
        return value >= 0.0
            ? (value + 0.5).toNumber()
            : (value - 0.5).toNumber();
    }

    // Validates an assembled stream and wraps it, or returns null.
    // The caps mirror the Android encoder and protect watch memory
    // against a malformed or hostile payload. Literals are used
    // because static functions cannot read the class consts above:
    // header 6 ints, at most 500 route points, 750 roads, 1500
    // road points, coordinates within 1000000 m of the origin.
    static function fromStream(streamIn as Array<Number>) as RouteData? {
        if (streamIn.size() < 6) {
            return null;
        }
        var routePoints = streamIn[0];
        var roads = streamIn[1];
        var roadPoints = streamIn[2];
        var distance = streamIn[3];
        var originLat = streamIn[4];
        var originLon = streamIn[5];
        // 0 route points is surrounding-map mode (issue #107);
        // 1 point is never valid.
        if (routePoints == 1 || routePoints < 0 || routePoints > 500
                || roads < 0 || roads > 750
                || roadPoints < 0 || roadPoints > 1500
                || distance < 0
                || originLat < -90000000 || originLat > 90000000
                || originLon < -180000000 || originLon > 180000000) {
            return null;
        }
        var expectedSize = 6 + roads
            + (routePoints + roadPoints) * 2;
        if (streamIn.size() != expectedSize) {
            return null;
        }
        var lengthSum = 0;
        for (var r = 0; r < roads; r += 1) {
            var length = streamIn[6 + r];
            if (length < 2 || length > 1500) {
                return null;
            }
            lengthSum += length;
        }
        if (lengthSum != roadPoints) {
            return null;
        }
        for (var i = 6 + roads; i < streamIn.size(); i += 1) {
            var value = streamIn[i];
            if (value < -1000000
                    || value > 1000000) {
                return null;
            }
        }
        return new RouteData(streamIn);
    }

    // Empty initial state (issue #107): no route and no map yet.
    // The view shows a "no route" prompt instead of a sample
    // route that could be mistaken for a real one. Origin 0, 0
    // is not a real place here; the view must not convert GPS
    // fixes against it until hasData is true.
    static function empty() as RouteData {
        return new RouteData([0, 0, 0, 0, 0, 0]);
    }

    // Built-in sample near Kanamachi, Tokyo, kept as a test
    // fixture only (issue #107 removed it from the display).
    // Same geometry as the
    // original lat/lon prototype, converted to meters from the
    // route start (35.7638, 139.8698): 7 route points, 10 roads of
    // 3 points each, 984 m.
    static function sample() as RouteData {
        return new RouteData([
            7, 10, 30, 984, 35763800, 139869800,
            3, 3, 3, 3, 3, 3, 3, 3, 3, 3,
            // Route XY
            0, 0, 126, 78, 181, 234, 334, 289, 388, 445, 560, 490, 614, 646,
            // Road XY (north-south, east-west, one diagonal)
            -72, -145, -45, 245, -18, 802,
            108, -145, 135, 245, 163, 802,
            307, -145, 334, 245, 361, 802,
            488, -145, 515, 245, 542, 802,
            668, -145, 696, 245, 723, 802,
            -208, 45, 244, 78, 786, 111,
            -208, 245, 244, 278, 786, 312,
            -208, 445, 244, 479, 786, 512,
            -208, 646, 244, 679, 786, 712,
            741, -111, 361, 267, 0, 746
        ]);
    }
}
