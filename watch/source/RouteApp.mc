import Toybox.Application;
import Toybox.Communications;
import Toybox.Lang;
import Toybox.System;
import Toybox.WatchUi;

// Receives routes from the Android companion app over the Connect
// IQ phone-app message channel. Messages queued while the app is
// not running are delivered when it opens, so sharing a destination
// before opening Maps Route on the watch still works.
//
// The last received route and any active recording are
// persisted (RouteStore, issue #70) and restored here at
// launch, before phone messages are registered, so a queued
// fresh route still replaces the restored one. Restoring
// never auto-starts a recording; only a recording that was
// actually active at exit is adopted again.
class RouteApp extends Application.AppBase {
    private var _view as RouteView;
    private var _receiver as RouteReceiver;
    private var _courseImporter as CourseImporter;

    function initialize() {
        AppBase.initialize();
        _view = new RouteView();
        _receiver = new RouteReceiver(method(:sendAck),
                                      method(:onRouteReceived),
                                      method(:onRerouteKey));
        _receiver.setSentAtMethod(
            _view.method(:onSentAtReceived));
        _courseImporter = new CourseImporter(method(:onCourseStatus));
        _view.setCourseStartMethod(method(:onCourseStart));
        _view.restorePersistedState();
        if (Communications has :registerForPhoneAppMessages) {
            Communications.registerForPhoneAppMessages(method(:onPhoneMessage));
        }
    }

    function getInitialView() as [Views] or [Views, InputDelegates] {
        return [_view, new RouteDelegate(_view)];
    }

    // Flush the held route and recording snapshot on exit
    // (issue #70). Both are also persisted at every change,
    // so an abrupt kill between changes loses neither.
    function onStop(state as Dictionary?) as Void {
        _view.persistState();
    }

    function onPhoneMessage(msg as Communications.PhoneAppMessage) as Void {
        // Plan B course notifications (issue #53) are string-led
        // lists; route chunks are number-led. The importer
        // returns false for anything that is not a course
        // notification.
        if (_courseImporter.handleMessage(msg.data)) {
            return;
        }
        _receiver.handleMessage(msg.data);
    }

    function onCourseStatus(title as String, body as String,
                            ready as Boolean,
                            warning as Boolean) as Void {
        _view.setCourseStatus(title, body, ready, warning);
    }

    function onCourseStart() as Void {
        _courseImporter.startCourse();
    }

    function onRouteReceived(data as RouteData) as Void {
        _view.setRouteData(data);
    }


    // Dedicated auto-reroute API key provisioned by the phone
    // for the current route, or an empty string to clear it
    // (issue #119). Memory only in the view; never logged.
    function onRerouteKey(key as String) as Void {
        _view.setRerouteApiKey(key);
    }

    // Acknowledgements go back to the phone app as a bonus signal
    // (confirmation / missing-chunk rewind). The phone does not
    // wait for them: Garmin Connect Mobile may never deliver them
    // (issue #24).
    function sendAck(ack as Array<Number>) as Void {
        if (Communications has :transmit) {
            Communications.transmit(ack as Array<Application.PropertyValueType>,
                                    null, new AckListener());
        }
    }
}

class AckListener extends Communications.ConnectionListener {
    function initialize() {
        ConnectionListener.initialize();
    }

    function onComplete() as Void {
    }

    function onError() as Void {
        // Not fatal: the phone treats mailbox delivery as success
        // and only uses acknowledgements when they arrive.
        System.println("Ack transmit failed; phone does not require it");
    }
}
