import Toybox.Lang;
import Toybox.Test;

// Run No Evil tests for the activity data screen field
// formatting and page switching (issues #102, #133).
// Excluded from normal builds.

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
        && ActivityScreenView.formatMeters(123.4).equals("123m");
    logger.debug("distance field format ok = " + ok);
    return ok;
}

(:test)
function testActivityPageSwitching(logger as Test.Logger)
        as Boolean {
    // Four pages (main, HR, navigation/ETA issue #108,
    // TIME OF DAY issue #133), Up/Down wrap at both ends
    // like the native data pages; Up from page 1 reaches
    // the clock page in one press.
    var ok = ActivityScreenView.pageCount() == 4
        && ActivityScreenView.movedPage(0, 1) == 1
        && ActivityScreenView.movedPage(1, 1) == 2
        && ActivityScreenView.movedPage(2, 1) == 3
        && ActivityScreenView.movedPage(3, 1) == 0
        && ActivityScreenView.movedPage(0, -1) == 3
        && ActivityScreenView.movedPage(3, -1) == 2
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

(:test)
function testActivityTimerSubscriptSplit(logger as Test.Logger)
        as Boolean {
    // Issue #133: seconds render as a small subscript, so
    // the timer splits into a large h:mm main part and a
    // ":ss" subscript that recombine into formatTimer.
    var ok = ActivityScreenView.formatTimerMain(0).equals("0:00")
        && ActivityScreenView.formatTimerSeconds(0).equals(":00")
        && ActivityScreenView.formatTimerMain(754000)
            .equals("0:12")
        && ActivityScreenView.formatTimerSeconds(754000)
            .equals(":34")
        && ActivityScreenView.formatTimerMain(3723000)
            .equals("1:02")
        && ActivityScreenView.formatTimerSeconds(3723000)
            .equals(":03")
        && ActivityScreenView.formatTimerMain(-5000)
            .equals("0:00")
        && ActivityScreenView.formatTimerSeconds(-5000)
            .equals(":00");
    logger.debug("timer subscript split ok = " + ok);
    return ok;
}

(:test)
function testActivityClockAndDateFormat(logger as Test.Logger)
        as Boolean {
    // TIME OF DAY page (issue #133): 24-hour devices show
    // the hour as-is with no suffix; 12-hour devices map
    // 0/12 to 12 and carry AM/PM. Gregorian day_of_week is
    // 1 for Sunday, so 7 is Saturday.
    var ok = ActivityScreenView.formatClockMain(14, 5, true)
            .equals("14:05")
        && ActivityScreenView.formatClockMain(0, 5, true)
            .equals("0:05")
        && ActivityScreenView.formatClockSuffix(14, true)
            .equals("")
        && ActivityScreenView.formatClockMain(0, 5, false)
            .equals("12:05")
        && ActivityScreenView.formatClockSuffix(0, false)
            .equals("AM")
        && ActivityScreenView.formatClockMain(12, 5, false)
            .equals("12:05")
        && ActivityScreenView.formatClockSuffix(12, false)
            .equals("PM")
        && ActivityScreenView.formatClockMain(13, 5, false)
            .equals("1:05")
        && ActivityScreenView.formatClockSuffix(13, false)
            .equals("PM")
        && ActivityScreenView.formatDate(7, 27, 12)
            .equals("SAT 27 DEC")
        && ActivityScreenView.formatDate(1, 1, 1)
            .equals("SUN 1 JAN")
        && ActivityScreenView.formatDate(0, 1, 13)
            .equals("--- 1 ---");
    logger.debug("clock/date format ok = " + ok);
    return ok;
}

(:test)
function testActivityGpsStatusFormat(logger as Test.Logger)
        as Boolean {
    // Clock-page subwindow GPS status from
    // Position.Info.accuracy quality values.
    var ok = ActivityScreenView.gpsStatusText(0).equals("--")
        && ActivityScreenView.gpsStatusText(1).equals("LAST")
        && ActivityScreenView.gpsStatusText(2).equals("POOR")
        && ActivityScreenView.gpsStatusText(3).equals("OK")
        && ActivityScreenView.gpsStatusText(4).equals("GOOD")
        && ActivityScreenView.gpsBars(0) == 0
        && ActivityScreenView.gpsBars(2) == 2
        && ActivityScreenView.gpsBars(4) == 4
        && ActivityScreenView.gpsBars(9) == 4
        && ActivityScreenView.gpsBars(-1) == 0;
    logger.debug("gps status format ok = " + ok);
    return ok;
}
