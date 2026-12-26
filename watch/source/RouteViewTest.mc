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

(:test)
function testHeadingSourceSwitching(logger as Test.Logger) as Boolean {
    // Moving: GPS wins, compass is the fallback.
    // Standing still: compass only, never the wandering GPS
    // heading, and nothing when the compass has no reading.
    // Speed unknown (before the first fix): compass first.
    var ok = RouteView.headingSource(1.2, true, true) == 1
        && RouteView.headingSource(1.2, false, true) == 2
        && RouteView.headingSource(1.2, false, false) == 0
        && RouteView.headingSource(0.0, true, true) == 2
        && RouteView.headingSource(0.49, true, false) == 0
        && RouteView.headingSource(null, true, true) == 2
        && RouteView.headingSource(null, true, false) == 1
        && RouteView.headingSource(null, false, false) == 0;
    logger.debug("heading source switching ok = " + ok);
    return ok;
}

(:test)
function testSmoothHeadingCapped(logger as Test.Logger) as Boolean {
    var deg = Math.PI / 180.0;
    // A 180-degree source-switch jump is capped at 25 degrees
    // per update instead of snapping halfway around.
    var capped = RouteView.smoothHeadingCapped(0.0, Math.PI, 0.4,
                                               25.0 * deg);
    // A small correction passes through uncapped.
    var small = RouteView.smoothHeadingCapped(0.0, 10.0 * deg, 0.4,
                                              25.0 * deg);
    logger.debug("capped = " + (capped / deg)
                 + " small = " + (small / deg));
    return approx(capped, 25.0 * deg) && approx(small, 4.0 * deg);
}

(:test)
function testHeadingDeadband(logger as Test.Logger) as Boolean {
    var deg = Math.PI / 180.0;
    // Compass jitter within the 2-degree deadband is ignored,
    // a real turn past it applies, including across north.
    return !RouteView.shouldApplyHeading(0.0, 1.5 * deg, 2.0 * deg)
        && RouteView.shouldApplyHeading(0.0, 3.0 * deg, 2.0 * deg)
        && RouteView.shouldApplyHeading(-1.0 * deg, 2.0 * deg,
                                        2.0 * deg)
        && !RouteView.shouldApplyHeading(10.0 * deg, 10.0 * deg, 0.0);
}

(:test)
function testNorthIndicatorLayoutInsideScreen(logger as Test.Logger)
        as Boolean {
    // The badge center is fixed inside the safe area (the
    // display corners are cut off) and the arrow tip stays on
    // the 26px badge rim for every map heading, so the "N"
    // and the arrow never clip at the top-left chamfer.
    var deg = Math.PI / 180.0;
    for (var a = 0; a < 360; a += 15) {
        var layout = RouteView.northIndicatorLayout(a * deg);
        if (layout[0] != 38 || layout[1] != 38
                || layout[2] < 26 || layout[2] > 50
                || layout[3] < 26 || layout[3] > 50) {
            logger.debug("layout out of bounds at " + a + ": " + layout);
            return false;
        }
    }
    // Heading north: north points up. Heading east: north is
    // to the left.
    var north = RouteView.northIndicatorLayout(0.0);
    var east = RouteView.northIndicatorLayout(Math.PI / 2.0);
    return north[2] == 38 && north[3] == 26
        && east[2] == 26 && east[3] == 38;
}

(:test)
function testBottomLabelLayoutSafeArea(logger as Test.Logger)
        as Boolean {
    // 176x176 display with cut-off corners: the mode label
    // starts clear of the bottom-left chamfer and both bottom
    // labels sit above the bottom edge.
    var layout = RouteView.bottomLabelLayout(176, 176);
    logger.debug("bottom layout = " + layout);
    return layout[0] >= 32 && layout[1] == 146
        && layout[2] == 88;
}

(:test)
function testSubdisplayRemainingLayoutFlagInside(logger as Test.Logger)
        as Boolean {
    // The flag pole stays at least 9px inside the 62px
    // subdisplay rim for typical ("690m", about 40px) and
    // widest ("9.8km", 45px) remaining-distance values.
    var typical = RouteView.subdisplayRemainingLayout(100, 40);
    var widest = RouteView.subdisplayRemainingLayout(100, 45);
    logger.debug("typical = " + typical + " widest = " + widest);
    return typical[0] >= 78 && typical[1] == typical[0] + 7
        && widest[0] >= 78 && widest[1] == widest[0] + 7;
}

(:test)
function testRecordingMenuItemsAndActions(logger as Test.Logger)
        as Boolean {
    // Recorder states: 0 idle, 1 recording, 2 paused,
    // 3 confirming. Actions: 0 none, 1 pan, 2 pause/resume,
    // 3 lap, 4 finish, 5 data screen, 6 reverse. "Data" is
    // first and preselected (issue #102); pan stays reachable
    // while recording; "Reverse" (issue #115) sits before
    // "Finish" and is on the idle menu too.
    var recording = RouteView.menuItems(1);
    var paused = RouteView.menuItems(2);
    var idle = RouteView.menuItems(0);
    var ok = recording.size() == 6
        && recording[0].equals("Data")
        && recording[1].equals("Pan")
        && recording[2].equals("Pause")
        && recording[3].equals("Lap")
        && recording[4].equals("Reverse")
        && recording[5].equals("Finish")
        && RouteView.menuAction(1, 0) == 5
        && RouteView.menuAction(1, 1) == 1
        && RouteView.menuAction(1, 2) == 2
        && RouteView.menuAction(1, 3) == 3
        && RouteView.menuAction(1, 4) == 6
        && RouteView.menuAction(1, 5) == 4
        && RouteView.menuAction(1, 6) == 0
        && paused.size() == 5
        && paused[0].equals("Data")
        && paused[2].equals("Resume")
        && paused[3].equals("Reverse")
        && RouteView.menuAction(2, 0) == 5
        && RouteView.menuAction(2, 1) == 1
        && RouteView.menuAction(2, 2) == 2
        && RouteView.menuAction(2, 3) == 6
        && RouteView.menuAction(2, 4) == 4
        && RouteView.menuAction(2, 5) == 0
        // Idle menu: Pan preselected, Reverse second; the data
        // screen stays unreachable with No recording. No menu
        // while confirming.
        && idle.size() == 2
        && idle[0].equals("Pan")
        && idle[1].equals("Reverse")
        && RouteView.menuAction(0, 0) == 1
        && RouteView.menuAction(0, 1) == 6
        && RouteView.menuAction(0, 2) == 0
        && RouteView.menuItems(3).size() == 0
        && RouteView.confirmItems().size() == 3
        && RouteView.confirmItems()[0].equals("Save")
        && RouteView.confirmItems()[1].equals("Discard")
        && RouteView.confirmItems()[2].equals("Cancel");
    logger.debug("recording menu ok = " + ok);
    return ok;
}

(:test)
function testOverlayLayout(logger as Test.Logger) as Boolean {
    // Overlay box on the 176x176 display: edges inside the
    // chamfered corners, six items (Reverse added, issue
    // #115) fit above the box bottom. (The map has no REC
    // indicator layout any more, issue #102.)
    var overlay = RouteView.overlayLayout(176, 176);
    var lastItemBottom = overlay[5] + 5 * overlay[6] + overlay[6];
    var overlayOk = overlay[0] >= 32
        && overlay[0] + overlay[2] <= 144
        && overlay[1] + overlay[3] <= 160
        && lastItemBottom <= overlay[1] + overlay[3];
    logger.debug("overlay = " + overlay);
    return overlayOk;
}

(:test)
function testExitConfirmDefaultAndMove(
        logger as Test.Logger) as Boolean {
    var view = new RouteView();
    // Idle: Back opens the exit confirmation page (pushed by
    // RouteDelegate) instead of exiting at once, and the view
    // itself does not handle Back in that state.
    var idleOpens = !view.isRecordingActive()
        && !view.isOverlayOpen()
        && view.shouldOpenExitConfirmation()
        && !view.onBackButton();
    // Default selection is Cancel, so Enter right after a
    // stray Back stays in the app (issue #96).
    var confirm = new ExitConfirmView();
    var defaultCancel = ExitConfirmView.items().size() == 2
        && ExitConfirmView.items()[0].equals("Exit")
        && ExitConfirmView.items()[1].equals("Cancel")
        && confirm.selectedIndex()
            == ExitConfirmView.defaultIndex()
        && ExitConfirmView.items()[confirm.selectedIndex()]
            .equals("Cancel");
    // Down moves Cancel -> Exit, Down again wraps to Cancel,
    // Up moves Cancel -> Exit and back (two items toggle).
    confirm.move(1);
    var downToExit = confirm.selectedIndex() == 0;
    confirm.move(1);
    var downWraps = confirm.selectedIndex()
        == ExitConfirmView.defaultIndex();
    confirm.move(-1);
    var upToExit = confirm.selectedIndex() == 0;
    confirm.move(-1);
    var upBackToCancel = confirm.selectedIndex()
        == ExitConfirmView.defaultIndex();
    var ok = idleOpens && defaultCancel && downToExit
        && downWraps && upToExit && upBackToCancel;
    logger.debug("exit confirm selection ok = " + ok);
    return ok;
}

(:test)
function testExitConfirmShouldExitGuard(
        logger as Test.Logger) as Boolean {
    // Enter exits only with Exit selected and no recording
    // active. The default (Cancel) never exits, and a
    // recording that started while the page was open (route
    // received) blocks exit so the FIT session is not
    // stranded. System.exit itself is never called here: it
    // would terminate the test runner.
    var exitIdle = ExitConfirmView.shouldExit(0, false);
    var cancelIdle = !ExitConfirmView.shouldExit(
        ExitConfirmView.defaultIndex(), false);
    var exitRecording = !ExitConfirmView.shouldExit(0, true);
    var cancelRecording = !ExitConfirmView.shouldExit(
        ExitConfirmView.defaultIndex(), true);
    var ok = exitIdle && cancelIdle && exitRecording
        && cancelRecording;
    logger.debug("exit confirm guard ok = " + ok);
    return ok;
}

(:test)
function testGpsHeadingFreshness(logger as Test.Logger) as Boolean {
    // Walking: fresh GPS heading wins over compass. After the GPS
    // reading ages out, the compass may take over again.
    var walking = RouteView.headingSource(
        1.2, RouteView.isFreshReading(10000, 9000, 5000), true) == 1;
    var stale = RouteView.headingSource(
        1.2, RouteView.isFreshReading(16000, 9000, 5000), true) == 2;
    var missing = !RouteView.isFreshReading(10000, null, 5000);
    logger.debug("gps heading freshness walking=" + walking
                 + " stale=" + stale);
    return walking && stale && missing;
}

(:test)
function testInitialStateHasNoRoute(logger as Test.Logger) as Boolean {
    // Issue #107: no sample route at startup.
    var view = new RouteView();
    logger.debug("hasData=" + view.hasData());
    return !view.hasData() && !view.hasRoute();
}

(:test)
function testMapStatus(logger as Test.Logger) as Boolean {
    var noData = RouteView.mapStatus(false, false, null, 400, 0) == 3;
    var route = RouteView.mapStatus(true, true, 9999.0, 400, 9999999) == 0;
    var fresh = RouteView.mapStatus(true, false, 100.0, 400, 60000) == 0;
    var out = RouteView.mapStatus(true, false, 401.0, 400, 60000) == 1;
    var old = RouteView.mapStatus(true, false, 100.0, 400, 900001) == 2;
    // Out-of-coverage wins over age: it is the actionable state.
    var outOld = RouteView.mapStatus(true, false, 900.0, 400, 9999999) == 1;
    logger.debug("map status ok");
    return noData && route && fresh && out && old && outOld;
}

(:test)
function testSurroundingMapViewState(logger as Test.Logger) as Boolean {
    var view = new RouteView();
    var data = RouteData.fromStream(
        [0, 1, 2, 400, 35763800, 139869800, 2, -100, 0, 100, 0]);
    if (data == null) {
        return false;
    }
    view.setRouteData(data as RouteData);
    // GPS in map mode must not trigger turn/off-route state.
    view.onGpsMeters(500.0, 500.0, 1000);
    logger.debug("map view hasRoute=" + view.hasRoute());
    return view.hasData() && !view.hasRoute() && !view.isOffRoute();
}

(:test)
function testLayerDrawOrderAndStyles(logger as Test.Logger) as Boolean {
    // Stacking (issue #112): contours bottom, then outlines,
    // waterways, roads, rail/lift/cliff, markers on top.
    var orderOk = RouteView.layerDrawOrder(1) == 0
        && RouteView.layerDrawOrder(2) == 1
        && RouteView.layerDrawOrder(3) == 2
        && RouteView.layerDrawOrder(0) == 3
        && RouteView.layerDrawOrder(4) == 4
        && RouteView.layerDrawOrder(5) == 4
        && RouteView.layerDrawOrder(6) == 4
        && RouteView.layerDrawOrder(7) == 5
        && RouteView.layerDrawOrder(9) == 5;
    // Styles differ by dash/width, never colour: contour
    // dotted, road solid, railway thick solid.
    var contour = RouteView.layerStyle(1);
    var road = RouteView.layerStyle(0);
    var rail = RouteView.layerStyle(4);
    var styleOk = contour[1] > 0 && contour[2] > 0
        && road[0] == 1 && road[1] == 0
        && rail[0] == 2 && rail[1] == 0;
    logger.debug("layer order/style ok");
    return orderOk && styleOk;
}

function routeOnlyData() as RouteData {
    // 3-point route, no underlay (the route-first transfer).
    var data = RouteData.fromStream(
        [3, 0, 0, 1000, 35763800, 139869800,
         0, 0, 100, 0, 200, 50]);
    return data as RouteData;
}

function underlayData() as RouteData {
    // The same route plus one road line, version 5 layout.
    var data = RouteData.fromStreamVersioned(
        [3, 1, 2, 1000, 35763800, 139869800,
         2,
         0,
         0, 0, 100, 0, 200, 50,
         0, 10, 200, 60], 5);
    return data as RouteData;
}

(:test)
function testUnderlayMergeAndStaleDrop(logger as Test.Logger) as Boolean {
    // Issue #65: the follow-up merges into the identical
    // route; a follow-up for a different route is dropped and
    // the displayed underlay is unchanged.
    var view = new RouteView();
    // No route yet: dropped.
    var droppedEmpty = !view.applyUnderlayUpdate(underlayData())
        && view.underlayRoadCount() == 0;
    view.setRouteData(routeOnlyData());
    var merged = view.applyUnderlayUpdate(underlayData())
        && view.underlayRoadCount() == 1
        && view.hasRoute();
    // Different route points: stale follow-up, dropped.
    var stale = RouteData.fromStreamVersioned(
        [3, 1, 2, 1000, 35763800, 139869800,
         2,
         0,
         0, 0, 100, 0, 999, 50,
         0, 10, 200, 60], 5) as RouteData;
    var droppedStale = !view.applyUnderlayUpdate(stale)
        && view.underlayRoadCount() == 1;
    logger.debug("underlay merge=" + merged
                 + " stale=" + droppedStale);
    return droppedEmpty && merged && droppedStale;
}

(:test)
function testUnderlayMergeWhileReversed(logger as Test.Logger) as Boolean {
    // Reversing the route before the follow-up lands must not
    // un-reverse it: the underlay is reversed to match and
    // the reversed flag survives.
    var view = new RouteView();
    view.setRouteData(routeOnlyData());
    view.reverseRoute();
    var merged = view.applyUnderlayUpdate(underlayData());
    logger.debug("reversed merge=" + merged
                 + " reversed=" + view.isReversed());
    return merged && view.isReversed()
        && view.underlayRoadCount() == 1;
}

