import Toybox.Lang;
import Toybox.WatchUi;

class RouteDelegate extends WatchUi.BehaviorDelegate {
    private var _view as RouteView;

    function initialize(view as RouteView) {
        BehaviorDelegate.initialize();
        _view = view;
    }

    // Up button zooms in, down button zooms out.
    function onPreviousPage() as Boolean {
        _view.zoomIn();
        return true;
    }

    function onNextPage() as Boolean {
        _view.zoomOut();
        return true;
    }
}
