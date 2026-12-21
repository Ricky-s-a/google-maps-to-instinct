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
//   Back    exit app        pan left        close menu / cancel
//                                           confirmation
//   Menu (hold Up)
//           enter pan mode  leave pan mode  (ignored)
//           (recording active: open the recording menu instead;
//            pan is its first item, and pan still auto-returns
//            after 20s idle)
//
// Recording starts automatically when a route with an activity
// type arrives (issue #23). While a recording is active, Back in
// normal mode opens the save/discard confirmation instead of
// exiting, so a stray press cannot lose the activity; pause,
// resume, lap, and finish live in the Menu overlay.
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
        // Handles overlay close/cancel and, while recording, the
        // finish confirmation; false exits the app as before.
        return _view.onBackButton();
    }

    function onMenu() as Boolean {
        if (!_view.isOverlayOpen()) {
            _view.onMenuButton();
        }
        return true;
    }
}
