import Toybox.Activity;
import Toybox.Lang;
import Toybox.Test;

// Run No Evil tests for ActivityRecorder (issue #23): code
// mapping and the pure state-transition table. The real FIT
// session calls are not exercised here; they need the simulator
// activity-recording support / a real device (see watch/README).

(:test)
function testActivityCodeMapping(logger as Test.Logger) as Boolean {
    // Codes are the wire contract with ActivityType.kt.
    var ok = ActivityRecorder.isValidCode(0)
        && ActivityRecorder.isValidCode(6)
        && !ActivityRecorder.isValidCode(7)
        && !ActivityRecorder.isValidCode(-1)
        && ActivityRecorder.labelForCode(0).equals("None")
        && ActivityRecorder.labelForCode(1).equals("Walk")
        && ActivityRecorder.labelForCode(3).equals("Trail Run")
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
