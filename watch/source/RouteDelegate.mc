import Toybox.Lang;
import Toybox.System;
import Toybox.WatchUi;

// Button allocation (issues #22, #28, #23). The Instinct 2X has no
// touchscreen, so onHold (touch only) is unavailable; the long
// press that exists is Menu (holding Up/Menu), delivered as
// onMenu. Allocation, keeping zoom and pan where they already were:
//
//   Normal (no recording)   Pan mode        Recording menu /
//                                           finish confirmation
//   Up      zoom in         pan up          move selection up
//   Down    zoom out        pan down        move selection down
//   Enter   heading-up /    pan right       select item
//           north-up toggle
//   Back    exit            pan left        close menu / cancel
//           confirmation                    confirmation
//           (system dialog,
//            Enter = stay)
//   Menu (hold Up)
//           enter pan mode  leave pan mode  (ignored)
//           (recording active: open the recording menu instead;
//            pan is its first item, and pan still auto-returns
//            after 20s idle)
//
// Recording starts automatically when a route with an activity
// type arrives (issue #23). Back in normal mode never exits at
// once: while a recording is active it opens the save/discard
// confirmation, so a stray press cannot lose the activity, and
// while idle it opens the system exit confirmation, worded so
// Enter stays in the app (see RouteView
// exitConfirmationShouldExit). Pause, resume, lap, and finish
// live in the Menu overlay.
class RouteDelegate extends WatchUi.BehaviorDelegate {
    private var _view as RouteView;

    function initialize(view as RouteView) {
        BehaviorDelegate.initialize();
        _view = view;
    }

    function onPreviousPage() as Boolean {
        if (_view.isOverlayOpen()) {
            _view.overlayMove(-1);
        } else if (_view.isPanMode()) {
            _view.panScreen(0, -1);
        } else {
            _view.zoomIn();
        }
        return true;
    }

    function onNextPage() as Boolean {
        if (_view.isOverlayOpen()) {
            _view.overlayMove(1);
        } else if (_view.isPanMode()) {
            _view.panScreen(0, 1);
        } else {
            _view.zoomOut();
        }
        return true;
    }

    function onSelect() as Boolean {
        if (_view.isOverlayOpen()) {
            _view.overlaySelect();
        } else if (_view.isPanMode()) {
            _view.panScreen(1, 0);
        } else {
            _view.toggleHeadingUp();
        }
        return true;
    }

    function onBack() as Boolean {
        if (_view.isPanMode()) {
            _view.panScreen(-1, 0);
            return true;
        }
        if (_view.shouldOpenExitConfirmation()) {
            // System confirmation (issue #96). The prompt is
            // inverted ("Stay") because Enter confirms
            // and Down rejects on this device and the default
            // cannot be changed: a stray Back followed by
            // Enter stays, leaving takes a deliberate Down.
            var prompt = WatchUi.loadResource(
                Rez.Strings.ExitStayPrompt) as String;
            WatchUi.pushView(
                new WatchUi.Confirmation(prompt),
                new ExitConfirmationDelegate(_view),
                WatchUi.SLIDE_IMMEDIATE);
            return true;
        }
        // Handles overlay close/cancel and opens the finish
        // confirmation while recording; never exits at once,
        // so a stray press is harmless.
        return _view.onBackButton();
    }

    function onMenu() as Boolean {
        if (!_view.isOverlayOpen()) {
            _view.onMenuButton();
        }
        return true;
    }
}

// Response handler for the system exit confirmation pushed by
// RouteDelegate.onBack while idle. A route can still arrive
// while the confirmation is open and start a recording, so
// re-check before exiting: never strand a FIT session.
class ExitConfirmationDelegate
        extends WatchUi.ConfirmationDelegate {
    private var _view as RouteView;

    function initialize(view as RouteView) {
        ConfirmationDelegate.initialize();
        _view = view;
    }

    function onResponse(response as WatchUi.Confirm)
            as Boolean {
        if (RouteView.exitConfirmationShouldExit(response)
                && !_view.isRecordingActive()) {
            System.exit();
        }
        return true;
    }
}
