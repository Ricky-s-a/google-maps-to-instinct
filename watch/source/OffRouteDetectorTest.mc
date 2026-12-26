import Toybox.Lang;
import Toybox.Test;

// Run No Evil tests for off-route detection (issue #109):
// the OffRouteDetector state machine, the nearest-distance
// geometry behind it, and the RouteView position pipeline.
// Excluded from normal builds.

(:test)
function testOffRouteSustainedExcursionFiresOnce(
        logger as Test.Logger) as Boolean {
    var detector = new OffRouteDetector();
    // 60m from the route: no alarm until it has lasted 10s.
    var first = detector.update(60.0, 0);
    var early = detector.update(60.0, 9000);
    var confirmed = detector.update(60.0, 10000);
    // Still out: no repeat transition (vibration fires once).
    var stillOut = detector.update(80.0, 20000);
    logger.debug("first=" + first + " early=" + early
                 + " confirmed=" + confirmed
                 + " stillOut=" + stillOut);
    return first == 0 && early == 0 && confirmed == 1
        && stillOut == 0 && detector.isOffRoute();
}

(:test)
function testOffRouteGpsJumpDoesNotAlarm(
        logger as Test.Logger) as Boolean {
    var detector = new OffRouteDetector();
    // One far fix, then back near the route well before the
    // 10s confirmation window: never off route. A later far
    // fix starts a fresh window instead of resuming the old
    // one, so two jumps 20s apart still do not alarm.
    var jump = detector.update(90.0, 0);
    var back = detector.update(5.0, 2000);
    var jump2 = detector.update(90.0, 20000);
    var back2 = detector.update(5.0, 21000);
    logger.debug("jump=" + jump + " back=" + back
                 + " jump2=" + jump2 + " back2=" + back2);
    return jump == 0 && back == 0 && jump2 == 0 && back2 == 0
        && !detector.isOffRoute();
}

(:test)
function testOffRouteReturnUsesHysteresis(
        logger as Test.Logger) as Boolean {
    var detector = new OffRouteDetector();
    detector.update(60.0, 0);
    detector.update(60.0, 10000);
    // 30m is inside the 40m off threshold but outside the 25m
    // return threshold: still off route, no flapping.
    var band = detector.update(30.0, 15000);
    var returned = detector.update(20.0, 16000);
    // A new excursion after returning alarms again.
    detector.update(60.0, 20000);
    var again = detector.update(60.0, 30000);
    logger.debug("band=" + band + " returned=" + returned
                 + " again=" + again);
    return band == 0 && returned == -1 && again == 1
        && detector.isOffRoute();
}

(:test)
function testOffRouteResetClearsState(
        logger as Test.Logger) as Boolean {
    var detector = new OffRouteDetector();
    detector.update(60.0, 0);
    detector.update(60.0, 10000);
    detector.reset();
    // After a reset (new route received) the confirmation
    // window starts over.
    var first = detector.update(60.0, 20000);
    logger.debug("after reset first=" + first);
    return !detector.isOffRoute() && first == 0;
}

(:test)
function testNearestDistanceToRoute(logger as Test.Logger)
        as Boolean {
    // Straight 222m route north along x=0.
    var detector = new TurnDetector(straightRouteData());
    var onRoute = detector.nearestDistanceMeters(0.0, 111.0);
    var east = detector.nearestDistanceMeters(50.0, 111.0);
    // Beyond the goal the nearest point is the goal itself.
    var pastGoal = detector.nearestDistanceMeters(0.0, 322.0);
    logger.debug("onRoute=" + onRoute + " east=" + east
                 + " pastGoal=" + pastGoal);
    return onRoute < 0.01 && (east - 50.0).abs() < 0.01
        && (pastGoal - 100.0).abs() < 0.01;
}

(:test)
function testRouteViewOffRoutePipeline(logger as Test.Logger)
        as Boolean {
    // Sample route starts at (0, 0); (0, -100) is about 100m
    // from it. Sustained synthetic timestamps confirm the
    // excursion through the same pipeline real GPS fixes use,
    // and returning to the start clears it. The vibration call
    // runs against the simulator, as in the turn-alert test.
    var view = new RouteView();
    // No sample route at startup since issue #107; load the
    // fixture explicitly.
    view.setRouteData(RouteData.sample());
    view.onGpsMeters(0.0, -100.0, 0);
    var early = view.isOffRoute();
    view.onGpsMeters(0.0, -100.0, 11000);
    var confirmed = view.isOffRoute();
    view.onGpsMeters(0.0, 0.0, 12000);
    var returned = view.isOffRoute();
    logger.debug("early=" + early + " confirmed=" + confirmed
                 + " returned=" + returned);
    return !early && confirmed && !returned;
}

(:test)
function testOffRouteBannerLayout(logger as Test.Logger)
        as Boolean {
    // Banner sits centered above the bottom labels on the
    // 176x176 display, clear of the subdisplay (top right)
    // and the north badge (top left).
    var layout = RouteView.offRouteBannerLayout(176, 176);
    logger.debug("banner = " + layout);
    return layout[0] == 36 && layout[0] + layout[2] == 140
        && layout[1] + layout[3] <= 122;
}
