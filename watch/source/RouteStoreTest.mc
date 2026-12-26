import Toybox.Lang;
import Toybox.Test;

// Run No Evil tests for route/recording persistence
// (issue #70): the pure encode/decode/checksum helpers, a
// Storage round-trip in the simulator, restoring a route
// without auto-starting its recording, the manual-start
// menu, freshness boundaries, and adopting a paused
// recording snapshot in a fresh recorder. Storage tests
// clear the store before and after so they cannot leak
// into other tests (production code never clears both).
// What the simulator cannot prove -- the FIT session really
// surviving an app exit on a real watch, and Storage limits
// on device -- still needs a real-device check.

(:test)
function testRouteStoreChunkRoundTrip(
        logger as Test.Logger) as Boolean {
    // 2000 ints span five 400-int chunks.
    var stream = new Array<Number>[2000];
    for (var i = 0; i < 2000; i += 1) {
        stream[i] = i * 3 - 1000;
    }
    var chunks = [
        RouteStore.splitChunk(stream, 0),
        RouteStore.splitChunk(stream, 1),
        RouteStore.splitChunk(stream, 2),
        RouteStore.splitChunk(stream, 3),
        RouteStore.splitChunk(stream, 4)
    ];
    var joined = RouteStore.joinChunks(chunks, 2000);
    var ok = RouteStore.chunkCountFor(2000) == 5
        && RouteStore.chunkCountFor(400) == 1
        && RouteStore.chunkCountFor(401) == 2
        && chunks[0].size() == 400
        && chunks[4].size() == 400
        && joined != null
        && (joined as Array<Number>)[0] == -1000
        && (joined as Array<Number>)[1999] == 4997
        && RouteStore.checksum(joined as Array<Number>)
            == RouteStore.checksum(stream)
        // A short or missing chunk never reassembles.
        && RouteStore.joinChunks(chunks, 2001) == null
        && RouteStore.joinChunks(
               [chunks[0], chunks[1]], 2000) == null;
    // One flipped int changes the checksum.
    var corrupt = RouteStore.splitChunk(stream, 0);
    corrupt[0] = corrupt[0] + 1;
    ok = ok && RouteStore.checksum(corrupt)
        != RouteStore.checksum(chunks[0]);
    logger.debug("route store chunks ok = " + ok);
    return ok;
}

(:test)
function testRouteStoreMetaValidation(
        logger as Test.Logger) as Boolean {
    var meta = [1, 1, 2000, 5, 3, 1, 1700000000, 1,
                1699999900, 42, 12345];
    var decoded = RouteStore.decodeMeta(meta);
    var ok = decoded != null
        && (decoded as Array<Number>)[1] == 1
        && (decoded as Array<Number>)[3] == 5
        && (decoded as Array<Number>)[7] == 1
        && RouteStore.decodeMeta(null) == null
        && RouteStore.decodeMeta("route") == null
        && RouteStore.decodeMeta([1, 0, 6]) == null;
    // Each field is range-checked whole.
    var bad = [1, 0, 2000, 5, 3, 1, 1700000000, 0, 0, 0, 1];
    bad[0] = 2;
    ok = ok && RouteStore.decodeMeta(bad) == null;
    bad = [1, 0, 2000, 5, 3, 1, 1700000000, 0, 0, 0, 1];
    bad[3] = 2;
    ok = ok && RouteStore.decodeMeta(bad) == null;
    bad = [1, 0, 2000, 5, 3, 1, 1700000000, 0, 0, 0, 1];
    bad[5] = 99;
    ok = ok && RouteStore.decodeMeta(bad) == null;
    logger.debug("route store meta ok = " + ok);
    return ok;
}

(:test)
function testRecordingSnapshotValidation(
        logger as Test.Logger) as Boolean {
    var encoded = [1, 1, 2, 1700000000, 60000, 1700000600];
    var decoded = RouteStore.decodeRecording(encoded);
    var ok = decoded != null
        && (decoded as StoredRecording).code == 1
        && (decoded as StoredRecording).state == 2
        && (decoded as StoredRecording).pausedTotalMs == 60000
        && RouteStore.decodeRecording(null) == null
        // Idle/confirming and no-recording codes are never
        // a recoverable snapshot.
        && RouteStore.decodeRecording(
               [1, 0, 1, 1700000000, 0, 0]) == null
        && RouteStore.decodeRecording(
               [1, 1, 0, 1700000000, 0, 0]) == null
        && RouteStore.decodeRecording(
               [1, 1, 3, 1700000000, 0, 0]) == null;
    logger.debug("recording snapshot ok = " + ok);
    return ok;
}

(:test)
function testRouteFreshnessBoundaries(
        logger as Test.Logger) as Boolean {
    var now = 1700000000;
    // 0 fresh, 1 stale, 2 unknown; 30-minute window, 5-minute
    // future clock-skew allowance (issues #70, #64).
    var ok = RouteView.routeFreshness(now, now) == 0
        && RouteView.routeFreshness(now - 1800, now) == 0
        && RouteView.routeFreshness(now - 1801, now) == 1
        && RouteView.routeFreshness(now + 300, now) == 0
        && RouteView.routeFreshness(now + 301, now) == 1
        && RouteView.routeFreshness(0, now) == 2;
    logger.debug("route freshness ok = " + ok);
    return ok;
}

(:test)
function testPendingStartMenu(logger as Test.Logger)
        as Boolean {
    // Idle with a pending code gains Start first; without
    // one the menu is the existing Pan/Reverse pair, and
    // recording menus never gain Start.
    var ok = RouteView.menuItemsWithPending(0, 1).size() == 3
        && RouteView.menuItemsWithPending(0, 1)[0].equals("Start")
        && RouteView.menuActionWithPending(0, 0, 1) == 7
        && RouteView.menuActionWithPending(0, 1, 1) == 1
        && RouteView.menuActionWithPending(0, 2, 1) == 6
        && RouteView.menuItems(0).size() == 2
        && RouteView.menuAction(0, 0) == 1
        && RouteView.menuAction(0, 1) == 6
        && RouteView.menuItemsWithPending(1, 1).size() == 6;
    logger.debug("pending start menu ok = " + ok);
    return ok;
}

(:test)
function testRouteStorageRoundTrip(
        logger as Test.Logger) as Boolean {
    RouteStore.clearAll();
    var data = RouteData.sample();
    data.activityCode = 1;
    data.sentAtEpochSec = 1699999900;
    data.transferId = 42;
    var saved = RouteStore.saveRoute(data, 1700000000, true);
    var loaded = RouteStore.loadRoute();
    var ok = saved && loaded != null;
    if (loaded != null) {
        var route = loaded as StoredRoute;
        ok = ok && route.receivedAtEpochSec == 1700000000
            && route.reversed
            && route.data.routePointCount
                == data.routePointCount
            && route.data.distanceMeters == data.distanceMeters
            && route.data.activityCode == 1
            && route.data.sentAtEpochSec == 1699999900
            && route.data.transferId == 42
            && route.data.stream.size() == data.stream.size()
            && route.data.routeX(6) == data.routeX(6);
    }
    // A second save (the other slot) replaces the first.
    var newer = RouteData.sample();
    ok = ok && RouteStore.saveRoute(newer, 1700001000, false);
    var reloaded = RouteStore.loadRoute();
    ok = ok && reloaded != null
        && (reloaded as StoredRoute).receivedAtEpochSec
            == 1700001000
        && !(reloaded as StoredRoute).reversed
        && (reloaded as StoredRoute).data.activityCode == 0;
    RouteStore.clearAll();
    ok = ok && RouteStore.loadRoute() == null;
    logger.debug("route storage round trip ok = " + ok);
    return ok;
}

(:test)
function testRestoreRouteDoesNotAutoStart(
        logger as Test.Logger) as Boolean {
    RouteStore.clearAll();
    // A route received two hours ago with a walk recording
    // attached, as if the app was closed since.
    var data = RouteData.sample();
    data.activityCode = 1;
    var receivedAt = RouteStore.nowEpochSec() - 7200;
    var ok = RouteStore.saveRoute(data, receivedAt, false);
    var view = new RouteView();
    ok = ok && view.restorePersistedState()
        && view.hasRoute()
        && view.isRestoredRoute()
        // Past the freshness window: visibly old, and the
        // recording did not start by itself.
        && view.isStaleRoute()
        && !view.isRecordingActive()
        // It is waiting for the manual menu start instead.
        && view.pendingActivityCode() == 1;
    RouteStore.clearAll();
    logger.debug("restore without auto-start ok = " + ok);
    return ok;
}

(:test)
function testRecoverPausedRecording(
        logger as Test.Logger) as Boolean {
    RouteStore.clearAll();
    var first = new ActivityRecorder();
    var ok = first.startForRoute(1);
    if (ok) {
        ok = first.togglePause() && first.isPaused();
    }
    // The snapshot the pause persisted is what a fresh
    // recorder (the next app launch) adopts.
    var stored = RouteStore.loadRecording();
    ok = ok && stored != null
        && (stored as StoredRecording).code == 1
        && (stored as StoredRecording).state == 2;
    var second = new ActivityRecorder();
    if (stored != null) {
        ok = ok && second.recoverRecording(
            stored as StoredRecording)
            && second.isPaused()
            && second.code() == 1
            && second.elapsedMs() >= 0;
    }
    // Finish through the recovered recorder; the snapshot
    // clears only after the discard succeeds.
    if (second.isPaused()) {
        second.requestFinish();
    }
    if (second.isConfirming()) {
        ok = ok && second.confirmDiscard();
    }
    ok = ok && !second.isActive()
        && RouteStore.loadRecording() == null;
    RouteStore.clearAll();
    logger.debug("recover paused recording ok = " + ok);
    return ok;
}

(:test)
function testStaleAndUnknownRoutesDoNotAutoRecord(
        logger as Test.Logger) as Boolean {
    // Issue #64: only a fresh sent time auto-starts. A
    // route sent two hours ago and one with no sent time
    // (old phone app) both display as OLD ROUTE, stay idle,
    // and wait for the manual menu Start.
    RouteStore.clearAll();
    var now = RouteStore.nowEpochSec();
    var ok = RouteView.shouldAutoStartRecording(1, now, now)
        && RouteView.shouldAutoStartRecording(1, now - 1800, now)
        && !RouteView.shouldAutoStartRecording(1, now - 1801, now)
        && !RouteView.shouldAutoStartRecording(1, 0, now)
        && !RouteView.shouldAutoStartRecording(0, now, now);

    var stale = RouteData.sample();
    stale.activityCode = 1;
    stale.sentAtEpochSec = now - 7200;
    stale.transferId = 51;
    var staleView = new RouteView();
    staleView.setRouteData(stale);
    ok = ok && staleView.hasRoute()
        && staleView.isStaleRoute()
        && !staleView.isRecordingActive()
        && staleView.pendingActivityCode() == 1;

    var unknown = RouteData.sample();
    unknown.activityCode = 1;
    unknown.transferId = 52;
    var unknownView = new RouteView();
    unknownView.setRouteData(unknown);
    ok = ok && unknownView.isStaleRoute()
        && !unknownView.isRecordingActive()
        && unknownView.pendingActivityCode() == 1;

    // A late sent time proving the route fresh clears the
    // banner and auto-starts; finish by discarding so the
    // simulator session and snapshot do not leak.
    unknownView.onSentAtReceived(52, RouteStore.nowEpochSec());
    ok = ok && !unknownView.isStaleRoute()
        && unknownView.isRecordingActive();
    if (unknownView.isRecordingActive()) {
        unknownView.onBackButton();
        unknownView.overlayMove(1);
        unknownView.overlaySelect();
    }
    ok = ok && !unknownView.isRecordingActive();
    RouteStore.clearAll();
    logger.debug("stale/unknown no auto-record ok = " + ok);
    return ok;
}
