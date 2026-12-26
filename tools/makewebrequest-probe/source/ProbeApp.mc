import Toybox.Application;
import Toybox.Communications;
import Toybox.Graphics;
import Toybox.Lang;
import Toybox.System;
import Toybox.WatchUi;

// Issue #117 probe: measures Communications.makeWebRequest() against
// OSRM / Overpass / Google Routes (dummy key) from the simulator.
// Results are printed as PROBE|... lines for the runner script.
// This is a standalone tool app; it does not touch the main watch app.
class ProbeApp extends Application.AppBase {
    function initialize() { AppBase.initialize(); }
    function getInitialView() as [Views] or [Views, InputDelegates] {
        return [new ProbeView()];
    }
}

class ProbeView extends WatchUi.View {
    private var _step as Number = 0;
    private var _startedMs as Number = 0;
    private var _geometry as String = "";
    private var _done as Boolean = false;

    function initialize() { View.initialize(); }

    function onShow() as Void {
        if (_step == 0 && !_done) { runNext(); }
    }

    function onUpdate(dc as Graphics.Dc) as Void {
        dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_BLACK);
        dc.clear();
        dc.drawText(88, 80, Graphics.FONT_SMALL,
                    _done ? "PROBE DONE" : "PROBE " + _step.toString(),
                    Graphics.TEXT_JUSTIFY_CENTER);
    }

    private function mem() as String {
        var s = System.getSystemStats();
        return "used=" + s.usedMemory.toString() +
               " free=" + s.freeMemory.toString() +
               " total=" + s.totalMemory.toString();
    }

    private function runNext() as Void {
        _startedMs = System.getTimer();
        var step = _step;
        if (step == 0) {
            // OSRM foot route, ~4km, overview only (~1.1KB on PC)
            Communications.makeWebRequest(
                "https://router.project-osrm.org/route/v1/foot/139.8697,35.7639;139.8480,35.7740",
                {"overview" => "full", "geometries" => "polyline", "steps" => "false"},
                {:method => Communications.HTTP_REQUEST_METHOD_GET,
                 :responseType => Communications.HTTP_RESPONSE_CONTENT_TYPE_JSON},
                method(:onOsrm));
        } else if (step == 1) {
            // OSRM with steps (~14.9KB on PC)
            Communications.makeWebRequest(
                "https://router.project-osrm.org/route/v1/foot/139.8697,35.7639;139.8050,35.7490",
                {"overview" => "full", "geometries" => "polyline", "steps" => "true"},
                {:method => Communications.HTTP_REQUEST_METHOD_GET,
                 :responseType => Communications.HTTP_RESPONSE_CONTENT_TYPE_JSON},
                method(:onGeneric));
        } else if (step == 2) {
            overpass("overpass-100m-major",
                "[out:json][timeout:25];way[highway~\"^(primary|secondary|tertiary|residential|unclassified)$\"](35.7629,139.8687,35.7649,139.8707);out skel geom;");
        } else if (step == 3) {
            overpass("overpass-200m-major",
                "[out:json][timeout:25];way[highway~\"^(primary|secondary|tertiary|residential|unclassified)$\"](35.7619,139.8677,35.7659,139.8717);out skel geom;");
        } else if (step == 4) {
            overpass("overpass-250m-major",
                "[out:json][timeout:25];way[highway~\"^(primary|secondary|tertiary|residential|unclassified)$\"](35.7614,139.8672,35.7664,139.8722);out skel geom;");
        } else if (step == 5) {
            // ~43KB on PC
            overpass("overpass-300m-major",
                "[out:json][timeout:25];way[highway~\"^(primary|secondary|tertiary|residential|unclassified)$\"](35.7609,139.8667,35.7669,139.8727);out skel geom;");
        } else if (step == 6) {
            // ~94KB on PC
            overpass("overpass-300m-all",
                "[out:json][timeout:25];way[highway](35.7609,139.8667,35.7669,139.8727);out skel geom;");
        } else if (step == 7) {
            // Google Routes POST shape with a dummy key (no real key).
            var params = {
                "origin" => {"location" => {"latLng" => {"latitude" => 35.7639, "longitude" => 139.8697}}},
                "destination" => {"location" => {"latLng" => {"latitude" => 35.7740, "longitude" => 139.8480}}},
                "travelMode" => "WALK",
                "polylineQuality" => "HIGH_QUALITY",
                "units" => "METRIC"
            };
            Communications.makeWebRequest(
                "https://routes.googleapis.com/directions/v2:computeRoutes",
                params,
                {:method => Communications.HTTP_REQUEST_METHOD_POST,
                 :headers => {
                     "Content-Type" => Communications.REQUEST_CONTENT_TYPE_JSON,
                     "X-Goog-Api-Key" => "DUMMY-NOT-A-KEY",
                     "X-Goog-FieldMask" => "routes.distanceMeters,routes.duration,routes.polyline.encodedPolyline"
                 },
                 :responseType => Communications.HTTP_RESPONSE_CONTENT_TYPE_JSON},
                method(:onGeneric));
        } else if (step == 8) {
            decodeBench();
            advance();
        } else {
            _done = true;
            System.println("PROBE|ALL_DONE|" + mem());
            WatchUi.requestUpdate();
        }
        WatchUi.requestUpdate();
    }

    private function overpass(name as String, query as String) as Void {
        System.println("PROBE|START|" + name + "|" + mem());
        Communications.makeWebRequest(
            "https://overpass-api.de/api/interpreter",
            {"data" => query},
            {:method => Communications.HTTP_REQUEST_METHOD_POST,
             :headers => {
                 "Content-Type" => Communications.REQUEST_CONTENT_TYPE_URL_ENCODED,
                 "User-Agent" => "google-maps-to-instinct-probe/0.1"
             },
             :responseType => Communications.HTTP_RESPONSE_CONTENT_TYPE_JSON},
            method(:onGeneric));
    }

    private function nameForStep() as String {
        var names = ["osrm-4km", "osrm-steps", "overpass-100m-major",
                     "overpass-200m-major", "overpass-250m-major",
                     "overpass-300m-major", "overpass-300m-all",
                     "google-dummy-key", "decode"];
        return names[_step];
    }

    function onOsrm(code as Number, data as Dictionary or String or Null) as Void {
        report(code, data);
        if (data instanceof Dictionary) {
            var routes = data["routes"] as Array?;
            if (routes != null && routes.size() > 0) {
                var r = routes[0] as Dictionary;
                var g = r["geometry"] as String?;
                if (g != null) { _geometry = g; }
                System.println("PROBE|OSRM|distance=" + r["distance"].toString() +
                               " geometryChars=" + _geometry.length().toString());
            }
        }
        advance();
    }

    function onGeneric(code as Number, data as Dictionary or String or Null) as Void {
        report(code, data);
        advance();
    }

    private function report(code as Number, data as Dictionary or String or Null) as Void {
        var elapsed = System.getTimer() - _startedMs;
        var detail = "null";
        if (data instanceof Dictionary) {
            detail = "dictKeys=" + data.size().toString();
            var els = data["elements"] as Array?;
            if (els != null) {
                var pts = 0;
                for (var i = 0; i < els.size(); i++) {
                    var el = els[i] as Dictionary;
                    var geom = el["geometry"] as Array?;
                    if (geom != null) { pts += geom.size(); }
                }
                detail += " elements=" + els.size().toString() +
                          " geomPts=" + pts.toString();
            }
            var err = data["error"];
            if (err != null) { detail += " error=" + err.toString().substring(0, 120); }
        } else if (data instanceof String) {
            detail = "stringChars=" + data.length().toString();
        }
        System.println("PROBE|RESULT|" + nameForStep() +
                       "|code=" + code.toString() +
                       "|ms=" + elapsed.toString() +
                       "|" + detail + "|" + mem());
    }

    // Decode the OSRM polyline (precision 5) repeatedly and simplify
    // by keeping every Nth point; report timing and memory.
    private function decodeBench() as Void {
        if (_geometry.length() == 0) {
            System.println("PROBE|DECODE|skipped-no-geometry");
            return;
        }
        var t0 = System.getTimer();
        var points = 0;
        var reps = 2;
        for (var rep = 0; rep < reps; rep++) {
            points = decodePolyline(_geometry);
        }
        var elapsed = System.getTimer() - t0;
        System.println("PROBE|DECODE|chars=" + _geometry.length().toString() +
                       " points=" + points.toString() +
                       " reps=" + reps.toString() +
                       " totalMs=" + elapsed.toString() +
                       " perDecodeMs=" + (elapsed / reps).toString() +
                       "|" + mem());
    }

    private function decodePolyline(encoded as String) as Number {
        var index = 0;
        var lat = 0;
        var lon = 0;
        var count = 0;
        var len = encoded.length();
        var chars = encoded.toCharArray();
        while (index < len) {
            var shift = 0;
            var result = 0;
            var b = 0;
            do {
                b = chars[index].toNumber() - 63;
                index++;
                result |= (b & 0x1f) << shift;
                shift += 5;
            } while (b >= 0x20 && index < len);
            lat += (result & 1) != 0 ? ~(result >> 1) : (result >> 1);
            shift = 0;
            result = 0;
            do {
                b = chars[index].toNumber() - 63;
                index++;
                result |= (b & 0x1f) << shift;
                shift += 5;
            } while (b >= 0x20 && index < len);
            lon += (result & 1) != 0 ? ~(result >> 1) : (result >> 1);
            count++;
        }
        // Touch lat/lon so the decode is not optimized away in spirit.
        if (lat == 123456789 && lon == 987654321) { count += 0; }
        return count;
    }

    private function advance() as Void {
        _step++;
        runNext();
    }
}
