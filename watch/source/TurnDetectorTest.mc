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
function testOnPositionFiresTurnAlert(logger as Test.Logger) as Boolean {
    // Integration: feeding RouteView a GPS fix on the first sample
    // vertex (a left turn) must run the alert path, including the
    // Attention.vibrate call, without crashing. The firing itself
    // is visible as "Turn alert: left" in the simulator console;
    // vibration cannot be felt in the simulator.
    var view = new RouteView();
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
