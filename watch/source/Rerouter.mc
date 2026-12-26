import Toybox.Lang;
import Toybox.Math;

// Automatic rerouting (issue #12): when the off-route detector
// (issue #109) confirms an excursion, the watch asks the Google
// Routes API directly for a new route from the current position
// to the original destination (Communications.makeWebRequest,
// verified in issue #117: POST + custom headers + JSON body,
// ~1 KB response with a minimal field mask) and swaps the held
// route for the answer. No phone round-trip is involved, so the
// unreliable watch -> phone notification path (issue #24) is
// not a dependency; the phone only provisions the API key.
//
// Key handling (issue #119, ADR-0008): the Android companion
// sends a dedicated Routes-only key in a separate phone-app
// message (type 4, character codes) bound to the route transfer
// id. The watch keeps it in memory only -- never in Storage,
// app settings, logs or the route payload -- and it dies with
// the app, exactly like the route itself. Without a key,
// rerouting is disabled and the off-route banner plus manual
// re-share remain the fallback.
//
// This file is the pure logic: attempt policy (cooldown,
// backoff, caps), request/response shapes, polyline decoding,
// simplification and building the replacement RouteData. The
// network call and view state live in RouteView.
class ReroutePolicy {
    // Minimum gap between attempts, success or failure, so a
    // flapping off-route state cannot burn quota.
    const COOLDOWN_MS = 60000;
    // Attempts per excursion; after this the banner stays and
    // the user re-shares manually or walks back to the route.
    const MAX_ATTEMPTS = 5;
    // Failure backoff doubles from the cooldown, capped here.
    const MAX_BACKOFF_MS = 300000;
    // A retry (not the first attempt) also needs this much
    // movement from the previous attempt position, so standing
    // still off route does not re-ask for the same route.
    const RETRY_MOVE_METERS = 30.0;

    private var _inFlight as Boolean = false;
    private var _attempts as Number = 0;
    private var _failures as Number = 0;
    private var _nextAllowedMs as Number = 0;
    private var _lastAttemptX as Float = 0.0;
    private var _lastAttemptY as Float = 0.0;
    private var _hasAttemptPosition as Boolean = false;

    function initialize() {
    }

    function isInFlight() as Boolean {
        return _inFlight;
    }

    function attempts() as Number {
        return _attempts;
    }

    // New phone route (or reversed route): forget everything,
    // including a request still in flight for the old route.
    // Its late response is discarded by the caller checking
    // isInFlight before applying.
    function reset() as Void {
        _inFlight = false;
        _attempts = 0;
        _failures = 0;
        _nextAllowedMs = 0;
        _hasAttemptPosition = false;
    }

    // Back on the held route: the excursion is over, so the
    // attempt budget refills for the next one. A request still
    // in flight is abandoned (its response would replace a
    // route the user has already rejoined). The cooldown clock
    // is kept, so oscillating across the threshold cannot
    // produce a request per oscillation.
    function onBackOnRoute() as Void {
        _inFlight = false;
        _attempts = 0;
        _failures = 0;
        _hasAttemptPosition = false;
    }

    function shouldAttempt(nowMs as Number, xMeters as Float,
                           yMeters as Float) as Boolean {
        if (_inFlight || _attempts >= MAX_ATTEMPTS) {
            return false;
        }
        if (nowMs < _nextAllowedMs) {
            return false;
        }
        if (_attempts > 0 && _hasAttemptPosition) {
            var dx = xMeters - _lastAttemptX;
            var dy = yMeters - _lastAttemptY;
            if (Math.sqrt(dx * dx + dy * dy) < RETRY_MOVE_METERS) {
                return false;
            }
        }
        return true;
    }

    function markStarted(nowMs as Number, xMeters as Float,
                         yMeters as Float) as Void {
        _inFlight = true;
        _attempts += 1;
        _lastAttemptX = xMeters;
        _lastAttemptY = yMeters;
        _hasAttemptPosition = true;
        _nextAllowedMs = nowMs + COOLDOWN_MS;
    }

    function markFailed(nowMs as Number) as Void {
        _inFlight = false;
        _failures += 1;
        var backoff = COOLDOWN_MS;
        for (var i = 1; i < _failures; i += 1) {
            backoff *= 2;
            if (backoff >= MAX_BACKOFF_MS) {
                backoff = MAX_BACKOFF_MS;
                break;
            }
        }
        _nextAllowedMs = nowMs + backoff;
    }

    // The new route replaces the old one; the next excursion
    // starts with a full budget. The cooldown from the
    // successful attempt is kept.
    function markSucceeded() as Void {
        _inFlight = false;
        _attempts = 0;
        _failures = 0;
        _hasAttemptPosition = false;
    }
}

// A validated Routes response (see Rerouter.parseResponse).
// A small class instead of a mixed-type array: Array<Object>
// returns made the monkeyc type checker explode.
class RerouteResponse {
    var distanceMeters as Number;
    var encodedPolyline as String;

    function initialize(distance as Number, encoded as String) {
        distanceMeters = distance;
        encodedPolyline = encoded;
    }
}

// A parsed key-provisioning message (see
// Rerouter.parseKeyMessage); key is empty for a clear.
class RerouteKeyProvision {
    var transferId as Number;
    var key as String;

    function initialize(transfer as Number, keyIn as String) {
        transferId = transfer;
        key = keyIn;
    }
}

// Stateless helpers for the Routes request/response and the
// key-provisioning message. Static functions cannot read class
// consts, so limits are literals with comments, as elsewhere.
class Rerouter {
    // Phone-app message type for key provisioning (issue
    // #119). Route chunks use versions 1-3 as their first
    // element, so an older watch app rejects a type 4 message
    // in its version check and route reception is unaffected.
    const KEY_MESSAGE_TYPE = 4;

    // Routes travel mode for an activity code, mirroring
    // ActivityType.routesTravelMode on the Android side
    // (6 cycling, 7 motorbike via DRIVE, everything else
    // walking).
    static function travelModeForActivityCode(code as Number)
            as String {
        if (code == 6) { return "BICYCLE"; }
        if (code == 7) { return "DRIVE"; }
        return "WALK";
    }

    // Latitude/longitude in microdegrees of a point given in
    // meters east/north of an origin, the inverse of
    // RouteView's GPS conversion (equirectangular, 111320 m
    // per degree). Returns [latMicrodegrees, lonMicrodegrees].
    static function latLonMicroFromMeters(
            originLatMicro as Number, originLonMicro as Number,
            xMeters as Float, yMeters as Float)
            as Array<Number> {
        var originLat = originLatMicro / 1000000.0;
        var latMicro = originLatMicro
            + RouteData.roundToNumber(
                (yMeters / 111320.0 * 1000000.0).toFloat());
        var lonMicro = originLonMicro
            + RouteData.roundToNumber(
                xMeters.toFloat()
                / (111320.0
                   * Math.cos(originLat * Math.PI / 180.0))
                * 1000000.0);
        return [latMicro, lonMicro];
    }

    // Compute Routes request body, same shape the Android
    // companion sends (GoogleRoutesRouter.buildRequestBody).
    // The API key travels in a header, never in this body, so
    // the body is safe to log or assert in tests.
    static function buildRequestParams(
            originLatMicro as Number, originLonMicro as Number,
            destinationLatMicro as Number,
            destinationLonMicro as Number,
            travelMode as String) as Dictionary {
        return {
            "origin" => {
                "location" => {
                    "latLng" => {
                        "latitude" => originLatMicro / 1000000.0,
                        "longitude" => originLonMicro / 1000000.0
                    }
                }
            },
            "destination" => {
                "location" => {
                    "latLng" => {
                        "latitude" =>
                            destinationLatMicro / 1000000.0,
                        "longitude" =>
                            destinationLonMicro / 1000000.0
                    }
                }
            },
            "travelMode" => travelMode,
            "polylineQuality" => "HIGH_QUALITY",
            "units" => "METRIC"
        };
    }

    // Minimal field mask: distance, duration and the encoded
    // polyline only, keeping the response near 1 KB (#117).
    static function fieldMask() as String {
        return "routes.distanceMeters,routes.duration,"
            + "routes.polyline.encodedPolyline";
    }

    // Validates a makeWebRequest callback payload. Returns
    // a RerouteResponse or null for any
    // failure: non-200 code, non-dictionary body, no routes,
    // missing/empty polyline, or a zero-length route (already
    // at the destination; replacing the route with nothing
    // would lose guidance). The caller keeps the old route on
    // null. Types are checked defensively because the body is
    // whatever the network returned.
    // The caller passes only dictionary bodies (the
    // makeWebRequest callback's String/Null cases are
    // failures handled before this call).
    static function parseResponse(responseCode as Number,
                                  data as Dictionary)
            as RerouteResponse? {
        if (responseCode != 200) {
            return null;
        }
        var routes = data["routes"];
        if (!(routes instanceof Array)
                || (routes as Array).size() == 0) {
            return null;
        }
        var route = (routes as Array)[0];
        if (!(route instanceof Dictionary)) {
            return null;
        }
        var routeDict = route as Dictionary;
        var distance = routeDict["distanceMeters"];
        var polyline = routeDict["polyline"];
        if (!(distance instanceof Number)
                || !(polyline instanceof Dictionary)) {
            return null;
        }
        var encoded = (polyline as Dictionary)["encodedPolyline"];
        if (!(encoded instanceof String)
                || (encoded as String).length() == 0
                || (distance as Number) <= 0) {
            return null;
        }
        return new RerouteResponse(distance as Number,
                                   encoded as String);
    }

    // Decodes a Google encoded polyline (precision 5) into
    // flat integer meters [x0, y0, x1, y1, ...] east/north of
    // the given origin. Returns null on malformed input or
    // when the route is implausibly large for the watch
    // (encoded length over 8000 chars or over 2000 points;
    // the caller then keeps the old route instead of risking
    // the 96 KB memory budget). Consecutive duplicate points
    // are dropped.
    static function decodePolylineToMeters(
            encoded as String,
            originLatMicro as Number,
            originLonMicro as Number) as Array<Number>? {
        var length = encoded.length();
        if (length == 0 || length > 8000) {
            return null;
        }
        var chars = encoded.toCharArray();
        var originLat = originLatMicro / 1000000.0;
        var metersPerDegLon = 111320.0
            * Math.cos(originLat * Math.PI / 180.0);
        var points = [] as Array<Number>;
        var index = 0;
        var latE5 = 0;
        var lonE5 = 0;
        while (index < length) {
            var latDelta = decodeDelta(chars, index, length);
            if (latDelta == null) { return null; }
            index = (latDelta as Array<Number>)[1];
            latE5 += (latDelta as Array<Number>)[0];
            var lonDelta = decodeDelta(chars, index, length);
            if (lonDelta == null) { return null; }
            index = (lonDelta as Array<Number>)[1];
            lonE5 += (lonDelta as Array<Number>)[0];
            if (latE5 < -9000000 || latE5 > 9000000
                    || lonE5 < -18000000 || lonE5 > 18000000) {
                return null;
            }
            var x = RouteData.roundToNumber(
                ((lonE5 / 100000.0 - originLonMicro / 1000000.0)
                 * metersPerDegLon).toFloat());
            var y = RouteData.roundToNumber(
                (latE5 / 100000.0 - originLat) * 111320.0);
            var count = points.size() / 2;
            if (count == 0 || points[count * 2 - 2] != x
                    || points[count * 2 - 1] != y) {
                points.add(x);
                points.add(y);
                if (points.size() / 2 > 2000) {
                    return null;
                }
            }
        }
        if (points.size() < 4) {
            return null;
        }
        return points;
    }

    // One signed delta from an encoded polyline at index.
    // Returns [delta, nextIndex] or null when truncated or a
    // character is outside the encoding range (63..126).
    private static function decodeDelta(
            chars as Array<Char>, index as Number,
            length as Number) as Array<Number>? {
        var result = 0;
        var shift = 0;
        var i = index;
        while (true) {
            if (i >= length || shift > 30) {
                return null;
            }
            var byte = chars[i].toNumber() - 63;
            i += 1;
            if (byte < 0 || byte > 63) {
                return null;
            }
            result |= (byte & 0x1f) << shift;
            shift += 5;
            if (byte < 0x20) {
                break;
            }
        }
        var delta = (result & 1) != 0
            ? ~(result >> 1) : (result >> 1);
        return [delta, i];
    }

    // Douglas-Peucker simplification of flat meter points to
    // at most maxPoints, mirroring the Android
    // PolylineSimplifier (10 m tolerance, doubling until the
    // cap fits). Endpoints are always kept, so the goal does
    // not move. Iterative with an explicit stack: recursion
    // depth on a 2000-point polyline could overflow.
    static function simplifyPoints(points as Array<Number>,
                                   maxPoints as Number)
            as Array<Number> {
        var count = points.size() / 2;
        if (count <= maxPoints || count <= 2) {
            return points;
        }
        // Pre-thin very dense polylines by stride before
        // Douglas-Peucker: its range scans are quadratic, and
        // a 2000-point HIGH_QUALITY polyline in the response
        // callback could trip the watchdog. 600 points keeps
        // the scan bounded; endpoints are preserved.
        if (count > 600) {
            var stride = (count + 599) / 600;
            var thinned = [] as Array<Number>;
            for (var i = 0; i < count; i += stride) {
                thinned.add(points[i * 2]);
                thinned.add(points[i * 2 + 1]);
            }
            if ((count - 1) % stride != 0) {
                thinned.add(points[(count - 1) * 2]);
                thinned.add(points[(count - 1) * 2 + 1]);
            }
            points = thinned;
            count = points.size() / 2;
            if (count <= maxPoints) {
                return points;
            }
        }
        var tolerance = 10.0;
        var result = douglasPeucker(points, tolerance);
        while (result.size() / 2 > maxPoints
                && tolerance < 1000.0) {
            tolerance *= 2.0;
            result = douglasPeucker(points, tolerance);
        }
        return result;
    }

    private static function douglasPeucker(
            points as Array<Number>, toleranceMeters as Float)
            as Array<Number> {
        var count = points.size() / 2;
        var keep = new Array<Boolean>[count];
        for (var i = 0; i < count; i += 1) {
            keep[i] = false;
        }
        keep[0] = true;
        keep[count - 1] = true;
        // Stack of [start, end] index pairs still to examine.
        var stack = [0, count - 1] as Array<Number>;
        while (stack.size() >= 2) {
            var end = stack[stack.size() - 1];
            var start = stack[stack.size() - 2];
            stack = stack.slice(0, stack.size() - 2);
            if (end - start < 2) {
                continue;
            }
            var maxDist = 0.0;
            var maxIndex = -1;
            for (var i = start + 1; i < end; i += 1) {
                var dist = perpendicularMeters(points, i,
                                               start, end);
                if (dist > maxDist) {
                    maxDist = dist;
                    maxIndex = i;
                }
            }
            if (maxDist > toleranceMeters && maxIndex > 0) {
                keep[maxIndex] = true;
                stack.add(start);
                stack.add(maxIndex);
                stack.add(maxIndex);
                stack.add(end);
            }
        }
        var out = [] as Array<Number>;
        for (var i = 0; i < count; i += 1) {
            if (keep[i]) {
                out.add(points[i * 2]);
                out.add(points[i * 2 + 1]);
            }
        }
        return out;
    }

    // Perpendicular distance in meters from point i to the
    // segment start..end of the flat point array.
    private static function perpendicularMeters(
            points as Array<Number>, i as Number,
            start as Number, end as Number) as Float {
        var ax = points[start * 2].toFloat();
        var ay = points[start * 2 + 1].toFloat();
        var dx = points[end * 2].toFloat() - ax;
        var dy = points[end * 2 + 1].toFloat() - ay;
        var px = points[i * 2].toFloat() - ax;
        var py = points[i * 2 + 1].toFloat() - ay;
        var lengthSq = dx * dx + dy * dy;
        if (lengthSq == 0.0) {
            return Math.sqrt(px * px + py * py).toFloat();
        }
        var t = (px * dx + py * dy) / lengthSq;
        if (t < 0.0) { t = 0.0; }
        if (t > 1.0) { t = 1.0; }
        var cx = px - t * dx;
        var cy = py - t * dy;
        return Math.sqrt(cx * cx + cy * cy).toFloat();
    }

    // Builds the replacement RouteData after a successful
    // reroute: the new route points (already in meters from
    // the new origin, the request-time position), the road
    // underlay shifted by -(shiftX, shiftY) integer meters so
    // it stays aligned under the new route (its coverage is
    // the old area; refreshing it needs the phone and is not
    // required for guidance), and the activity code carried
    // over so recording continues untouched. Returns null if
    // the assembled stream fails RouteData validation.
    static function buildReroutedRouteData(
            oldData as RouteData,
            routePointsMeters as Array<Number>,
            distanceMeters as Number,
            newOriginLatMicro as Number,
            newOriginLonMicro as Number,
            shiftXMeters as Number,
            shiftYMeters as Number) as RouteData? {
        var routePointCount = routePointsMeters.size() / 2;
        if (routePointCount < 2 || routePointCount > 500) {
            return null;
        }
        // Version 4 streams carry one layer-kind int per
        // underlay line (issue #112); keep them so contours
        // and markers survive the reroute.
        var kindInts = oldData.version >= 4
            ? oldData.roadCount : 0;
        var stream = new Array<Number>[
            6 + oldData.roadCount + kindInts
            + (routePointCount + oldData.roadPointCount) * 2];
        stream[0] = routePointCount;
        stream[1] = oldData.roadCount;
        stream[2] = oldData.roadPointCount;
        stream[3] = distanceMeters;
        stream[4] = newOriginLatMicro;
        stream[5] = newOriginLonMicro;
        for (var r = 0; r < oldData.roadCount; r += 1) {
            stream[6 + r] = oldData.roadLength(r);
            if (kindInts > 0) {
                stream[6 + oldData.roadCount + r] =
                    oldData.roadKind(r);
            }
        }
        var routeOffset = 6 + oldData.roadCount + kindInts;
        for (var i = 0; i < routePointsMeters.size(); i += 1) {
            stream[routeOffset + i] = routePointsMeters[i];
        }
        var roadsOffset = routeOffset + routePointCount * 2;
        for (var k = 0; k < oldData.roadPointCount; k += 1) {
            stream[roadsOffset + k * 2] =
                oldData.stream[oldData.roadsOffset + k * 2]
                - shiftXMeters;
            stream[roadsOffset + k * 2 + 1] =
                oldData.stream[oldData.roadsOffset + k * 2 + 1]
                - shiftYMeters;
        }
        var result = RouteData.fromStreamVersioned(
            stream, oldData.version);
        if (result != null) {
            result.activityCode = oldData.activityCode;
        }
        return result;
    }

    // Parses a key-provisioning message:
    //   [4, 1, transferId, charCode...]  set key for a transfer
    //   [4, 0, transferId]               clear
    // Character codes reuse the proven List<Int> companion
    // transport; this is not encryption, it only keeps the
    // key out of string-typed logs and fixtures. Returns
    // a RerouteKeyProvision (empty key for a clear), or null
    // when the
    // message is not a well-formed key message. Key characters
    // are restricted to the Google API key charset and length
    // 10..128; anything else is rejected whole rather than
    // truncated into a wrong key.
    static function parseKeyMessage(message as Array<Number>)
            as RerouteKeyProvision? {
        if (message.size() < 3
                || !(message[0] instanceof Number)
                || (message[0] as Number).toNumber() != 4
                || !(message[1] instanceof Number)
                || !(message[2] instanceof Number)) {
            return null;
        }
        var subtype = (message[1] as Number).toNumber();
        var transferId = (message[2] as Number).toNumber();
        if (transferId <= 0) {
            return null;
        }
        if (subtype == 0) {
            return new RerouteKeyProvision(transferId, "");
        }
        if (subtype != 1) {
            return null;
        }
        var keyLength = message.size() - 3;
        if (keyLength < 10 || keyLength > 128) {
            return null;
        }
        var charset = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
            + "abcdefghijklmnopqrstuvwxyz0123456789-_";
        var key = "";
        var chars = charset.toCharArray();
        for (var i = 0; i < keyLength; i += 1) {
            var code = message[3 + i] as Object;
            if (!(code instanceof Number)) {
                return null;
            }
            var charCode = (code as Number).toNumber();
            var found = -1;
            for (var c = 0; c < chars.size(); c += 1) {
                if (chars[c].toNumber() == charCode) {
                    found = c;
                    break;
                }
            }
            if (found < 0) {
                return null;
            }
            key += charset.substring(found, found + 1);
        }
        return new RerouteKeyProvision(transferId, key);
    }
}
