import Toybox.Lang;
import Toybox.Test;

// Run No Evil tests for Reverse (issue #115): RouteData
// reversal geometry and the RouteView toggle. Excluded from
// normal builds.

(:test)
function testReversedRouteSwapsStartAndGoal(
        logger as Test.Logger) as Boolean {
    var data = RouteData.sample();
    data.activityCode = 4;
    var reversed = data.reversed();
    var last = data.routePointCount - 1;
    logger.debug("reversed start=(" + reversed.routeX(0) + ","
                 + reversed.routeY(0) + ") goal=("
                 + reversed.routeX(last) + ","
                 + reversed.routeY(last) + ")");
    // New start is the old goal at the new origin; new goal is
    // the old start shifted by -goal. Counts, distance, roads
    // and activity code carry over.
    return reversed.routeX(0) == 0 && reversed.routeY(0) == 0
        && reversed.routeX(last) == -data.routeX(last)
        && reversed.routeY(last) == -data.routeY(last)
        && reversed.routePointCount == data.routePointCount
        && reversed.roadCount == data.roadCount
        && reversed.roadPointCount == data.roadPointCount
        && reversed.distanceMeters == data.distanceMeters
        && reversed.activityCode == 4
        && reversed.roadLength(0) == data.roadLength(0)
        // First road point shifts by the same -goal amount.
        && reversed.stream[reversed.roadsOffset]
            == data.stream[data.roadsOffset] - data.routeX(last)
        && reversed.stream[reversed.roadsOffset + 1]
            == data.stream[data.roadsOffset + 1]
                - data.routeY(last)
        // Origin moved to the old goal (north-east of the old
        // origin for the sample route).
        && reversed.originLatMicrodegrees
            > data.originLatMicrodegrees
        && reversed.originLonMicrodegrees
            > data.originLonMicrodegrees;
}

(:test)
function testDoubleReverseRestoresRoute(
        logger as Test.Logger) as Boolean {
    var data = RouteData.sample();
    var restored = data.reversed().reversed();
    var pointsOk = true;
    for (var i = 0; i < data.routePointCount; i += 1) {
        if (restored.routeX(i) != data.routeX(i)
                || restored.routeY(i) != data.routeY(i)) {
            pointsOk = false;
        }
    }
    var latDiff = (restored.originLatMicrodegrees
        - data.originLatMicrodegrees).abs();
    var lonDiff = (restored.originLonMicrodegrees
        - data.originLonMicrodegrees).abs();
    logger.debug("pointsOk=" + pointsOk + " latDiff=" + latDiff
                 + " lonDiff=" + lonDiff);
    // Integer points restore exactly; the origin is within a
    // couple of microdegrees (meters->degrees rounding).
    return pointsOk && latDiff <= 2 && lonDiff <= 2;
}

(:test)
function testReversedTurnDirectionFlips(
        logger as Test.Logger) as Boolean {
    // L route: north, then east = right turn at (0, 100).
    var data = new RouteData([
        3, 0, 0, 200, 35760000, 139870000,
        0, 0, 0, 100, 100, 100
    ]);
    var forward = new TurnDetector(data);
    var reversed = new TurnDetector(data.reversed());
    var forwardDirection = forward.nextTurnDirection(0.0, 0.0);
    var reversedDirection = reversed.nextTurnDirection(0.0, 0.0);
    logger.debug("forward=" + forwardDirection
                 + " reversed=" + reversedDirection);
    // Walking it backwards the same corner is a left turn.
    return forwardDirection == 1 && reversedDirection == -1
        && reversed.turnCount() == 1;
}

(:test)
function testReversedRemainingMeasuresBackwards(
        logger as Test.Logger) as Boolean {
    var data = RouteData.sample();
    var reversed = new TurnDetector(data.reversed());
    var total = reversed.totalRouteMeters();
    var atNewStart = reversed.remainingMeters(0.0, 0.0);
    var last = data.routePointCount - 1;
    var atNewGoal = reversed.remainingMeters(
        -data.routeX(last).toFloat(),
        -data.routeY(last).toFloat());
    logger.debug("total=" + total + " atNewStart=" + atNewStart
                 + " atNewGoal=" + atNewGoal);
    return total > 975.0 && total < 995.0
        && (atNewStart - total).abs() < 1.0
        && atNewGoal < 1.0;
}

(:test)
function testReverseSurroundingMapIsNoOp(
        logger as Test.Logger) as Boolean {
    // Route-less payload (issue #107): nothing to reverse.
    var data = new RouteData([
        0, 1, 2, 500, 35760000, 139870000,
        2, -100, -100, 100, 100
    ]);
    var reversed = data.reversed();
    logger.debug("hasRoute=" + reversed.hasRoute());
    return !reversed.hasRoute()
        && reversed.originLatMicrodegrees
            == data.originLatMicrodegrees;
}

(:test)
function testRouteViewReverseToggle(logger as Test.Logger)
        as Boolean {
    // From the sample start the remaining distance is the
    // whole route; after Reverse that same physical spot is
    // the goal (remaining ~0); reversing again restores it.
    // The recorder is untouched throughout.
    var view = new RouteView();
    view.setRouteData(RouteData.sample());
    view.onGpsMeters(0.0, 0.0, 0);
    var before = view.remainingMeters() as Float;
    view.reverseRoute();
    var reversedRemaining = view.remainingMeters() as Float;
    var wasReversed = view.isReversed();
    view.reverseRoute();
    var restored = view.remainingMeters() as Float;
    logger.debug("before=" + before
                 + " reversedRemaining=" + reversedRemaining
                 + " restored=" + restored);
    return before > 975.0 && before < 995.0
        && wasReversed && reversedRemaining < 1.0
        && !view.isReversed()
        && restored > 975.0 && restored < 995.0
        && view.recorderState() == 0;
}
