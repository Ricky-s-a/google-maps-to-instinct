import Toybox.Application;
import Toybox.Lang;
import Toybox.WatchUi;

class RouteApp extends Application.AppBase {
    function initialize() {
        AppBase.initialize();
    }

    function getInitialView() as [Views] or [Views, InputDelegates] {
        var view = new RouteView();
        return [view, new RouteDelegate(view)];
    }
}
