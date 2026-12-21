import Toybox.Lang;
import Toybox.Math;
import Toybox.Test;

// Run No Evil tests for the heading-up rotation and pan offset
// (issues #22, #28). Excluded from normal builds.

function approx(actual as Float, expected as Float) as Boolean {
    return (actual - expected).abs() < 0.01;
}

(:test)
function testNormalizeAngle(logger as Test.Logger) as Boolean {
    logger.debug("3pi=" + RouteView.normalizeAngle(3.0 * Math.PI)
                 + " -3pi=" + RouteView.normalizeAngle(-3.0 * Math.PI)
                 + " pi=" + Math.PI);
    return approx(RouteView.normalizeAngle(0.0), 0.0)
        && approx(RouteView.normalizeAngle(3.0 * Math.PI), Math.PI)
        && approx(RouteView.normalizeAngle(-3.0 * Math.PI).abs(), Math.PI)
        && approx(RouteView.normalizeAngle(0.5), 0.5);
}

(:test)
function testSmoothHeadingCrossesNorth(logger as Test.Logger) as Boolean {
    // 350 degrees smoothed toward 10 degrees must move through
    // north (toward 357), not backward through south.
    var deg = Math.PI / 180.0;
    var smoothed = RouteView.smoothHeading(-10.0 * deg, 10.0 * deg, 0.35);
    logger.debug("smoothed = " + (smoothed / deg));
    return approx(smoothed, -3.0 * deg);
}

(:test)
function testWorldToScreenNorthUp(logger as Test.Logger) as Boolean {
    // North-up: east is right, north is up (negative screen y).
    var east = RouteView.worldToScreenOffset(100.0, 0.0, 0.0);
    var north = RouteView.worldToScreenOffset(0.0, 100.0, 0.0);
    return approx(east[0], 100.0) && approx(east[1], 0.0)
        && approx(north[0], 0.0) && approx(north[1], -100.0);
}

(:test)
function testWorldToScreenHeadingEast(logger as Test.Logger) as Boolean {
    // Heading east (pi/2) points up: an east offset is straight
    // up on screen, a north offset is to the left.
    var east = RouteView.worldToScreenOffset(100.0, 0.0, Math.PI / 2.0);
    var north = RouteView.worldToScreenOffset(0.0, 100.0, Math.PI / 2.0);
    logger.debug("east=" + east + " north=" + north);
    return approx(east[0], 0.0) && approx(east[1], -100.0)
        && approx(north[0], -100.0) && approx(north[1], 0.0);
}

(:test)
function testScreenPanToWorldInverts(logger as Test.Logger) as Boolean {
    // Pan up in north-up moves the center north; pan up while
    // heading east moves the center east. Round-trip through
    // worldToScreenOffset returns the original screen pan.
    var upNorth = RouteView.screenPanToWorld(0.0, -100.0, 0.0);
    var upEast = RouteView.screenPanToWorld(0.0, -100.0, Math.PI / 2.0);
    var world = RouteView.screenPanToWorld(30.0, -40.0, 0.7);
    var back = RouteView.worldToScreenOffset(world[0], world[1], 0.7);
    return approx(upNorth[0], 0.0) && approx(upNorth[1], 100.0)
        && approx(upEast[0], 100.0) && approx(upEast[1], 0.0)
        && approx(back[0], 30.0) && approx(back[1], -40.0);
}

(:test)
function testPanModeOffsetAndExit(logger as Test.Logger) as Boolean {
    var view = new RouteView();
    // Default zoom is 400m, so one pan press is 100m.
    view.togglePanMode();
    view.panScreen(0, -1);
    view.panScreen(1, 0);
    var offset = view.panOffsetMeters();
    logger.debug("pan offset = " + offset);
    var panned = view.isPanMode()
        && approx(offset[0], 100.0) && approx(offset[1], 100.0);
    view.togglePanMode();
    var cleared = view.panOffsetMeters();
    return panned && !view.isPanMode()
        && approx(cleared[0], 0.0) && approx(cleared[1], 0.0);
}

(:test)
function testHeadingUpToggle(logger as Test.Logger) as Boolean {
    var view = new RouteView();
    var before = view.isHeadingUp();
    view.toggleHeadingUp();
    var after = view.isHeadingUp();
    view.toggleHeadingUp();
    return !before && after && !view.isHeadingUp();
}
