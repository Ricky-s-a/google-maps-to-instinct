import Toybox.Lang;
import Toybox.WatchUi;

// Button allocation (issues #22, #28). The Instinct 2X has no
// touchscreen, so onHold (touch only) is unavailable; the long
// press that exists is Menu (holding Up/Menu), delivered as
// onMenu. Allocation, keeping zoom where it already was:
//
//   Normal mode          Pan mode
//   Up      zoom in      pan up (screen direction)
//   Down    zoom out     pan down
//   Enter   heading-up / north-up toggle
//                        pan right
//   Back    exit app     pan left
//   Menu (hold Up)  enter pan mode / leave pan mode
//                        (also auto-returns after 20s idle)
//
// Future issue #23 (activity recording) start/stop is expected
// to take over Menu as a menu (record / pan / heading) or to
// auto-start on route receive with a Back confirmation, so no
// other button is reserved here.
class RouteDelegate extends WatchUi.BehaviorDelegate {
    private var _view as RouteView;

    function initialize(view as RouteView) {
        BehaviorDelegate.initialize();
        _view = view;
    }

    function onPreviousPage() as Boolean {
        if (_view.isPanMode()) {
            _view.panScreen(0, -1);
        } else {
            _view.zoomIn();
        }
        return true;
    }

    function onNextPage() as Boolean {
        if (_view.isPanMode()) {
            _view.panScreen(0, 1);
        } else {
            _view.zoomOut();
        }
        return true;
    }

    function onSelect() as Boolean {
        if (_view.isPanMode()) {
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
        return false;
    }

    function onMenu() as Boolean {
        _view.togglePanMode();
        return true;
    }
}
