import Toybox.Activity;
import Toybox.Graphics;
import Toybox.Lang;
import Toybox.System;
import Toybox.Timer;
import Toybox.WatchUi;

// Activity data screen (issue #102), modelled on the native
// Garmin activity data pages: a large timer field over two
// smaller fields, Up/Down to switch pages, Enter to pause /
// resume (the native start/stop button), Back to return to
// the map, Menu (hold Up) for the recording menu (lap,
// finish, pan). It is opened from the recording menu's
// "Data" item, so every existing map button keeps its
// meaning: Up/Down zoom, Enter heading-up toggle, Menu pan /
// recording menu, Back finish / exit confirmation.
//
// The map itself shows no REC / PAUSE / elapsed indicator
// (user feedback: it is in the way while navigating); the
// elapsed time and the paused state live only here and in
// the recording menu title. With no recording active this
// page is never pushed; Menu then opens the route menu
// (Pan/Reverse, issue #115).
//
// Page 3 (issue #108) is the navigation page: remaining
// distance large, ETA and next-turn distance below. It lives
// here rather than on the map so the map stays uncluttered;
// with no recording active this screen is never pushed, so
// No-recording navigation has no ETA page (known limitation,
// recorded on issue #108).
//
// Values come from Activity.getActivityInfo() for the
// in-app session, except the timer, which uses the
// recorder's own elapsed time (pause time excluded, the
// same value the menu title shows). Fields the device has
// no value for yet (no GPS distance, no heart-rate lock)
// read "--" instead of a misleading zero. In the simulator
// most fields stay "--" because there is no GPS/HR feed;
// only the timer runs.
class ActivityScreenView extends WatchUi.View {
    private var _routeView as RouteView;
    private var _page as Number = 0;
    private var _refreshTimer as Timer.Timer?;

    function initialize(routeView as RouteView) {
        View.initialize();
        _routeView = routeView;
    }

    static function pageCount() as Number {
        return 3;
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

    // Native-style timer: h:mm:ss at any length, so the
    // field does not change shape at the one-hour mark.
    static function formatTimer(elapsedMs as Number) as String {
        var totalSeconds = elapsedMs / 1000;
        if (totalSeconds < 0) {
            totalSeconds = 0;
        }
        var seconds = totalSeconds % 60;
        var minutes = (totalSeconds / 60) % 60;
        var hours = totalSeconds / 3600;
        return hours.toString() + ":" + twoDigits(minutes)
            + ":" + twoDigits(seconds);
    }

    static function twoDigits(value as Number) as String {
        return value < 10
            ? "0" + value.toString() : value.toString();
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

    static function formatMeters(value as Number?) as String {
        return value == null
            ? "--" : value.toString() + "m";
    }

    function onShow() as Void {
        // One-second refresh so the timer ticks like the
        // native page; stopped in onHide so the map does
        // not redraw for a page nobody sees.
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
            ? null : info.totalAscent as Number?;
        var calories = info == null
            ? null : info.calories as Number?;
        var paused = _routeView.recorderState() == 2;
        drawTitle(dc, paused);
        drawSubwindowHeartRate(dc, heartRate);

        if (_page == 0) {
            drawField(dc, width / 2, 58, "Timer",
                      formatTimer(_routeView.recorderElapsedMs()),
                      Graphics.FONT_NUMBER_MEDIUM);
            dc.drawLine(24, 116, width - 24, 116);
            drawField(dc, 48, 120, "Distance",
                      formatDistanceField(distance),
                      Graphics.FONT_MEDIUM);
            if (usesPace(_routeView.recorderCode())) {
                drawField(dc, width - 48, 120, "Pace",
                          formatPace(currentSpeed),
                          Graphics.FONT_MEDIUM);
            } else {
                drawField(dc, width - 48, 120, "Speed km/h",
                          formatSpeedKmh(currentSpeed),
                          Graphics.FONT_MEDIUM);
            }
        } else if (_page == 1) {
            drawField(dc, width / 2, 58, "Heart Rate",
                      formatWhole(heartRate),
                      Graphics.FONT_NUMBER_MEDIUM);
            dc.drawLine(24, 116, width - 24, 116);
            drawField(dc, 48, 120, "Ascent",
                      formatMeters(totalAscent),
                      Graphics.FONT_MEDIUM);
            drawField(dc, width - 48, 120, "Calories",
                      formatWhole(calories),
                      Graphics.FONT_MEDIUM);
        } else {
            // Navigation page (issue #108): remaining distance
            // large, ETA and next turn below. ETA reads "--"
            // while paused or off route (EtaEstimator), so a
            // wrong number is never shown.
            drawField(dc, width / 2, 58, "Remaining",
                      formatDistanceField(
                          _routeView.remainingMeters()),
                      Graphics.FONT_MEDIUM);
            dc.drawLine(24, 116, width - 24, 116);
            // FONT_TINY here: "~1h44m" in FONT_MEDIUM ran into
            // the chamfered left edge in the simulator
            // screenshot.
            drawField(dc, 48, 120, "ETA",
                      _routeView.etaText(),
                      Graphics.FONT_TINY);
            drawField(dc, width - 48, 120, "Next turn",
                      formatNextTurn(
                          _routeView.nextTurnMeters(),
                          _routeView.nextTurnDirection()),
                      Graphics.FONT_TINY);
        }
        drawPageDots(dc, width, height);
    }

    // Activity label top-left, clear of the subwindow.
    // Paused gets an inverted banner instead, so the state
    // is obvious at a glance (the map no longer shows it).
    private function drawTitle(dc as Graphics.Dc,
                               paused as Boolean) as Void {
        if (paused) {
            dc.setColor(Graphics.COLOR_BLACK, Graphics.COLOR_BLACK);
            dc.fillRectangle(26, 6, 84, 26);
            dc.setColor(Graphics.COLOR_WHITE,
                        Graphics.COLOR_TRANSPARENT);
            dc.drawText(68, 8, Graphics.FONT_TINY, "PAUSED",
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

    // Heart rate in the top-right subwindow on both pages,
    // like the native pages keep one field there.
    private function drawSubwindowHeartRate(
            dc as Graphics.Dc, heartRate as Number?) as Void {
        var box = WatchUi.getSubscreen();
        if (box == null || box.x == null || box.y == null) {
            return;
        }
        var centerX = (box.x as Number) + box.width / 2;
        var centerY = (box.y as Number) + box.height / 2;
        dc.drawCircle(centerX, centerY, box.width / 2);
        dc.drawText(centerX, centerY - 22, Graphics.FONT_XTINY,
                    "HR", Graphics.TEXT_JUSTIFY_CENTER);
        dc.drawText(centerX, centerY - 6, Graphics.FONT_TINY,
                    formatWhole(heartRate),
                    Graphics.TEXT_JUSTIFY_CENTER);
    }

    // One native-style field: small label over a large
    // value, centered on centerX with the label top at y.
    private function drawField(dc as Graphics.Dc,
                               centerX as Number, y as Number,
                               label as String, value as String,
                               valueFont as Graphics.FontType)
            as Void {
        dc.drawText(centerX, y, Graphics.FONT_XTINY, label,
                    Graphics.TEXT_JUSTIFY_CENTER);
        dc.drawText(centerX, y + 16, valueFont, value,
                    Graphics.TEXT_JUSTIFY_CENTER);
    }

    private function drawPageDots(dc as Graphics.Dc,
                                  width as Number,
                                  height as Number) as Void {
        var count = pageCount();
        var startX = width / 2 - (count - 1) * 7;
        for (var i = 0; i < count; i += 1) {
            if (i == _page) {
                dc.fillCircle(startX + i * 14, height - 10, 3);
            } else {
                dc.drawCircle(startX + i * 14, height - 10, 3);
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
