import Toybox.Lang;
import Toybox.Test;

// Run No Evil tests for ETA estimation (issue #108).
// Excluded from normal builds.

(:test)
function testEtaAssumedSpeeds(logger as Test.Logger) as Boolean {
    var ok = EtaEstimator.assumedSpeedMps(1) == 1.4
        && EtaEstimator.assumedSpeedMps(2) == 2.8
        && EtaEstimator.assumedSpeedMps(3) == 2.2
        && EtaEstimator.assumedSpeedMps(4) == 1.2
        && EtaEstimator.assumedSpeedMps(5) == 0.8
        && EtaEstimator.assumedSpeedMps(6) == 4.5
        // No recording / GPX default falls back to walking.
        && EtaEstimator.assumedSpeedMps(0) == 1.4;
    logger.debug("assumed speeds ok = " + ok);
    return ok;
}

(:test)
function testEtaUsesMovingSpeed(logger as Test.Logger)
        as Boolean {
    // 1400m at a moving 2.8 m/s is 500s, whatever the
    // activity's assumed speed is.
    var moving = EtaEstimator.estimateSeconds(
        1400.0, 2.8, 1, false, false);
    // Progress shrinks the ETA.
    var later = EtaEstimator.estimateSeconds(
        700.0, 2.8, 1, false, false);
    logger.debug("moving=" + moving + " later=" + later);
    return moving == 500 && later == 250;
}

(:test)
function testEtaStoppedFallsBackToAssumed(
        logger as Test.Logger) as Boolean {
    // Stopped (0 m/s), crawling, and no speed reading all use
    // the assumed walk speed instead of dividing by ~0:
    // 1400m / 1.4 m/s = 1000s.
    var stopped = EtaEstimator.estimateSeconds(
        1400.0, 0.0, 1, false, false);
    var crawling = EtaEstimator.estimateSeconds(
        1400.0, 0.3, 1, false, false);
    var noSpeed = EtaEstimator.estimateSeconds(
        1400.0, null, 1, false, false);
    logger.debug("stopped=" + stopped + " crawling=" + crawling
                 + " noSpeed=" + noSpeed);
    return stopped == 1000 && crawling == 1000
        && noSpeed == 1000;
}

(:test)
function testEtaHiddenWhenPausedOrOffRoute(
        logger as Test.Logger) as Boolean {
    var paused = EtaEstimator.estimateSeconds(
        1400.0, 1.4, 1, true, false);
    var offRoute = EtaEstimator.estimateSeconds(
        1400.0, 1.4, 1, false, true);
    logger.debug("paused=" + paused + " offRoute=" + offRoute);
    return paused == null && offRoute == null
        && EtaEstimator.formatEta(paused).equals("--");
}

(:test)
function testEtaGpxStyleEstimate(logger as Test.Logger)
        as Boolean {
    // GPX-equivalent input: no activity code, no speed, just a
    // remaining distance. An estimate is still shown (assumed
    // walking speed), not a blank.
    var eta = EtaEstimator.estimateSeconds(
        4200.0, null, 0, false, false);
    logger.debug("gpx eta=" + eta + " text="
                 + EtaEstimator.formatEta(eta));
    return eta == 3000
        && EtaEstimator.formatEta(eta).equals("~50min");
}

(:test)
function testEtaAtGoalIsZero(logger as Test.Logger)
        as Boolean {
    var near = EtaEstimator.estimateSeconds(
        10.0, null, 1, false, false);
    var at = EtaEstimator.estimateSeconds(
        0.0, 0.0, 1, false, false);
    logger.debug("near=" + near + " at=" + at);
    return near == 0 && at == 0
        && EtaEstimator.formatEta(0).equals("0min");
}

(:test)
function testEtaFormat(logger as Test.Logger) as Boolean {
    var ok = EtaEstimator.formatEta(null).equals("--")
        && EtaEstimator.formatEta(30).equals("<1min")
        && EtaEstimator.formatEta(60).equals("~1min")
        && EtaEstimator.formatEta(61).equals("~2min")
        && EtaEstimator.formatEta(720).equals("~12min")
        && EtaEstimator.formatEta(3540).equals("~59min")
        && EtaEstimator.formatEta(3600).equals("~1h00m")
        && EtaEstimator.formatEta(3900).equals("~1h05m")
        && EtaEstimator.formatEta(7320).equals("~2h02m");
    logger.debug("eta format ok = " + ok);
    return ok;
}

(:test)
function testRouteViewEtaAccessors(logger as Test.Logger)
        as Boolean {
    // Sample route is about 984m; from its start with no speed
    // reading the ETA uses the assumed walk speed (~12min),
    // and the remaining / next-turn accessors agree with the
    // subdisplay geometry. Injected positions drive this the
    // same way real fixes do.
    var view = new RouteView();
    view.setRouteData(RouteData.sample());
    if (view.remainingMeters() != null
            || view.etaSeconds() != null
            || !view.etaText().equals("--")) {
        logger.debug("accessors not empty before first fix");
        return false;
    }
    view.onGpsMeters(0.0, 0.0, 0);
    var remaining = view.remainingMeters() as Float;
    var eta = view.etaSeconds() as Number;
    var nextTurn = view.nextTurnMeters() as Float;
    logger.debug("remaining=" + remaining + " eta=" + eta
                 + " etaText=" + view.etaText()
                 + " nextTurn=" + nextTurn);
    return remaining > 975.0 && remaining < 995.0
        && eta > 690 && eta < 720
        && view.etaText().equals("~12min")
        && nextTurn > 140.0 && nextTurn < 155.0
        && view.nextTurnDirection() == -1;
}

(:test)
function testEtaLabelLayout(logger as Test.Logger) as Boolean {
    // ETA label above the mode label (y = height - 30) at the
    // same safe-area left edge, clear of the version label row
    // overlap by sitting on the opposite side.
    var layout = RouteView.etaLabelLayout(176, 176);
    logger.debug("eta layout = " + layout);
    return layout[0] == 32 && layout[1] == 98;
}
