import Toybox.Application;
import Toybox.Lang;
import Toybox.System;
import Toybox.Time;
import Toybox.Timer;
import Toybox.WatchUi;

// Test-only entry point for the simulator UI tests (issue #43).
//
// This app is never sideloaded: it exists so the headless simulator
// script can watch a route arrive through the real RouteReceiver
// chunk-reassembly path and then drive the real RouteView /
// RouteDelegate with simulator button presses (recording menu,
// finish confirmation).  It reuses the production sources unchanged
// (see ../monkey.jungle); the production entry point in
// watch/source/RouteApp.mc is compiled in but never instantiated,
// and no production code knows this class exists.
//
// A few seconds after launch it feeds a synthetic route as protocol
// version 2 chunks (240 payload ints per chunk, activity code 1 =
// walk, so recording starts) preceded by a sent-time message
// stamped now (issue #64: without one the route counts as
// unknown-age and recording would wait for a manual start),
// in the awkward order chunk 1,
// duplicate chunk 1, then the delayed chunk 0 -- the chunk-0-lost
// recovery case of issue #61 -- through
// RouteReceiver.handleMessage, exactly what
// RouteApp.onPhoneMessage does with a phone message.  The route is
// a wide zigzag, visually unlike the built-in sample, so the
// screenshot comparison can tell the two screens apart.  The
// "SIMUI injected" console marker tells the driver script when the
// injection has happened.  Acknowledgements are printed instead of
// transmitted (there is no phone on the other end).
class SimulatorUiTestApp extends Application.AppBase {
    private var _view as RouteView;
    private var _receiver as RouteReceiver;
    // One timer reused as a step chain: creating a timer per
    // step hit the device timer limit ("Too Many Timers")
    // once the reroute step was added (issue #12).
    private var _timer as Timer.Timer?;
    private var _step as Number = 0;

    function initialize() {
        AppBase.initialize();
        _view = new RouteView();
        // Reroute attempts are recorded but no network request
        // is made; a recorded Routes response is fed through
        // applyRerouteResponse instead (issue #12).
        _view.setRerouteTransportEnabled(false);
        _receiver = new RouteReceiver(method(:onAck),
                                      method(:onRouteReceived),
                                      method(:onRerouteKey));
        _receiver.setSentAtMethod(
            _view.method(:onSentAtReceived));
    }

    function getInitialView() as [Views] or [Views, InputDelegates] {
        _timer = new Timer.Timer();
        (_timer as Timer.Timer).start(method(:runStep),
                                      3000, false);
        return [_view, new RouteDelegate(_view)];
    }

    // Step chain, one timer: chunk injection at 3 s, then
    // for the synthetic route the off-route excursion at
    // 9 s, the recorded reroute response at 16 s, the
    // second excursion/return at 28 s (issues #109, #12) and
    // the course prompt at 178 s (issue #96; late enough
    // that the driver's button sequence is done, the driver
    // waits for its marker at the end); for Android chunk
    // files, the optional second transfer at 33 s. That is
    // late enough for the driver to wait out the first
    // route's completion toast (button presses do not reach
    // the app while it is up, issue #158), zoom out and
    // screenshot the first route before the second share
    // replaces it. The driver waits for the console markers
    // and screenshots each state.
    function runStep() as Void {
        var synthetic = InjectedChunks.first().size() == 0;
        if (_step == 0) {
            injectChunks();
            _step = 1;
            if (synthetic) {
                scheduleStep(6000);
            } else if (InjectedChunks.second().size() > 0) {
                scheduleStep(30000);
            }
        } else if (_step == 1 && synthetic) {
            injectOffRoute();
            _step = 2;
            scheduleStep(7000);
        } else if (_step == 2 && synthetic) {
            injectRerouteResponse();
            _step = 3;
            scheduleStep(12000);
        } else if (_step == 3 && synthetic) {
            injectBackOnRoute();
            _step = 4;
            scheduleStep(150000);
        } else if (_step == 4 && synthetic) {
            injectCoursePrompt();
            _step = 5;
        } else if (_step == 1) {
            injectSecondChunks();
            _step = 4;
        }
    }

    private function scheduleStep(delayMs as Number) as Void {
        (_timer as Timer.Timer).start(method(:runStep),
                                      delayMs, false);
    }

    function onAck(ack as Array<Number>) as Void {
        System.println("SIMUI ack " + ack);
    }

    function onRerouteKey(key as String) as Void {
        _view.setRerouteApiKey(key);
        System.println("SIMUI reroute key "
                       + (key.length() == 0
                           ? "cleared" : "received"));
    }

    // Sent-time message (issue #64) stamped at injection
    // time, simulating a fresh share at replay time for both
    // the synthetic route and Android chunk files.
    private function sentAtMessage(transferId as Number)
            as Array<Number> {
        return [5, 1, transferId, Time.now().value()];
    }

    function onRouteReceived(data as RouteData) as Void {
        _view.setRouteData(data);
        System.println("SIMUI injected route points="
                       + data.routePointCount
                       + " activityCode=" + data.activityCode);
    }

    function injectChunks() as Void {
        var generated = InjectedChunks.first();
        if (generated.size() > 0) {
            // Android-generated chunks (issue #100), fed in send
            // order through the real receiver path.
            _receiver.handleMessage(
                sentAtMessage(generated[0][1]));
            for (var i = 0; i < generated.size(); i += 1) {
                _receiver.handleMessage(generated[i]);
            }
            System.println("SIMUI injection done");
            return;
        }
        var stream = syntheticStream();
        // Dummy reroute key bound to the synthetic transfer
        // (issue #119), ahead of the chunks like the Android
        // companion sends it. Never a real key.
        _receiver.handleArrayMessage(rerouteKeyMessage());
        _receiver.handleMessage(sentAtMessage(43043));
        _receiver.handleMessage(chunkOf(stream, 1));
        _receiver.handleMessage(chunkOf(stream, 1));
        _receiver.handleMessage(chunkOf(stream, 0));
        System.println("SIMUI injection done");
    }

    // Ready course status (issues #53, #96) through the
    // real RouteView.setCourseStatus, so the driver can
    // screenshot the Personality prompt page (check title
    // icon, Enter hint) and dismiss it with Back. No start
    // method is wired in this app, so Enter would be a
    // no-op here; the native start stays a device check.
    function injectCoursePrompt() as Void {
        _view.setCourseStatus("Course",
                              "SIMUI Course\nPress Start",
                              true, false);
        System.println("SIMUI course prompt");
    }

    // Sustained position about 100m south of the synthetic
    // route start, with synthetic timestamps spanning the 10s
    // confirmation window, through the production position
    // pipeline (RouteView.onGpsMeters).
    function injectOffRoute() as Void {
        var nowMs = System.getTimer();
        _view.onGpsMeters(0.0, -100.0, nowMs);
        _view.onGpsMeters(0.0, -100.0, nowMs + 11000);
        System.println("SIMUI off-route injected");
    }

    // Recorded-shape Routes response for the excursion
    // position (0, -100) to the synthetic goal (1610, 380),
    // through (0, 100) and (800, 200): applying it replaces
    // the route and clears the banner (issue #12). Built
    // with put() like the unit-test fixture; nested
    // dictionary literals upset the monkeyc type checker.
    function injectRerouteResponse() as Void {
        var polyline = {} as Dictionary;
        polyline.put("encodedPolyline",
                     "c}gyEgiutYgJ?sDkv@aI_w@");
        var route = {} as Dictionary;
        route.put("distanceMeters", 1836);
        route.put("duration", "1300s");
        route.put("polyline", polyline);
        var body = {} as Dictionary;
        body.put("routes", [route]);
        var applied = _view.applyRerouteResponse(
            200, body, System.getTimer());
        System.println("SIMUI reroute response applied="
                       + applied);
    }

    // Second excursion from the rerouted route, then back
    // onto it: proves the banner clears on return after a
    // reroute (issues #109, #12). Positions are in the
    // rerouted route's coordinates (origin at the excursion
    // point); synthetic timestamps clear the reroute
    // cooldown from the first attempt.
    function injectBackOnRoute() as Void {
        var nowMs = System.getTimer();
        _view.onGpsMeters(-100.0, 0.0, nowMs + 75000);
        _view.onGpsMeters(-100.0, 0.0, nowMs + 86000);
        _view.onGpsMeters(0.0, 100.0, nowMs + 87000);
        System.println("SIMUI back-on-route injected");
    }

    // Dummy key message for the synthetic transfer id used
    // by chunkOf below (43043).
    private function rerouteKeyMessage() as Array<Number> {
        var message = [4, 1, 43043] as Array<Number>;
        var chars = "DUMMY-REROUTE-KEY-0123456789"
            .toCharArray();
        for (var i = 0; i < chars.size(); i += 1) {
            message.add(chars[i].toNumber());
        }
        return message;
    }

    function injectSecondChunks() as Void {
        var generated = InjectedChunks.second();
        if (generated.size() > 0) {
            _receiver.handleMessage(
                sentAtMessage(generated[0][1]));
        }
        for (var i = 0; i < generated.size(); i += 1) {
            _receiver.handleMessage(generated[i]);
        }
        System.println("SIMUI injection2 done");
    }

    // 24 route points plus 10 roads of 12 points: header 6 ints
    // + 10 road lengths + 48 route ints + 240 road ints = 304
    // ints, i.e. two version 2 chunks.  The route zigzag spans
    // 1610 m east and 380 m north.  (A 200-point zigzag tripped
    // the simulator watchdog in TurnDetector, hence the padding
    // is roads, which the turn detector does not scan.)
    private function syntheticStream() as Array<Number> {
        var stream = new Array<Number>[304];
        stream[0] = 24;
        stream[1] = 10;
        stream[2] = 120;
        stream[3] = 2600;
        stream[4] = 35763800;
        stream[5] = 139869800;
        for (var r = 0; r < 10; r += 1) {
            stream[6 + r] = 12;
        }
        for (var i = 0; i < 24; i += 1) {
            stream[16 + i * 2] = i * 70;
            stream[16 + i * 2 + 1] = (i % 2) * 380;
        }
        for (var road = 0; road < 10; road += 1) {
            for (var k = 0; k < 12; k += 1) {
                var offset = 64 + (road * 12 + k) * 2;
                stream[offset] = k * 150 - 80;
                stream[offset + 1] = road * 90 - 200;
            }
        }
        return stream;
    }

    // Protocol version 2 chunk: [2, transferId, chunkIndex,
    // totalChunks, totalInts, activityCode, ints...] with 240
    // payload ints per chunk.
    private function chunkOf(stream as Array<Number>,
                             chunkIndex as Number) as Array<Number> {
        var totalChunks = (stream.size() + 239) / 240;
        var from = chunkIndex * 240;
        var to = from + 240;
        if (to > stream.size()) {
            to = stream.size();
        }
        var chunk = [2, 43043, chunkIndex, totalChunks,
                     stream.size(), 1];
        for (var i = from; i < to; i += 1) {
            chunk.add(stream[i]);
        }
        return chunk;
    }
}
