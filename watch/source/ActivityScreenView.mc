import Toybox.Activity;
import Toybox.Graphics;
import Toybox.Lang;
import Toybox.Position;
import Toybox.System;
import Toybox.Time;
import Toybox.Time.Gregorian;
import Toybox.Timer;
import Toybox.WatchUi;

// Activity data screen (issues #102, #133), modelled on the
// layout conventions of the native Garmin activity data
// pages (no native assets or fonts): three stacked fields
// separated by divider lines, a small uppercase label over a
// large value in each field, the timer's seconds as a small
// subscript, and heart rate (heart mark + value) in the
// top-right subwindow. Up/Down switch pages, Enter pauses /
// resumes (the native start/stop button), Back returns to
// the map, Menu (hold Up) opens the recording menu (lap,
// finish, pan). It is opened from the recording menu's
// "Data" item, so every existing map button keeps its
// meaning: Up/Down zoom, Enter heading-up toggle, Menu pan /
// recording menu, Back finish / exit confirmation.
//
// Pages: 1 DISTANCE / TIMER / PACE (SPEED for cycling),
// 2 ASCENT / HEART RATE / CALORIES, 3 REMAINING / ETA /
// NEXT TURN (navigation, issue #108), 4 TIME OF DAY (clock
// face with the date and elapsed timer below, GPS status in
// the subwindow instead of heart rate, issue #133). Page 4
// sits after the existing pages so their Up/Down order is
// unchanged; Up from page 1 wraps straight to the clock.
//
// The map itself shows no REC / PAUSE / elapsed indicator
// (ADR-0004); the elapsed time and the paused state live
// only here and in the recording menu title. With no
// recording active this screen is never pushed, so
// No-recording navigation has no ETA or clock page (known
// limitation, recorded on issue #108).
//
// Values come from Activity.getActivityInfo() for the
// in-app session, except the timer, which uses the
// recorder's own elapsed time (pause time excluded, the
// same value the menu title shows). Fields the device has
// no value for yet (no GPS distance, no heart-rate lock)
// read "--" instead of a misleading zero. In the simulator
// most fields stay "--" because there is no GPS/HR feed;
// only the timer and the clock run.
class ActivityScreenView extends WatchUi.View {
    private var _routeView as RouteView;
    private var _page as Number = 0;
    private var _refreshTimer as Timer.Timer?;

    function initialize(routeView as RouteView) {
        View.initialize();
        _routeView = routeView;
    }

    static function pageCount() as Number {
        return 4;
    }

    // Next-turn field on the navigation page: direction letter
    // plus distance ("L 390m"), plain distance when no turn
    // direction remains, "--" when there is no next turn.
    static function formatNextTurn(meters as Float?,
                                   direction as Number)
            as String {
        if (meters == null) {
            return "--";
        }
        var distance = RouteView.formatDistance(meters);
        if (direction < 0) {
            return "L " + distance;
        }
        if (direction > 0) {
            return "R " + distance;
        }
        return distance;
    }

    // Up/Down page switch, wrapping at both ends like the
    // native data pages.
    static function movedPage(page as Number, delta as Number)
            as Number {
        var count = pageCount();
        return (page + delta + count) % count;
    }

    function page() as Number {
        return _page;
    }

    function movePage(delta as Number) as Void {
        _page = movedPage(_page, delta);
        WatchUi.requestUpdate();
    }

    // Timer split for the native-style subscript seconds:
    // the large part is h:mm at any length, so the field
    // does not change shape at the one-hour mark, and the
    // small part carries the colon (":34").
    static function formatTimerMain(elapsedMs as Number)
            as String {
        var totalSeconds = elapsedMs / 1000;
        if (totalSeconds < 0) {
            totalSeconds = 0;
        }
        var minutes = (totalSeconds / 60) % 60;
        var hours = totalSeconds / 3600;
        return hours.toString() + ":" + twoDigits(minutes);
    }

    static function formatTimerSeconds(elapsedMs as Number)
            as String {
        var totalSeconds = elapsedMs / 1000;
        if (totalSeconds < 0) {
            totalSeconds = 0;
        }
        return ":" + twoDigits(totalSeconds % 60);
    }

    static function formatTimer(elapsedMs as Number) as String {
        return formatTimerMain(elapsedMs)
            + formatTimerSeconds(elapsedMs);
    }

    static function twoDigits(value as Number) as String {
        return value < 10
            ? "0" + value.toString() : value.toString();
    }

    // Clock face (issue #133): large h:mm honouring the
    // device 24-hour setting, seconds as a small subscript
    // like the timer, AM/PM only in 12-hour mode.
    static function formatClockMain(hour as Number,
                                    minute as Number,
                                    is24Hour as Boolean)
            as String {
        var shownHour = hour;
        if (!is24Hour) {
            shownHour = hour % 12;
            if (shownHour == 0) {
                shownHour = 12;
            }
        }
        return shownHour.toString() + ":" + twoDigits(minute);
    }

    static function formatClockSuffix(hour as Number,
                                      is24Hour as Boolean)
            as String {
        if (is24Hour) {
            return "";
        }
        return hour < 12 ? "AM" : "PM";
    }

    // Date line under the clock: "SAT 27 DEC".
    // dayOfWeek follows Gregorian.info: 1 is Sunday.
    static function formatDate(dayOfWeek as Number,
                               day as Number,
                               month as Number) as String {
        var weekdays = ["SUN", "MON", "TUE", "WED", "THU",
                        "FRI", "SAT"];
        var months = ["JAN", "FEB", "MAR", "APR", "MAY",
                      "JUN", "JUL", "AUG", "SEP", "OCT",
                      "NOV", "DEC"];
        var weekday = dayOfWeek >= 1 && dayOfWeek <= 7
            ? weekdays[dayOfWeek - 1] : "---";
        var monthName = month >= 1 && month <= 12
            ? months[month - 1] : "---";
        return weekday + " " + day.toString() + " "
            + monthName;
    }

    // GPS status for the clock page subwindow, from
    // Position.Info.accuracy (QUALITY_* values: 0 not
    // available, 1 last known, 2 poor, 3 usable, 4 good).
    // The bar count mirrors the same scale.
    static function gpsStatusText(accuracy as Number)
            as String {
        if (accuracy == 1) {
            return "LAST";
        }
        if (accuracy == 2) {
            return "POOR";
        }
        if (accuracy == 3) {
            return "OK";
        }
        if (accuracy >= 4) {
            return "GOOD";
        }
        return "--";
    }

    static function gpsBars(accuracy as Number) as Number {
        if (accuracy < 0) {
            return 0;
        }
        return accuracy > 4 ? 4 : accuracy;
    }

    // Pace for foot sports, speed for cycling, like the
    // native pages. Activity codes mirror ActivityRecorder:
    // 6 is cycling.
    static function usesPace(code as Number) as Boolean {
        return code != 6;
    }

    // min/km pace from m/s. Below walking speed the pace is
    // meaningless (and explodes toward infinity), so it
    // reads "--'--\"" like the native page at a standstill.
    static function formatPace(speedMps as Float?) as String {
        if (speedMps == null || speedMps < 0.5) {
            return "--'--\"";
        }
        var secondsPerKm = (1000.0 / speedMps + 0.5).toNumber();
        return (secondsPerKm / 60).toString() + "'"
            + twoDigits(secondsPerKm % 60) + "\"";
    }

    static function formatSpeedKmh(speedMps as Float?) as String {
        if (speedMps == null || speedMps < 0.0) {
            return "--.-";
        }
        var tenths = (speedMps * 36.0 + 0.5).toNumber();
        return (tenths / 10).toString() + "."
            + (tenths % 10).toString();
    }

    // Distance field: whole meters under 1 km, two-decimal
    // km above (native data-field style), "--" without a
    // value.
    static function formatDistanceField(meters as Float?)
            as String {
        if (meters == null || meters < 0.0) {
            return "--";
        }
        if (meters < 1000.0) {
            return meters.toNumber().toString() + "m";
        }
        var hundredths = (meters / 10.0 + 0.5).toNumber();
        return (hundredths / 100).toString() + "."
            + twoDigits(hundredths % 100) + "km";
    }

    static function formatWhole(value as Number?) as String {
        return value == null ? "--" : value.toString();
    }

    // totalAscent is a Float in ActivityInfo; show whole
    // meters like the native field, not "123.000000m".
    static function formatMeters(value as Float?) as String {
        return value == null
            ? "--" : value.toNumber().toString() + "m";
    }

    function onShow() as Void {
        // One-second refresh so the timer and clock tick
        // like the native pages; stopped in onHide so the
        // map does not redraw for a page nobody sees.
        _refreshTimer = new Timer.Timer();
        (_refreshTimer as Timer.Timer).start(
            method(:onRefresh), 1000, true);
    }

    function onHide() as Void {
        if (_refreshTimer != null) {
            (_refreshTimer as Timer.Timer).stop();
            _refreshTimer = null;
        }
    }

    function onRefresh() as Void {
        WatchUi.requestUpdate();
    }

    function onUpdate(dc as Graphics.Dc) as Void {
        var width = dc.getWidth();
        var height = dc.getHeight();
        dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_WHITE);
        dc.fillRectangle(0, 0, width, height);
        dc.setColor(Graphics.COLOR_BLACK, Graphics.COLOR_TRANSPARENT);

        // getActivityInfo is null until a session exists;
        // every field is nullable on top of that.
        var info = Activity.getActivityInfo();
        var distance = info == null
            ? null : info.elapsedDistance as Float?;
        var currentSpeed = info == null
            ? null : info.currentSpeed as Float?;
        var heartRate = info == null
            ? null : info.currentHeartRate as Number?;
        var totalAscent = info == null
            ? null : info.totalAscent as Float?;
        var calories = info == null
            ? null : info.calories as Number?;
        var paused = _routeView.recorderState() == 2;
        drawTitle(dc, paused);

        if (_page == 3) {
            drawClockPage(dc, width);
        } else {
            drawSubwindowHeartRate(dc, heartRate);
            if (_page == 0) {
                drawField(dc, 54, 26, "DISTANCE",
                          formatDistanceField(distance),
                          Graphics.FONT_MEDIUM);
                drawDivider(dc, width, 66);
                drawTimerField(dc, width / 2, 70,
                               _routeView.recorderElapsedMs());
                drawDivider(dc, width, 120);
                if (usesPace(_routeView.recorderCode())) {
                    drawField(dc, width / 2, 124, "PACE",
                              formatPace(currentSpeed),
                              Graphics.FONT_MEDIUM);
                } else {
                    drawField(dc, width / 2, 124, "SPEED KM/H",
                              formatSpeedKmh(currentSpeed),
                              Graphics.FONT_MEDIUM);
                }
            } else if (_page == 1) {
                drawField(dc, 54, 26, "ASCENT",
                          formatMeters(totalAscent),
                          Graphics.FONT_MEDIUM);
                drawDivider(dc, width, 66);
                drawField(dc, width / 2, 70, "HEART RATE",
                          formatWhole(heartRate),
                          Graphics.FONT_NUMBER_MEDIUM);
                drawDivider(dc, width, 120);
                drawField(dc, width / 2, 124, "CALORIES",
                          formatWhole(calories),
                          Graphics.FONT_MEDIUM);
            } else {
                // Navigation page (issue #108): remaining
                // distance, ETA and next turn. ETA reads
                // "--" while paused or off route
                // (EtaEstimator), so a wrong number is
                // never shown.
                drawField(dc, 54, 26, "REMAINING",
                          formatDistanceField(
                              _routeView.remainingMeters()),
                          Graphics.FONT_MEDIUM);
                drawDivider(dc, width, 66);
                drawField(dc, width / 2, 70, "ETA",
                          _routeView.etaText(),
                          Graphics.FONT_MEDIUM);
                drawDivider(dc, width, 120);
                drawField(dc, width / 2, 124, "NEXT TURN",
                          formatNextTurn(
                              _routeView.nextTurnMeters(),
                              _routeView.nextTurnDirection()),
                          Graphics.FONT_MEDIUM);
            }
        }
        drawPageDots(dc, height);
    }

    // Clock page (issue #133): TIME OF DAY large with
    // subscript seconds, the date and the elapsed timer
    // below a divider, and GPS status in the subwindow
    // where the other pages keep heart rate. The big time
    // is centred slightly left so its top corner stays
    // clear of the subwindow circle.
    private function drawClockPage(dc as Graphics.Dc,
                                   width as Number) as Void {
        var clock = System.getClockTime();
        var is24Hour = System.getDeviceSettings().is24Hour;
        var today = Gregorian.info(Time.now(),
                                   Time.FORMAT_SHORT);
        drawSubwindowGps(dc);
        drawSubscriptValue(
            dc, 80, 42,
            formatClockMain(clock.hour, clock.min, is24Hour),
            ":" + twoDigits(clock.sec),
            formatClockSuffix(clock.hour, is24Hour));
        dc.drawText(width / 2, 78, Graphics.FONT_XTINY,
                    "TIME OF DAY",
                    Graphics.TEXT_JUSTIFY_CENTER);
        drawDivider(dc, width, 96);
        drawField(dc, width / 2, 100, "DATE",
                  formatDate(today.day_of_week as Number,
                             today.day as Number,
                             today.month as Number),
                  Graphics.FONT_MEDIUM);
        dc.drawText(width / 2, 146, Graphics.FONT_TINY,
                    "TIMER " + formatTimer(
                        _routeView.recorderElapsedMs()),
                    Graphics.TEXT_JUSTIFY_CENTER);
    }

    // Activity label top-left, clear of the subwindow.
    // Paused gets an inverted banner instead, so the state
    // is obvious at a glance (the map no longer shows it).
    private function drawTitle(dc as Graphics.Dc,
                               paused as Boolean) as Void {
        if (paused) {
            dc.setColor(Graphics.COLOR_BLACK, Graphics.COLOR_BLACK);
            dc.fillRectangle(26, 4, 84, 21);
            dc.setColor(Graphics.COLOR_WHITE,
                        Graphics.COLOR_TRANSPARENT);
            dc.drawText(68, 5, Graphics.FONT_TINY, "PAUSED",
                        Graphics.TEXT_JUSTIFY_CENTER);
            dc.setColor(Graphics.COLOR_BLACK,
                        Graphics.COLOR_TRANSPARENT);
        } else {
            dc.drawText(28, 8, Graphics.FONT_TINY,
                        ActivityRecorder.labelForCode(
                            _routeView.recorderCode()),
                        Graphics.TEXT_JUSTIFY_LEFT);
        }
    }

    // Heart rate in the top-right subwindow, like the
    // native pages keep one field there: a heart mark over
    // the value.
    private function drawSubwindowHeartRate(
            dc as Graphics.Dc, heartRate as Number?) as Void {
        var box = WatchUi.getSubscreen();
        if (box == null || box.x == null || box.y == null) {
            return;
        }
        var centerX = (box.x as Number) + box.width / 2;
        var centerY = (box.y as Number) + box.height / 2;
        dc.drawCircle(centerX, centerY, box.width / 2);
        drawHeart(dc, centerX, centerY - 12, 16);
        dc.drawText(centerX, centerY + 2, Graphics.FONT_SMALL,
                    formatWhole(heartRate),
                    Graphics.TEXT_JUSTIFY_CENTER);
    }

    // GPS status in the subwindow on the clock page:
    // label, signal bars and a short status word.
    private function drawSubwindowGps(dc as Graphics.Dc)
            as Void {
        var box = WatchUi.getSubscreen();
        if (box == null || box.x == null || box.y == null) {
            return;
        }
        var centerX = (box.x as Number) + box.width / 2;
        var centerY = (box.y as Number) + box.height / 2;
        var gpsInfo = Position.getInfo();
        var accuracy = (gpsInfo == null
            ? 0 : gpsInfo.accuracy) as Number;
        dc.drawCircle(centerX, centerY, box.width / 2);
        dc.drawText(centerX, centerY - 27, Graphics.FONT_XTINY,
                    "GPS", Graphics.TEXT_JUSTIFY_CENTER);
        var bars = gpsBars(accuracy);
        for (var i = 0; i < 4; i += 1) {
            var barHeight = 3 + i * 2;
            var barX = centerX - 11 + i * 6;
            var barY = centerY - 2 - barHeight;
            if (i < bars) {
                dc.fillRectangle(barX, barY, 4, barHeight);
            } else {
                dc.drawRectangle(barX, barY, 4, barHeight);
            }
        }
        dc.drawText(centerX, centerY + 2, Graphics.FONT_XTINY,
                    gpsStatusText(accuracy),
                    Graphics.TEXT_JUSTIFY_CENTER);
    }

    // Filled heart mark drawn from two lobes and a point;
    // size is the full width in pixels.
    private function drawHeart(dc as Graphics.Dc,
                               centerX as Number,
                               centerY as Number,
                               size as Number) as Void {
        var lobeRadius = size / 4;
        dc.fillCircle(centerX - lobeRadius,
                      centerY - lobeRadius / 2, lobeRadius);
        dc.fillCircle(centerX + lobeRadius,
                      centerY - lobeRadius / 2, lobeRadius);
        dc.fillPolygon([
            [centerX - size / 2, centerY - lobeRadius / 2],
            [centerX + size / 2, centerY - lobeRadius / 2],
            [centerX, centerY + size / 2],
        ]);
    }

    // One native-style field: small uppercase label over a
    // large value, centered on centerX with the label top
    // at y.
    private function drawField(dc as Graphics.Dc,
                               centerX as Number, y as Number,
                               label as String, value as String,
                               valueFont as Graphics.FontType)
            as Void {
        dc.drawText(centerX, y, Graphics.FONT_XTINY, label,
                    Graphics.TEXT_JUSTIFY_CENTER);
        dc.drawText(centerX, y + 14, valueFont, value,
                    Graphics.TEXT_JUSTIFY_CENTER);
    }

    private function drawDivider(dc as Graphics.Dc,
                                 width as Number,
                                 y as Number) as Void {
        dc.drawLine(20, y, width - 20, y);
    }

    // TIMER field: label over h:mm with the seconds as a
    // small subscript, the whole value centred as a unit.
    private function drawTimerField(dc as Graphics.Dc,
                                    centerX as Number,
                                    y as Number,
                                    elapsedMs as Number)
            as Void {
        dc.drawText(centerX, y, Graphics.FONT_XTINY, "TIMER",
                    Graphics.TEXT_JUSTIFY_CENTER);
        drawSubscriptValue(dc, centerX, y + 14,
                           formatTimerMain(elapsedMs),
                           formatTimerSeconds(elapsedMs), "");
    }

    // Large main value with a smaller bottom-aligned
    // subscript (seconds) and an optional small suffix
    // (AM/PM), centred on centerX as one unit.
    private function drawSubscriptValue(
            dc as Graphics.Dc, centerX as Number,
            y as Number, mainText as String,
            subscriptText as String, suffixText as String)
            as Void {
        var mainFont = Graphics.FONT_NUMBER_MEDIUM;
        var subscriptFont = Graphics.FONT_TINY;
        var mainWidth = dc.getTextWidthInPixels(mainText,
                                                mainFont);
        var subscriptWidth = dc.getTextWidthInPixels(
            subscriptText, subscriptFont);
        var suffixWidth = suffixText.equals("")
            ? 0
            : dc.getTextWidthInPixels(suffixText,
                                      Graphics.FONT_XTINY) + 3;
        var startX = centerX
            - (mainWidth + subscriptWidth + suffixWidth) / 2;
        var mainHeight = dc.getFontHeight(mainFont);
        dc.drawText(startX, y, mainFont, mainText,
                    Graphics.TEXT_JUSTIFY_LEFT);
        dc.drawText(startX + mainWidth,
                    y + mainHeight
                        - dc.getFontHeight(subscriptFont),
                    subscriptFont, subscriptText,
                    Graphics.TEXT_JUSTIFY_LEFT);
        if (!suffixText.equals("")) {
            dc.drawText(startX + mainWidth + subscriptWidth + 3,
                        y + mainHeight
                            - dc.getFontHeight(
                                Graphics.FONT_XTINY),
                        Graphics.FONT_XTINY, suffixText,
                        Graphics.TEXT_JUSTIFY_LEFT);
        }
    }

    // Page indicator down the left edge: the three stacked
    // fields leave no room for the old bottom-centre dots.
    private function drawPageDots(dc as Graphics.Dc,
                                  height as Number) as Void {
        var count = pageCount();
        var startY = height / 2 - (count - 1) * 7;
        for (var i = 0; i < count; i += 1) {
            if (i == _page) {
                dc.fillCircle(7, startY + i * 14, 3);
            } else {
                dc.drawCircle(7, startY + i * 14, 3);
            }
        }
    }
}

// Input for the activity data screen. Up/Down switch pages
// (native data-page behaviour; zoom stays on the map),
// Enter pauses / resumes like the native start/stop
// button, Back returns to the map, and Menu (hold Up)
// returns to the map with the recording menu open, so lap
// and finish stay reachable from here. Back never opens
// the finish confirmation from this page: leaving the
// page and ending the activity stay separate gestures.
class ActivityScreenDelegate extends WatchUi.BehaviorDelegate {
    private var _screenView as ActivityScreenView;
    private var _routeView as RouteView;

    function initialize(screenView as ActivityScreenView,
                        routeView as RouteView) {
        BehaviorDelegate.initialize();
        _screenView = screenView;
        _routeView = routeView;
    }

    function onPreviousPage() as Boolean {
        _screenView.movePage(-1);
        return true;
    }

    function onNextPage() as Boolean {
        _screenView.movePage(1);
        return true;
    }

    function onSelect() as Boolean {
        _routeView.togglePauseRecording();
        WatchUi.requestUpdate();
        return true;
    }

    function onBack() as Boolean {
        System.println("ActivityScreen: back to map");
        WatchUi.popView(WatchUi.SLIDE_IMMEDIATE);
        return true;
    }

    function onMenu() as Boolean {
        System.println("ActivityScreen: recording menu");
        WatchUi.popView(WatchUi.SLIDE_IMMEDIATE);
        _routeView.openRecordingMenu();
        return true;
    }
}
