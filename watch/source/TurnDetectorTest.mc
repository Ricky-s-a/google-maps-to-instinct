import Toybox.Lang;
import Toybox.Position;
import Toybox.Test;

// Run No Evil tests for TurnDetector. Build with monkeyc -t and
// run with monkeydo <prg> instinct2x -t in the simulator.
// This code is excluded from normal debug/release builds.

function straightRouteData() as RouteData {
    // 3 points heading north, no roads.
    return new RouteData([
        3, 0, 0, 222, 35760000, 139870000,
        0, 0, 0, 111, 0, 222
    ]);
}

(:test)
function testSampleRouteTurnCount(logger as Test.Logger) as Boolean {
    var detector = new TurnDetector(RouteData.sample());
    logger.debug("turnCount = " + detector.turnCount());
    // Every interior vertex of the sample route bends 39-56 degrees.
    return detector.turnCount() == 5;
}

(:test)
function testStraightRouteHasNoTurns(logger as Test.Logger) as Boolean {
    var detector = new TurnDetector(straightRouteData());
    return detector.turnCount() == 0
        && detector.checkPosition(0.0, 111.0) == 0;
}

(:test)
function testGentleBendIsNotTurn(logger as Test.Logger) as Boolean {
    // Bearing change well under the 30 degree threshold.
    var detector = new TurnDetector(new RouteData([
        3, 0, 0, 222, 35760000, 139870000,
        0, 0, 0, 111, 18, 222
    ]));
    return detector.turnCount() == 0;
}

(:test)
function testShortSegmentsAreNotTurns(logger as Test.Logger) as Boolean {
    // Sharp bend, but segments are only a few meters (polyline jitter).
    var detector = new TurnDetector(new RouteData([
        3, 0, 0, 10, 35760000, 139870000,
        0, 0, 0, 5, 5, 5
    ]));
    return detector.turnCount() == 0;
}

(:test)
function testLeftTurnAlertsOnceUntilRearmed(logger as Test.Logger) as Boolean {
    var detector = new TurnDetector(RouteData.sample());
    // First sample vertex (126, 78) is a left turn (about -39 deg).
    var first = detector.checkPosition(126.0, 78.0);
    var again = detector.checkPosition(126.0, 78.0);
    // Move back to the route start (>100m from that vertex) to re-arm.
    var far = detector.checkPosition(0.0, 0.0);
    var rearmed = detector.checkPosition(126.0, 78.0);
    logger.debug("first=" + first + " again=" + again
                 + " far=" + far + " rearmed=" + rearmed);
    return first == -1 && again == 0 && far == 0 && rearmed == -1;
}

(:test)
function testRightTurnDirection(logger as Test.Logger) as Boolean {
    var detector = new TurnDetector(RouteData.sample());
    // Second sample vertex (181, 234) is a right turn (about +51 deg).
    return detector.checkPosition(181.0, 234.0) == 1;
}

(:test)
function testNoAlertFarFromTurns(logger as Test.Logger) as Boolean {
    var detector = new TurnDetector(RouteData.sample());
    // About 500m south of the sample route.
    return detector.checkPosition(0.0, -500.0) == 0;
}

(:test)
function testTurnAngleSign(logger as Test.Logger) as Boolean {
    var data = RouteData.sample();
    var left = TurnDetector.turnAngleDegrees(
        data.routeX(0), data.routeY(0),
        data.routeX(1), data.routeY(1),
        data.routeX(2), data.routeY(2));
    var right = TurnDetector.turnAngleDegrees(
        data.routeX(1), data.routeY(1),
        data.routeX(2), data.routeY(2),
        data.routeX(3), data.routeY(3));
    logger.debug("left=" + left + " right=" + right);
    return left < -30.0 && right > 30.0;
}

(:test)
function testRemainingDistanceAlongRoute(logger as Test.Logger) as Boolean {
    var detector = new TurnDetector(RouteData.sample());
    var total = detector.totalRouteMeters();
    var atStart = detector.remainingMeters(0.0, 0.0);
    var atFirstTurn = detector.remainingMeters(126.0, 78.0);
    var atGoal = detector.remainingMeters(614.0, 646.0);
    logger.debug("total=" + total + " atStart=" + atStart
                 + " atFirstTurn=" + atFirstTurn + " atGoal=" + atGoal);
    // Sample route is about 984m; the first vertex is about 149m in.
    return total > 975.0 && total < 995.0
        && (atStart - total).abs() < 1.0
        && atFirstTurn > 825.0 && atFirstTurn < 845.0
        && atGoal < 1.0;
}

(:test)
function testNextTurnDistance(logger as Test.Logger) as Boolean {
    var detector = new TurnDetector(RouteData.sample());
    var fromStart = detector.nextTurnMeters(0.0, 0.0);
    // Standing on the first turn: the next one is the second vertex,
    // about 165m further along.
    var fromFirstTurn = detector.nextTurnMeters(126.0, 78.0);
    // Past the last turn there is no next turn.
    var fromGoal = detector.nextTurnMeters(614.0, 646.0);
    logger.debug("fromStart=" + fromStart + " fromFirstTurn=" + fromFirstTurn
                 + " fromGoal=" + fromGoal);
    return fromStart != null && fromStart > 140.0 && fromStart < 155.0
        && fromFirstTurn != null && fromFirstTurn > 155.0 && fromFirstTurn < 175.0
        && fromGoal == null;
}

(:test)
function testProgressProjectsOntoRoute(logger as Test.Logger) as Boolean {
    var detector = new TurnDetector(RouteData.sample());
    // Midpoint of the first segment (63, 39), offset about 50m
    // perpendicular to it: progress should still be about half
    // the first segment (74m), not the straight-line distance to
    // anywhere.
    var progress = detector.progressMeters(37.0, 81.0);
    logger.debug("progress=" + progress);
    return progress > 65.0 && progress < 85.0;
}

(:test)
function testFormatDistance(logger as Test.Logger) as Boolean {
    var cases = [
        [0.0, "0m"],
        [4.0, "0m"],
        [123.0, "120m"],
        [994.0, "990m"],
        [995.0, "1.0km"],
        [1234.0, "1.2km"],
        [9842.0, "9.8km"],
        [12345.0, "12km"]
    ];
    for (var i = 0; i < cases.size(); i += 1) {
        var formatted = RouteView.formatDistance(cases[i][0] as Float);
        logger.debug(cases[i][0] + " -> " + formatted);
        if (!formatted.equals(cases[i][1])) {
            return false;
        }
    }
    return true;
}

(:test)
function testOnPositionFiresTurnAlert(logger as Test.Logger) as Boolean {
    // Integration: feeding RouteView a GPS fix on the first sample
    // vertex (a left turn) must run the alert path, including the
    // Attention.vibrate call, without crashing. The firing itself
    // is visible as "Turn alert: left" in the simulator console;
    // vibration cannot be felt in the simulator.
    var view = new RouteView();
    view.setRouteData(RouteData.sample());
    var info = new Position.Info();
    info.position = new Position.Location({
        :latitude => 35.7645,
        :longitude => 139.8712,
        :format => :degrees
    });
    info.heading = 0.0;
    view.onPosition(info);
    // A second identical fix must not alert again (no crash either).
    view.onPosition(info);
    return true;
}

(:test)
function testZoomLevelsInclude3200(logger as Test.Logger) as Boolean {
    var levels = RouteView.zoomLevels();
    logger.debug("zoomLevels size = " + levels.size());
    // Issue #113: 6400m wide-map overview appended; the near
    // levels are unchanged so near-zoom detail is not lost.
    return levels.size() == 6
        && levels[0] == 200.0
        && levels[1] == 400.0
        && levels[2] == 800.0
        && levels[3] == 1600.0
        && levels[4] == 3200.0
        && levels[5] == 6400.0
        && RouteView.zoomLabel(6400.0).equals("6400m")
        && RouteView.zoomLabel(3200.0).equals("3200m")
        && RouteView.zoomLabel(200.0).equals("200m");
}

(:test)
function testZoomOutReaches6400AndStops(logger as Test.Logger) as Boolean {
    var view = new RouteView();
    // Initial zoom is 400m; zooming out walks every level and
    // stops at the widest instead of running past the array.
    var ok = view.currentZoomMeters() == 400.0;
    view.zoomOut();
    ok = ok && view.currentZoomMeters() == 800.0;
    view.zoomOut();
    ok = ok && view.currentZoomMeters() == 1600.0;
    view.zoomOut();
    ok = ok && view.currentZoomMeters() == 3200.0;
    view.zoomOut();
    ok = ok && view.currentZoomMeters() == 6400.0;
    view.zoomOut();
    view.zoomOut();
    ok = ok && view.currentZoomMeters() == 6400.0;
    logger.debug("widest zoom = " + view.currentZoomMeters());
    if (!ok) {
        return false;
    }
    // Zooming back in walks down to 200m and stops there.
    for (var i = 0; i < 6; i += 1) {
        view.zoomIn();
    }
    logger.debug("after zoomIn x6 = " + view.currentZoomMeters());
    return view.currentZoomMeters() == 200.0;
}

(:test)
function testNextTurnDirection(logger as Test.Logger) as Boolean {
    var detector = new TurnDetector(RouteData.sample());
    // From the start the next turn is the first vertex, a left
    // turn; standing on it, the next is the second vertex, a
    // right turn. Past the last turn there is no direction (0,
    // drawn as a straight arrow in the subdisplay).
    var fromStart = detector.nextTurnDirection(0.0, 0.0);
    var fromFirstTurn = detector.nextTurnDirection(126.0, 78.0);
    var fromGoal = detector.nextTurnDirection(614.0, 646.0);
    logger.debug("fromStart=" + fromStart + " fromFirstTurn=" + fromFirstTurn
                 + " fromGoal=" + fromGoal);
    var straight = new TurnDetector(straightRouteData());
    return fromStart == -1 && fromFirstTurn == 1 && fromGoal == 0
        && straight.nextTurnDirection(0.0, 0.0) == 0;
}

(:test)
function testSubdisplayRemainingLayout(logger as Test.Logger) as Boolean {
    // Flag (5px) + gap (2px) + value, centered as a unit on the
    // 62px circle center (x = 100 here). Value widths measured
    // in the simulator: "990m" is 40px, "9.8km" is 45px in
    // FONT_XTINY. The flag pole must stay at or inside
    // centerX - 22 so it is not hidden by the circle edge.
    var narrow = RouteView.subdisplayRemainingLayout(100, 20);
    var typical = RouteView.subdisplayRemainingLayout(100, 40);
    var widest = RouteView.subdisplayRemainingLayout(100, 45);
    logger.debug("narrow=" + narrow + " typical=" + typical
                 + " widest=" + widest);
    return narrow[0] == 87 && narrow[1] == 94
        && typical[0] == 78 && typical[1] == 85
        && widest[0] == 78 && widest[1] == 85
        && typical[0] >= 78 && widest[0] >= 78;
}

(:test)
function testFlagDirectionFlipsNearRightEdge(logger as Test.Logger) as Boolean {
    // Map flags fly right normally and flip left near the right
    // edge of the 176px screen so they are not cut off.
    return RouteView.flagDirection(20, 176) == 1
        && RouteView.flagDirection(150, 176) == 1
        && RouteView.flagDirection(170, 176) == -1
        && RouteView.flagDirection(175, 176) == -1;
}
