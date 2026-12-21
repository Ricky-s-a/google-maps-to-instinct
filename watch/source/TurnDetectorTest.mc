import Toybox.Lang;
import Toybox.Position;
import Toybox.Test;

// Run No Evil tests for TurnDetector. Build with monkeyc -t and
// run with monkeydo <prg> instinct2x /t in the simulator.
// This code is excluded from normal debug/release builds.

function sampleRoute() as Array<Array<Float>> {
    // Same hardcoded sample route as RouteView.
    return [
        [35.7638, 139.8698],
        [35.7645, 139.8712],
        [35.7659, 139.8718],
        [35.7664, 139.8735],
        [35.7678, 139.8741],
        [35.7682, 139.8760],
        [35.7696, 139.8766]
    ];
}

(:test)
function testSampleRouteTurnCount(logger as Test.Logger) as Boolean {
    var detector = new TurnDetector(sampleRoute());
    logger.debug("turnCount = " + detector.turnCount());
    // Every interior vertex of the sample route bends 39-56 degrees.
    return detector.turnCount() == 5;
}

(:test)
function testStraightRouteHasNoTurns(logger as Test.Logger) as Boolean {
    var detector = new TurnDetector([
        [35.7600, 139.8700],
        [35.7610, 139.8700],
        [35.7620, 139.8700]
    ]);
    return detector.turnCount() == 0
        && detector.checkPosition(35.7610, 139.8700) == 0;
}

(:test)
function testGentleBendIsNotTurn(logger as Test.Logger) as Boolean {
    // Bearing change well under the 30 degree threshold.
    var detector = new TurnDetector([
        [35.7600, 139.8700],
        [35.7610, 139.8700],
        [35.7620, 139.8702]
    ]);
    return detector.turnCount() == 0;
}

(:test)
function testShortSegmentsAreNotTurns(logger as Test.Logger) as Boolean {
    // Sharp bend, but segments are only a few meters (polyline jitter).
    var detector = new TurnDetector([
        [35.76000, 139.87000],
        [35.76005, 139.87000],
        [35.76005, 139.87005]
    ]);
    return detector.turnCount() == 0;
}

(:test)
function testLeftTurnAlertsOnceUntilRearmed(logger as Test.Logger) as Boolean {
    var detector = new TurnDetector(sampleRoute());
    // First sample vertex is a left turn (bearing change about -39 deg).
    var first = detector.checkPosition(35.7645, 139.8712);
    var again = detector.checkPosition(35.7645, 139.8712);
    // Move back to the route start (>100m from that vertex) to re-arm.
    var far = detector.checkPosition(35.7638, 139.8698);
    var rearmed = detector.checkPosition(35.7645, 139.8712);
    logger.debug("first=" + first + " again=" + again
                 + " far=" + far + " rearmed=" + rearmed);
    return first == -1 && again == 0 && far == 0 && rearmed == -1;
}

(:test)
function testRightTurnDirection(logger as Test.Logger) as Boolean {
    var detector = new TurnDetector(sampleRoute());
    // Second sample vertex is a right turn (about +51 deg).
    return detector.checkPosition(35.7659, 139.8718) == 1;
}

(:test)
function testNoAlertFarFromTurns(logger as Test.Logger) as Boolean {
    var detector = new TurnDetector(sampleRoute());
    // About 500m south of the sample route.
    return detector.checkPosition(35.7590, 139.8698) == 0;
}

(:test)
function testTurnAngleSign(logger as Test.Logger) as Boolean {
    var route = sampleRoute();
    var left = TurnDetector.turnAngleDegrees(route[0], route[1], route[2]);
    var right = TurnDetector.turnAngleDegrees(route[1], route[2], route[3]);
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
