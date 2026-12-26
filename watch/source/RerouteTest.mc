import Toybox.Lang;
import Toybox.Test;

// Run No Evil tests for automatic rerouting (issue #12) and
// key provisioning (issue #119): attempt policy, request and
// response shapes, polyline decoding, simplification, route
// replacement, and the RouteView pipeline with a recorded
// Routes response. Dummy keys only; no network is touched
// (the view transport seam is disabled). Excluded from
// normal builds.

// Recorded-shape Routes response for the sample route: from
// (0, -100) m relative to the sample origin (35.7638,
// 139.8698) through (0, 200) and (300, 400) to the sample
// goal (614, 646), encoded as a precision-5 polyline.
function rerouteRecordedResponse() as Dictionary {
    // Built with put() instead of nested dictionary literals:
    // nested literals in test functions made the monkeyc
    // type checker run out of heap (observed).
    var polyline = {} as Dictionary;
    polyline.put("encodedPolyline", "c}gyEgiutY{O?eJwSyLwT");
    var route = {} as Dictionary;
    route.put("distanceMeters", 1059);
    route.put("duration", "800s");
    route.put("polyline", polyline);
    var body = {} as Dictionary;
    body.put("routes", [route]);
    return body;
}

function rerouteErrorBody() as Dictionary {
    var error = {} as Dictionary;
    error.put("status", "INVALID_ARGUMENT");
    var body = {} as Dictionary;
    body.put("error", error);
    return body;
}

function rerouteBodyWithRoute(distanceMeters as Number,
                              encoded as String?) as Dictionary {
    var route = {} as Dictionary;
    route.put("distanceMeters", distanceMeters);
    if (encoded != null) {
        var polyline = {} as Dictionary;
        polyline.put("encodedPolyline", encoded);
        route.put("polyline", polyline);
    }
    var body = {} as Dictionary;
    body.put("routes", [route]);
    return body;
}

// Key-provisioning message for a dummy key (issue #119).
function rerouteKeyMessage(transferId as Number,
                           key as String) as Array<Number> {
    var message = [4, 1, transferId] as Array<Number>;
    var chars = key.toCharArray();
    for (var i = 0; i < chars.size(); i += 1) {
        message.add(chars[i].toNumber());
    }
    return message;
}

// Invalid-input checks go through helpers: many direct
// parse calls in one test function made the monkeyc type
// checker run out of heap (observed).
function rerouteKeyRejected(message as Array<Number>)
        as Boolean {
    return Rerouter.parseKeyMessage(message) == null;
}

function rerouteResponseRejected(code as Number,
                                 body as Dictionary) as Boolean {
    return Rerouter.parseResponse(code, body) == null;
}

(:test)
function testReroutePolicyCooldownBackoffAndCap(
        logger as Test.Logger) as Boolean {
    var policy = new ReroutePolicy();
    var first = policy.shouldAttempt(0, 0.0, -100.0);
    policy.markStarted(0, 0.0, -100.0);
    var inFlight = policy.shouldAttempt(1000, 0.0, -100.0);
    policy.markFailed(2000);
    // Backoff after one failure is 60 s, and a retry also
    // needs 30 m of movement from the attempt position.
    var tooSoon = policy.shouldAttempt(30000, 100.0, -100.0);
    var notMoved = policy.shouldAttempt(70000, 10.0, -100.0);
    var retry = policy.shouldAttempt(70000, 100.0, -100.0);
    policy.markStarted(70000, 100.0, -100.0);
    policy.markFailed(71000);
    // Second failure doubles the backoff to 120 s.
    var secondTooSoon = policy.shouldAttempt(150000, 300.0,
                                             -100.0);
    var third = policy.shouldAttempt(200000, 300.0, -100.0);
    logger.debug("first=" + first + " retry=" + retry
                 + " third=" + third);
    return first && !inFlight && !tooSoon && !notMoved
        && retry && !secondTooSoon && third
        && policy.attempts() == 2;
}

(:test)
function testReroutePolicyCapAndReset(
        logger as Test.Logger) as Boolean {
    var policy = new ReroutePolicy();
    var nowMs = 0;
    for (var i = 0; i < 5; i += 1) {
        if (!policy.shouldAttempt(nowMs, i * 100.0, 0.0)) {
            logger.debug("attempt " + i + " refused early");
            return false;
        }
        policy.markStarted(nowMs, i * 100.0, 0.0);
        policy.markFailed(nowMs);
        nowMs += 400000;
    }
    var capped = policy.shouldAttempt(nowMs, 1000.0, 0.0);
    // Back on route refills the budget but keeps the cooldown
    // clock; a new route resets everything.
    policy.onBackOnRoute();
    var afterReturn = policy.shouldAttempt(nowMs, 1000.0, 0.0);
    policy.reset();
    var afterReset = policy.shouldAttempt(0, 0.0, 0.0);
    logger.debug("capped=" + capped + " afterReturn="
                 + afterReturn + " afterReset=" + afterReset);
    return !capped && afterReturn && afterReset
        && policy.attempts() == 0;
}

(:test)
function testRerouteTravelModes(logger as Test.Logger)
        as Boolean {
    return Rerouter.travelModeForActivityCode(6).equals("BICYCLE")
        && Rerouter.travelModeForActivityCode(7).equals("DRIVE")
        && Rerouter.travelModeForActivityCode(1).equals("WALK")
        && Rerouter.travelModeForActivityCode(0).equals("WALK");
}

(:test)
function testRerouteRequestParams(logger as Test.Logger)
        as Boolean {
    var params = Rerouter.buildRequestParams(
        35762902, 139869800, 35769603, 139876597, "WALK");
    var origin = ((params["origin"] as Dictionary)["location"]
                  as Dictionary)["latLng"] as Dictionary;
    var destination = ((params["destination"] as Dictionary)
                       ["location"] as Dictionary)["latLng"]
        as Dictionary;
    logger.debug("origin=" + origin
                 + " destination=" + destination);
    return (origin["latitude"] as Float) > 35.7629
        && (origin["latitude"] as Float) < 35.7630
        && (destination["longitude"] as Float) > 139.8765
        && (destination["longitude"] as Float) < 139.8767
        && (params["travelMode"] as String).equals("WALK")
        && Rerouter.fieldMask().find("encodedPolyline") != null;
}

(:test)
function testRerouteParseResponse(logger as Test.Logger)
        as Boolean {
    var ok = Rerouter.parseResponse(200,
                                    rerouteRecordedResponse());
    var emptyBody = {} as Dictionary;
    emptyBody.put("routes", [] as Array<Object>);
    logger.debug("okDistance="
                 + (ok == null ? -1
                    : (ok as RerouteResponse).distanceMeters));
    return ok != null
        && (ok as RerouteResponse).distanceMeters == 1059
        && rerouteResponseRejected(400, rerouteErrorBody())
        && rerouteResponseRejected(200, emptyBody)
        && rerouteResponseRejected(
            200, rerouteBodyWithRoute(100, null))
        && rerouteResponseRejected(
            200, rerouteBodyWithRoute(0, "abc"));
}

(:test)
function testRerouteDecodePolyline(logger as Test.Logger)
        as Boolean {
    // Origin at the reroute start (0, -100) m from the sample
    // origin: decoded points are (0,0), (0,300), (300,500),
    // (614,746) within a couple of meters of rounding.
    var points = Rerouter.decodePolylineToMeters(
        "c}gyEgiutY{O?eJwSyLwT", 35762902, 139869800);
    if (points == null) {
        logger.debug("decode returned null");
        return false;
    }
    var flat = points as Array<Number>;
    logger.debug("points=" + flat);
    var malformed = Rerouter.decodePolylineToMeters(
        "c}gyE", 35762902, 139869800);
    var badChar = Rerouter.decodePolylineToMeters(
        "c gyEgiutY", 35762902, 139869800);
    return flat.size() == 8
        && flat[0].abs() <= 2 && flat[1].abs() <= 2
        && flat[2].abs() <= 2 && (flat[3] - 300).abs() <= 2
        && (flat[4] - 300).abs() <= 2
        && (flat[5] - 500).abs() <= 2
        && (flat[6] - 614).abs() <= 2
        && (flat[7] - 746).abs() <= 2
        && malformed == null && badChar == null;
}

(:test)
function testRerouteSimplifyPoints(logger as Test.Logger)
        as Boolean {
    // 1000 collinear points simplify to the endpoints; a
    // dense zigzag is capped at 200 with endpoints kept.
    var line = [] as Array<Number>;
    for (var i = 0; i < 1000; i += 1) {
        line.add(i * 10);
        line.add(0);
    }
    var simplifiedLine = Rerouter.simplifyPoints(line, 200);
    var zigzag = [] as Array<Number>;
    for (var i = 0; i < 1000; i += 1) {
        zigzag.add(i * 10);
        zigzag.add((i % 2) * 100);
    }
    var simplifiedZigzag = Rerouter.simplifyPoints(zigzag, 200);
    logger.debug("line=" + simplifiedLine.size() / 2
                 + " zigzag=" + simplifiedZigzag.size() / 2);
    return simplifiedLine.size() == 4
        && simplifiedLine[0] == 0
        && simplifiedLine[2] == 9990
        && simplifiedZigzag.size() / 2 <= 200
        && simplifiedZigzag[0] == 0
        && simplifiedZigzag[simplifiedZigzag.size() - 2] == 9990;
}

(:test)
function testRerouteBuildReplacement(logger as Test.Logger)
        as Boolean {
    var old = RouteData.sample();
    old.activityCode = 4;
    var routePoints = [0, 0, 0, 300, 300, 500, 614, 746]
        as Array<Number>;
    var built = Rerouter.buildReroutedRouteData(
        old, routePoints, 1059, 35762902, 139869800, 0, -100);
    if (built == null) {
        logger.debug("build returned null");
        return false;
    }
    var data = built as RouteData;
    // Roads shift by -(0, -100): first road point was
    // (-72, -145), now (-72, -45). Counts and activity code
    // carry over.
    logger.debug("points=" + data.routePointCount
                 + " roads=" + data.roadCount
                 + " firstRoad=("
                 + data.stream[data.roadsOffset] + ","
                 + data.stream[data.roadsOffset + 1] + ")");
    return data.routePointCount == 4
        && data.roadCount == old.roadCount
        && data.roadPointCount == old.roadPointCount
        && data.distanceMeters == 1059
        && data.activityCode == 4
        && data.stream[data.roadsOffset] == -72
        && data.stream[data.roadsOffset + 1] == -45
        && data.routeX(3) == 614 && data.routeY(3) == 746;
}

(:test)
function testRerouteKeyMessageParsing(logger as Test.Logger)
        as Boolean {
    var set = Rerouter.parseKeyMessage(
        rerouteKeyMessage(42, "DUMMY-REROUTE-KEY-0123456789"));
    logger.debug("set=" + (set == null ? -1 : set.transferId));
    return set != null && set.transferId == 42
        && set.key.equals("DUMMY-REROUTE-KEY-0123456789");
}

(:test)
function testRerouteKeyMessageClear(logger as Test.Logger)
        as Boolean {
    var clearMessage = [4, 0, 42] as Array<Number>;
    var clear = Rerouter.parseKeyMessage(clearMessage);
    logger.debug("clear=" + (clear == null ? -1
                             : clear.key.length()));
    return clear != null && clear.transferId == 42
        && clear.key.length() == 0;
}

(:test)
function testRerouteKeyMessageRejected(logger as Test.Logger)
        as Boolean {
    var wrongTypeMessage = [3, 1, 42] as Array<Number>;
    var badCharMessage = [4, 1, 42, 65, 66, 67, 68, 69, 70,
                          71, 72, 73, 32] as Array<Number>;
    var chunkMessage = [3, 42, 0, 1, 100, 1] as Array<Number>;
    logger.debug("rejected checks");
    return rerouteKeyRejected(wrongTypeMessage)
        && rerouteKeyRejected(rerouteKeyMessage(42, "SHORT"))
        && rerouteKeyRejected(badCharMessage)
        && rerouteKeyRejected(chunkMessage);
}

(:test)
function testRouteViewRerouteSuccessPipeline(
        logger as Test.Logger) as Boolean {
    var view = new RouteView();
    view.setRerouteTransportEnabled(false);
    view.setRouteData(RouteData.sample());
    view.setRerouteApiKey("DUMMY-REROUTE-KEY-0123456789");
    // Sustained excursion 100 m south of the sample start.
    view.onGpsMeters(0.0, -100.0, 0);
    view.onGpsMeters(0.0, -100.0, 11000);
    var requesting = view.isOffRoute() && view.isRerouting()
        && view.rerouteAttempts() == 1;
    var applied = view.applyRerouteResponse(
        200, rerouteRecordedResponse(), 12000);
    var replaced = applied && !view.isOffRoute()
        && !view.isRerouting() && view.hasRoute()
        && view.hasRerouteKey();
    // A second excursion from the new route (100 m west of
    // its start segment) reroutes again after the cooldown,
    // proving the destination and budget survived.
    view.onGpsMeters(-100.0, 0.0, 80000);
    view.onGpsMeters(-100.0, 0.0, 91000);
    var secondAttempt = view.isRerouting()
        && view.rerouteAttempts() == 1;
    logger.debug("requesting=" + requesting
                 + " replaced=" + replaced
                 + " secondAttempt=" + secondAttempt);
    return requesting && replaced && secondAttempt;
}

(:test)
function testRouteViewRerouteWithoutKey(
        logger as Test.Logger) as Boolean {
    var view = new RouteView();
    view.setRerouteTransportEnabled(false);
    view.setRouteData(RouteData.sample());
    view.onGpsMeters(0.0, -100.0, 0);
    view.onGpsMeters(0.0, -100.0, 11000);
    logger.debug("offRoute=" + view.isOffRoute()
                 + " attempts=" + view.rerouteAttempts());
    return view.isOffRoute() && !view.isRerouting()
        && view.rerouteAttempts() == 0 && !view.hasRerouteKey();
}

(:test)
function testRouteViewRerouteFailureKeepsRoute(
        logger as Test.Logger) as Boolean {
    var view = new RouteView();
    view.setRerouteTransportEnabled(false);
    view.setRouteData(RouteData.sample());
    view.setRerouteApiKey("DUMMY-REROUTE-KEY-0123456789");
    view.onGpsMeters(0.0, -100.0, 0);
    view.onGpsMeters(0.0, -100.0, 11000);
    var applied = view.applyRerouteResponse(400,
                                            rerouteErrorBody(),
                                            12000);
    var kept = !applied && view.isOffRoute()
        && !view.isRerouting();
    // Moved, but inside the 60 s backoff: no retry yet.
    view.onGpsMeters(50.0, -150.0, 40000);
    var tooSoon = view.rerouteAttempts() == 1
        && !view.isRerouting();
    // After the backoff, still out and moved: retry.
    view.onGpsMeters(50.0, -150.0, 73000);
    var retried = view.rerouteAttempts() == 2
        && view.isRerouting();
    logger.debug("kept=" + kept + " tooSoon=" + tooSoon
                 + " retried=" + retried);
    return kept && tooSoon && retried;
}

(:test)
function testRouteViewRerouteLateResponseIgnored(
        logger as Test.Logger) as Boolean {
    var view = new RouteView();
    view.setRerouteTransportEnabled(false);
    view.setRouteData(RouteData.sample());
    view.setRerouteApiKey("DUMMY-REROUTE-KEY-0123456789");
    view.onGpsMeters(0.0, -100.0, 0);
    view.onGpsMeters(0.0, -100.0, 11000);
    var requesting = view.isRerouting();
    // Walk back to the route start before the response
    // arrives: the response must not replace the route.
    view.onGpsMeters(0.0, 0.0, 15000);
    var applied = view.applyRerouteResponse(
        200, rerouteRecordedResponse(), 16000);
    logger.debug("requesting=" + requesting
                 + " applied=" + applied
                 + " offRoute=" + view.isOffRoute());
    return requesting && !applied && !view.isOffRoute()
        && !view.isRerouting();
}
