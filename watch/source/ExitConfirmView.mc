import Toybox.Graphics;
import Toybox.Lang;
import Toybox.System;
import Toybox.WatchUi;

// Exit confirmation page (issue #96), shown by Back while no
// recording is active. Built from Personality UI selectors
// (Rez.Layouts.ExitConfirmLayout) instead of the system
// WatchUi.Confirmation: the system dialog has no configurable
// default selection (Enter confirms, Down rejects on this
// device) and its reject input could not be fired in the
// simulator at all, so neither the wording nor the exit path
// could be verified. This page keeps the old overlay's
// interaction instead: Cancel is the default selection, so
// Enter right after a stray Back stays in the app; leaving
// takes a deliberate Up/Down move to Exit, then Enter. Back
// also stays. The title, question icon, background, font, and
// colors come from the instinct2x personality selectors, so
// the page follows the native prompt layout (title left of
// the subwindow, icon inside it).
class ExitConfirmView extends WatchUi.View {
    private var _index as Number = defaultIndex();

    function initialize() {
        View.initialize();
    }

    // Item order is Exit, then Cancel; the default is Cancel
    // (index 1) so a stray Back followed by Enter cannot leave
    // the app.
    static function items() as Array<String> {
        return ["Exit", "Cancel"];
    }

    static function defaultIndex() as Number {
        return 1;
    }

    // Up/Down move, wrapping at both ends (two items, so either
    // direction toggles).
    static function movedIndex(index as Number, delta as Number)
            as Number {
        var count = items().size();
        return (index + delta + count) % count;
    }

    // Exit only when Exit is selected and no recording has
    // started in the meantime: a route can still arrive while
    // this page is open and start one, and exiting then would
    // strand the FIT session.
    static function shouldExit(index as Number,
            recordingActive as Boolean) as Boolean {
        return index == 0 && !recordingActive;
    }

    function selectedIndex() as Number {
        return _index;
    }

    function move(delta as Number) as Void {
        _index = movedIndex(_index, delta);
        applySelection();
        WatchUi.requestUpdate();
    }

    function onLayout(dc as Graphics.Dc) as Void {
        setLayout(Rez.Layouts.ExitConfirmLayout(dc));
        applySelection();
    }

    function onUpdate(dc as Graphics.Dc) as Void {
        View.onUpdate(dc);
        // Enter hint (issue #96) from the shared drawable.
        RouteView.drawEnterHintIcon(dc);
    }

    // Selected row is inverted (black on white), the other
    // stays white on the dark background, matching the old
    // overlay's selection style.
    private function applySelection() as Void {
        var exitItem = findDrawableById("exitItem")
            as WatchUi.TextArea?;
        var cancelItem = findDrawableById("cancelItem")
            as WatchUi.TextArea?;
        if (exitItem != null) {
            exitItem.setColor(_index == 0
                ? Graphics.COLOR_BLACK : Graphics.COLOR_WHITE);
            exitItem.setBackgroundColor(_index == 0
                ? Graphics.COLOR_WHITE
                : Graphics.COLOR_TRANSPARENT);
        }
        if (cancelItem != null) {
            cancelItem.setColor(_index == 1
                ? Graphics.COLOR_BLACK : Graphics.COLOR_WHITE);
            cancelItem.setBackgroundColor(_index == 1
                ? Graphics.COLOR_WHITE
                : Graphics.COLOR_TRANSPARENT);
        }
    }
}

// Input for the exit confirmation page. Up/Down move the
// selection, Enter selects, Back stays. Menu is ignored so a
// long Up press cannot open anything from here.
class ExitConfirmDelegate extends WatchUi.BehaviorDelegate {
    private var _confirmView as ExitConfirmView;
    private var _routeView as RouteView;

    function initialize(confirmView as ExitConfirmView,
            routeView as RouteView) {
        BehaviorDelegate.initialize();
        _confirmView = confirmView;
        _routeView = routeView;
    }

    function onPreviousPage() as Boolean {
        _confirmView.move(-1);
        return true;
    }

    function onNextPage() as Boolean {
        _confirmView.move(1);
        return true;
    }

    function onSelect() as Boolean {
        if (ExitConfirmView.shouldExit(
                _confirmView.selectedIndex(),
                _routeView.isRecordingActive())) {
            System.println("ExitConfirm: exit selected");
            System.exit();
        }
        System.println("ExitConfirm: stay");
        WatchUi.popView(WatchUi.SLIDE_IMMEDIATE);
        return true;
    }

    function onBack() as Boolean {
        System.println("ExitConfirm: back, stay");
        WatchUi.popView(WatchUi.SLIDE_IMMEDIATE);
        return true;
    }

    function onMenu() as Boolean {
        return true;
    }
}
