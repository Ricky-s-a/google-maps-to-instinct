import Toybox.Activity;
import Toybox.Lang;
import Toybox.Test;

// Run No Evil tests for ActivityRecorder (issues #23, #42):
// code mapping, the pure state-transition table, and the real
// FIT session calls (createSession -> start -> pause/resume ->
// lap -> save/discard) driven through ActivityRecorder in the
// simulator. The real-session tests save/discard simulator
// sessions, so run the test build in the simulator only, never
// sideloaded on a real watch (the save would create a real
// activity). What the simulator cannot prove -- FIT contents
// (sport, laps, heart-rate/GPS samples), Garmin Connect sync,
// and adopting a session left unsaved by a previous app run --
// is listed in watch/README and still needs a real device.

(:test)
function testActivityCodeMapping(logger as Test.Logger) as Boolean {
    // Codes are the wire contract with ActivityType.kt.
    var ok = ActivityRecorder.isValidCode(0)
        && ActivityRecorder.isValidCode(6)
        && ActivityRecorder.isValidCode(7)
        && !ActivityRecorder.isValidCode(8)
        && !ActivityRecorder.isValidCode(-1)
        && ActivityRecorder.labelForCode(0).equals("None")
        && ActivityRecorder.labelForCode(1).equals("Walk")
        && ActivityRecorder.labelForCode(3).equals("Trail Run")
        && ActivityRecorder.labelForCode(7).equals("Motorbike")
        && ActivityRecorder.labelForCode(99).equals("None")
        && ActivityRecorder.sportForCode(1)
            == Activity.SPORT_WALKING
        && ActivityRecorder.sportForCode(2)
            == Activity.SPORT_RUNNING
        && ActivityRecorder.sportForCode(3)
            == Activity.SPORT_RUNNING
        && ActivityRecorder.sportForCode(4)
            == Activity.SPORT_HIKING
        && ActivityRecorder.sportForCode(5)
            == Activity.SPORT_MOUNTAINEERING
        && ActivityRecorder.sportForCode(6)
            == Activity.SPORT_CYCLING
        && ActivityRecorder.sportForCode(7)
            == Activity.SPORT_MOTORCYCLING
        && ActivityRecorder.subSportForCode(3)
            == Activity.SUB_SPORT_TRAIL
        && ActivityRecorder.subSportForCode(1)
            == Activity.SUB_SPORT_GENERIC;
    logger.debug("activity code mapping ok = " + ok);
    return ok;
}

(:test)
function testRecorderStateTransitions(logger as Test.Logger)
        as Boolean {
    // States: 0 idle, 1 recording, 2 paused, 3 confirming.
    // Events: 0 start, 1 pause, 2 resume, 3 finish request,
    // 4 save, 5 discard, 6 cancel finish, 7 lap.
    var ok = ActivityRecorder.nextState(0, 0, false) == 1
        // Idle ignores everything but start.
        && ActivityRecorder.nextState(0, 1, false) == 0
        && ActivityRecorder.nextState(0, 4, false) == 0
        // Recording: pause, lap stays, finish confirms.
        && ActivityRecorder.nextState(1, 1, false) == 2
        && ActivityRecorder.nextState(1, 7, false) == 1
        && ActivityRecorder.nextState(1, 3, false) == 3
        // Save/discard without confirmation do nothing: a stray
        // press cannot end the recording.
        && ActivityRecorder.nextState(1, 4, false) == 1
        && ActivityRecorder.nextState(1, 5, false) == 1
        && ActivityRecorder.nextState(2, 4, false) == 2
        // Paused: resume, finish confirms, lap does nothing.
        && ActivityRecorder.nextState(2, 2, false) == 1
        && ActivityRecorder.nextState(2, 3, false) == 3
        && ActivityRecorder.nextState(2, 7, false) == 2
        // Confirming: save/discard end, cancel returns to the
        // state the confirmation was opened from.
        && ActivityRecorder.nextState(3, 4, true) == 0
        && ActivityRecorder.nextState(3, 5, false) == 0
        && ActivityRecorder.nextState(3, 6, true) == 1
        && ActivityRecorder.nextState(3, 6, false) == 2
        // Confirming ignores pause/resume/lap/start.
        && ActivityRecorder.nextState(3, 1, true) == 3
        && ActivityRecorder.nextState(3, 0, true) == 3;
    logger.debug("recorder transitions ok = " + ok);
    return ok;
}

(:test)
function testRecorderRejectsNoRecordingAndUnknown(
        logger as Test.Logger) as Boolean {
    var recorder = new ActivityRecorder();
    // Code 0 (no recording) and unknown codes never create a
    // session, so these are safe to call without a device.
    var ok = !recorder.startForRoute(0)
        && !recorder.startForRoute(99)
        && !recorder.isActive()
        && recorder.state() == 0
        && recorder.elapsedMs() == 0
        // Finish/save/discard/pause/lap are no-ops while idle.
        && !recorder.requestFinish()
        && !recorder.confirmSave()
        && !recorder.confirmDiscard()
        && !recorder.cancelFinish()
        && !recorder.togglePause()
        && !recorder.addLap();
    logger.debug("recorder idle guards ok = " + ok);
    return ok;
}

(:test)
function testFormatElapsed(logger as Test.Logger) as Boolean {
    var ok = ActivityRecorder.formatElapsed(0).equals("0:00")
        && ActivityRecorder.formatElapsed(9000).equals("0:09")
        && ActivityRecorder.formatElapsed(754000).equals("12:34")
        && ActivityRecorder.formatElapsed(3723000).equals("1:02:03")
        && ActivityRecorder.formatElapsed(-5000).equals("0:00");
    logger.debug("format elapsed ok = " + ok);
    return ok;
}

// Best-effort cleanup for the real-session tests below: if a step
// fails or throws mid-flow, discard whatever session is still
// open so it cannot leak into the next test (createSession would
// otherwise hand the leftover session to that test).
function discardActiveSession(recorder as ActivityRecorder,
                              logger as Test.Logger) as Void {
    try {
        if (recorder.isRecording() || recorder.isPaused()) {
            recorder.requestFinish();
        }
        if (recorder.isConfirming()) {
            recorder.confirmDiscard();
        }
    } catch (ex) {
        logger.debug("session cleanup failed: "
                     + ex.getErrorMessage());
    }
}

// Real FIT session, save path (issue #42): createSession ->
// start -> lap -> pause/resume -> finish confirmation -> cancel
// -> finish -> save, driven through ActivityRecorder exactly as
// RouteView/RouteDelegate drive it. Verified in the simulator;
// the FIT file contents, heart-rate/GPS samples in it, and the
// Garmin Connect sync after save cannot be read back from a
// test and still need a real device (see watch/README).
(:test)
function testRealSessionSaveFlow(logger as Test.Logger) as Boolean {
    var recorder = new ActivityRecorder();
    var ok = true;
    try {
        // Each step is evaluated before `ok` so a failed step
        // never short-circuits the rest of the flow (and its
        // cleanup) away.
        ok = recorder.startForRoute(1) && ok;
        ok = recorder.state() == 1 && recorder.code() == 1
            && recorder.isRecording() && recorder.isActive()
            && recorder.elapsedMs() >= 0 && ok;
        // A re-sent route must not restart or re-type the
        // running session.
        ok = !recorder.startForRoute(6) && recorder.code() == 1
            && recorder.state() == 1 && ok;
        ok = recorder.addLap() && ok;
        // Save/discard without the finish confirmation are
        // no-ops on the real session too.
        ok = !recorder.confirmSave() && !recorder.confirmDiscard()
            && recorder.state() == 1 && ok;
        ok = recorder.togglePause() && recorder.state() == 2
            && recorder.isPaused() && ok;
        // The elapsed timer is frozen while paused (exact: it
        // is derived from the pause start, not from now).
        var pausedElapsed = recorder.elapsedMs();
        ok = recorder.elapsedMs() == pausedElapsed
            && !recorder.addLap() && ok;
        ok = recorder.togglePause() && recorder.state() == 1
            && recorder.isRecording() && ok;
        ok = recorder.requestFinish() && recorder.state() == 3
            && recorder.isConfirming() && ok;
        var confirmingElapsed = recorder.elapsedMs();
        ok = recorder.elapsedMs() == confirmingElapsed
            && !recorder.togglePause() && !recorder.addLap()
            && !recorder.requestFinish()
            && !recorder.startForRoute(2)
            && recorder.state() == 3 && ok;
        // Cancelling returns to recording, timer running again.
        ok = recorder.cancelFinish() && recorder.state() == 1
            && recorder.isRecording() && ok;
        ok = recorder.requestFinish() && recorder.confirmSave()
            && recorder.state() == 0 && recorder.code() == 0
            && !recorder.isActive() && recorder.elapsedMs() == 0
            && ok;
    } catch (ex) {
        logger.debug("real session save flow threw: "
                     + ex.getErrorMessage());
        discardActiveSession(recorder, logger);
        return false;
    }
    if (recorder.isActive()) {
        discardActiveSession(recorder, logger);
        ok = false;
    }
    logger.debug("real session save flow ok = " + ok);
    return ok;
}

// Real FIT session, discard path (issue #42), finishing from
// the paused state: cancel must return to paused (not resume),
// and discard must close the session back to idle.
(:test)
function testRealSessionDiscardFromPausedFlow(
        logger as Test.Logger) as Boolean {
    var recorder = new ActivityRecorder();
    var ok = true;
    try {
        // Trail Run also exercises the trail sub-sport.
        ok = recorder.startForRoute(3) && recorder.state() == 1
            && recorder.code() == 3 && ok;
        ok = recorder.togglePause() && recorder.state() == 2
            && ok;
        var pausedElapsed = recorder.elapsedMs();
        ok = recorder.requestFinish() && recorder.state() == 3
            && recorder.elapsedMs() == pausedElapsed && ok;
        // Opened from paused, so cancelling returns to paused.
        ok = recorder.cancelFinish() && recorder.state() == 2
            && recorder.isPaused() && ok;
        ok = recorder.togglePause() && recorder.state() == 1
            && ok;
        ok = recorder.togglePause() && recorder.state() == 2
            && ok;
        ok = recorder.requestFinish()
            && recorder.confirmDiscard()
            && recorder.state() == 0 && recorder.code() == 0
            && !recorder.isActive() && recorder.elapsedMs() == 0
            && ok;
    } catch (ex) {
        logger.debug("real session discard flow threw: "
                     + ex.getErrorMessage());
        discardActiveSession(recorder, logger);
        return false;
    }
    if (recorder.isActive()) {
        discardActiveSession(recorder, logger);
        ok = false;
    }
    logger.debug("real session discard flow ok = " + ok);
    return ok;
}

// Every activity code must be accepted by a real createSession
// (sport/sub-sport pair) in the simulator, and sessions must be
// creatable again after the previous one was discarded.
(:test)
function testRealSessionEveryActivityCode(
        logger as Test.Logger) as Boolean {
    var ok = true;
    for (var code = 1; code <= 6; code += 1) {
        var recorder = new ActivityRecorder();
        try {
            ok = recorder.startForRoute(code)
                && recorder.state() == 1
                && recorder.code() == code && ok;
            ok = recorder.requestFinish()
                && recorder.confirmDiscard()
                && recorder.state() == 0
                && !recorder.isActive() && ok;
        } catch (ex) {
            logger.debug("real session code " + code + " threw: "
                         + ex.getErrorMessage());
            discardActiveSession(recorder, logger);
            ok = false;
        }
        if (recorder.isActive()) {
            discardActiveSession(recorder, logger);
            ok = false;
        }
    }
    logger.debug("real session every code ok = " + ok);
    return ok;
}


(:test)
function testSaveFailureItems(logger as Test.Logger) as Boolean {
    var items = RouteView.confirmItemsAfterFailure();
    logger.debug("save failure items=" + items[0]);
    return items.size() == 3
        && items[0].equals("Retry Save")
        && items[1].equals("Discard")
        && items[2].equals("Cancel");
}
