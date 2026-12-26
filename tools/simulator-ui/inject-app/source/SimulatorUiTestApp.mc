import Toybox.Application;
import Toybox.Lang;
import Toybox.System;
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
// walk, so recording starts) in the awkward order chunk 1,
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
    private var _timer as Timer.Timer?;
    private var _timer2 as Timer.Timer?;
    private var _timerOffRoute as Timer.Timer?;
    private var _timerBackOnRoute as Timer.Timer?;

    function initialize() {
        AppBase.initialize();
        _view = new RouteView();
        _receiver = new RouteReceiver(method(:onAck),
                                      method(:onRouteReceived));
    }

    function getInitialView() as [Views] or [Views, InputDelegates] {
        _timer = new Timer.Timer();
        (_timer as Timer.Timer).start(method(:injectChunks),
                                      3000, false);
        if (InjectedChunks.first().size() == 0) {
            // Off-route excursion (issue #109), synthetic route
            // only: the Android chunk route's geometry is not
            // known here. The driver waits for the "Off route"
            // and "Back on route" console markers.
            _timerOffRoute = new Timer.Timer();
            (_timerOffRoute as Timer.Timer).start(
                method(:injectOffRoute), 9000, false);
            _timerBackOnRoute = new Timer.Timer();
            (_timerBackOnRoute as Timer.Timer).start(
                method(:injectBackOnRoute), 35000, false);
        }
        if (InjectedChunks.second().size() > 0) {
            // Consecutive re-share: the second Android transfer
            // replaces the first route while recording continues.
            _timer2 = new Timer.Timer();
            (_timer2 as Timer.Timer).start(
                method(:injectSecondChunks), 18000, false);
        }
        return [_view, new RouteDelegate(_view)];
    }

    function onAck(ack as Array<Number>) as Void {
        System.println("SIMUI ack " + ack);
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
            for (var i = 0; i < generated.size(); i += 1) {
                _receiver.handleMessage(generated[i]);
            }
            System.println("SIMUI injection done");
            return;
        }
        var stream = syntheticStream();
        _receiver.handleMessage(chunkOf(stream, 1));
        _receiver.handleMessage(chunkOf(stream, 1));
        _receiver.handleMessage(chunkOf(stream, 0));
        System.println("SIMUI injection done");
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

    // Back on the first synthetic segment (midpoint of
    // (0, 0) -> (70, 380)), which clears the banner.
    function injectBackOnRoute() as Void {
        _view.onGpsMeters(35.0, 190.0, System.getTimer() + 12000);
        System.println("SIMUI back-on-route injected");
    }

    function injectSecondChunks() as Void {
        var generated = InjectedChunks.second();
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
