import Toybox.Lang;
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
//           (default Cancel)
//   Menu (hold Up)
//           open route menu leave pan mode  (ignored)
//           (Pan preselected, Reverse second, issue #115;
//            recording active: open the recording menu instead,
//            "Data" is its first item and opens the activity
//            data screen (issue #102), pan is second and still
//            auto-returns after 20s idle)
//
// The activity data screen (ActivityScreenView, issue #102)
// has its own delegate with the native data-page allocation:
// Up/Down switch pages, Enter pauses / resumes, Back returns
// to the map, Menu returns to the map with the recording
// menu open. No map button changed meaning to add it.
//
// Recording starts automatically when a route with an activity
// type arrives (issue #23). Back in normal mode never exits at
// once: while a recording is active it opens the save/discard
// confirmation, so a stray press cannot lose the activity, and
// while idle it opens the exit confirmation page defaulting
// to Cancel (ExitConfirmView, issue #96). Pause, resume, lap,
// and finish live in the Menu overlay; elapsed time and the
// paused state are shown on the activity data screen, not on
// the map (issue #102).
class RouteDelegate extends WatchUi.BehaviorDelegate {
    private var _view as RouteView;

    function initialize(view as RouteView) {
        BehaviorDelegate.initialize();
        _view = view;
    }

    function onPreviousPage() as Boolean {
        if (_view.isCoursePromptShown()) {
            _view.coursePromptMove(-1);
        } else if (_view.isOverlayOpen()) {
            _view.overlayMove(-1);
        } else if (_view.isPanMode()) {
            _view.panScreen(0, -1);
        } else {
            _view.zoomIn();
        }
        return true;
    }

    function onNextPage() as Boolean {
        if (_view.isCoursePromptShown()) {
            _view.coursePromptMove(1);
        } else if (_view.isOverlayOpen()) {
            _view.overlayMove(1);
        } else if (_view.isPanMode()) {
            _view.panScreen(0, 1);
        } else {
            _view.zoomOut();
        }
        return true;
    }

    function onSelect() as Boolean {
        if (_view.isCoursePromptShown()
                && !_view.isCourseReady()) {
            // Downloading / failed prompt: Enter is not
            // heading toggle or pan behind the prompt.
            return true;
        }
        if (_view.isOverlayOpen()) {
            _view.overlaySelect();
        } else if (_view.isCourseReady()) {
            // Plan B (issue #53): Enter/Start hands the imported
            // course to the native activity.
            _view.startCourse();
        } else if (_view.isPanMode()) {
            _view.panScreen(1, 0);
        } else {
            _view.toggleHeadingUp();
        }
        return true;
    }

    function onBack() as Boolean {
        if (_view.isCoursePromptShown()) {
            _view.dismissCoursePrompt();
            return true;
        }
        if (_view.isPanMode()) {
            _view.panScreen(-1, 0);
            return true;
        }
        if (_view.shouldOpenExitConfirmation()) {
            // Exit confirmation page (issue #96), defaulting
            // to Cancel: a stray Back followed by Enter stays,
            // leaving takes a deliberate move to Exit first.
            var confirmView = new ExitConfirmView();
            WatchUi.pushView(
                confirmView,
                new ExitConfirmDelegate(confirmView, _view),
                WatchUi.SLIDE_IMMEDIATE);
            return true;
        }
        // Handles overlay close/cancel and opens the finish
        // confirmation while recording; never exits at once,
        // so a stray press is harmless.
        return _view.onBackButton();
    }

    function onMenu() as Boolean {
        if (!_view.isOverlayOpen()
                && !_view.isCoursePromptShown()) {
            _view.onMenuButton();
        }
        return true;
    }
}

