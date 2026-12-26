import Toybox.Lang;
import Toybox.Test;

// Run No Evil tests for the activity data screen field
// formatting and page switching (issue #102). Excluded
// from normal builds.

(:test)
function testActivityTimerFormat(logger as Test.Logger)
        as Boolean {
    // Native-style h:mm:ss at any length; paused time is
    // already excluded by ActivityRecorder.elapsedMs, whose
    // pause accounting is covered in ActivityRecorderTest.
    var ok = ActivityScreenView.formatTimer(0).equals("0:00:00")
        && ActivityScreenView.formatTimer(9000).equals("0:00:09")
        && ActivityScreenView.formatTimer(754000).equals("0:12:34")
        && ActivityScreenView.formatTimer(3723000)
            .equals("1:02:03")
        && ActivityScreenView.formatTimer(36000000)
            .equals("10:00:00")
        && ActivityScreenView.formatTimer(-5000).equals("0:00:00");
    logger.debug("timer format ok = " + ok);
    return ok;
}

(:test)
function testActivityPaceAndSpeedFormat(logger as Test.Logger)
        as Boolean {
    // 3.0 m/s = 5'33"/km; 2.78 m/s = 10.0 km/h. Standstill
    // and missing values read as placeholders, not zeros.
    var ok = ActivityScreenView.formatPace(3.0).equals("5'33\"")
        && ActivityScreenView.formatPace(1.4).equals("11'54\"")
        && ActivityScreenView.formatPace(0.0).equals("--'--\"")
        && ActivityScreenView.formatPace(0.4).equals("--'--\"")
        && ActivityScreenView.formatPace(null).equals("--'--\"")
        && ActivityScreenView.formatSpeedKmh(2.78).equals("10.0")
        && ActivityScreenView.formatSpeedKmh(0.0).equals("0.0")
        && ActivityScreenView.formatSpeedKmh(null).equals("--.-")
        // Cycling (code 6) shows speed, foot sports pace.
        && !ActivityScreenView.usesPace(6)
        && ActivityScreenView.usesPace(1)
        && ActivityScreenView.usesPace(2);
    logger.debug("pace/speed format ok = " + ok);
    return ok;
}

(:test)
function testActivityDistanceFieldFormat(logger as Test.Logger)
        as Boolean {
    var ok = ActivityScreenView.formatDistanceField(null)
            .equals("--")
        && ActivityScreenView.formatDistanceField(0.0)
            .equals("0m")
        && ActivityScreenView.formatDistanceField(850.4)
            .equals("850m")
        && ActivityScreenView.formatDistanceField(1234.0)
            .equals("1.23km")
        && ActivityScreenView.formatDistanceField(10000.0)
            .equals("10.00km")
        && ActivityScreenView.formatWhole(null).equals("--")
        && ActivityScreenView.formatWhole(72).equals("72")
        && ActivityScreenView.formatMeters(null).equals("--")
        && ActivityScreenView.formatMeters(123).equals("123m");
    logger.debug("distance field format ok = " + ok);
    return ok;
}

(:test)
function testActivityPageSwitching(logger as Test.Logger)
        as Boolean {
    // Three pages (timer, HR, navigation/ETA issue #108),
    // Up/Down wrap at both ends like the native data pages.
    var ok = ActivityScreenView.pageCount() == 3
        && ActivityScreenView.movedPage(0, 1) == 1
        && ActivityScreenView.movedPage(1, 1) == 2
        && ActivityScreenView.movedPage(2, 1) == 0
        && ActivityScreenView.movedPage(0, -1) == 2
        && ActivityScreenView.movedPage(2, -1) == 1
        && ActivityScreenView.formatNextTurn(390.0, -1)
            .equals("L 390m")
        && ActivityScreenView.formatNextTurn(390.0, 1)
            .equals("R 390m")
        && ActivityScreenView.formatNextTurn(390.0, 0)
            .equals("390m")
        && ActivityScreenView.formatNextTurn(null, -1)
            .equals("--");
    logger.debug("page switching ok = " + ok);
    return ok;
}
