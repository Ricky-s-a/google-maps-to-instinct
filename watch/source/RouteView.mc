import Toybox.Attention;
import Toybox.Graphics;
import Toybox.Lang;
import Toybox.Math;
import Toybox.Position;
import Toybox.System;
import Toybox.WatchUi;

// Prototype: draws a sample route polyline over a thin road underlay,
// plus the current GPS position and heading. Zoom levels are meters
// across the screen width. The top-right circular subdisplay shows
// the distance to the next turn and the remaining distance to the
// destination (issue #10).
// The sample route and roads will later be replaced by coordinates
// sent from the Android companion app (issues #3 and #5: the Android
// side fetches surrounding roads from OpenStreetMap Overpass).
class RouteView extends WatchUi.View {
    // Sample route near Kanamachi, Tokyo: [lat, lon] pairs.
    private var _route as Array<Array<Float>> = [
        [35.7638, 139.8698],
        [35.7645, 139.8712],
        [35.7659, 139.8718],
        [35.7664, 139.8735],
        [35.7678, 139.8741],
        [35.7682, 139.8760],
        [35.7696, 139.8766]
    ];
    // Sample road underlay around the sample route: one polyline per
    // road, each a list of [lat, lon] pairs. Drawn 1px under the 3px
    // route line. Replaced by Overpass roads via setRoads() once the
    // Android send path (issue #3) is wired.
    private var _roads as Array<Array<Array<Float>>> = [
        // North-south streets
        [[35.7625, 139.8690], [35.7660, 139.8693], [35.7710, 139.8696]],
        [[35.7625, 139.8710], [35.7660, 139.8713], [35.7710, 139.8716]],
        [[35.7625, 139.8732], [35.7660, 139.8735], [35.7710, 139.8738]],
        [[35.7625, 139.8752], [35.7660, 139.8755], [35.7710, 139.8758]],
        [[35.7625, 139.8772], [35.7660, 139.8775], [35.7710, 139.8778]],
        // East-west streets
        [[35.7642, 139.8675], [35.7645, 139.8725], [35.7648, 139.8785]],
        [[35.7660, 139.8675], [35.7663, 139.8725], [35.7666, 139.8785]],
        [[35.7678, 139.8675], [35.7681, 139.8725], [35.7684, 139.8785]],
        [[35.7696, 139.8675], [35.7699, 139.8725], [35.7702, 139.8785]],
        // Diagonal street crossing the route
        [[35.7628, 139.8780], [35.7662, 139.8738], [35.7705, 139.8698]]
    ];
    private var _zoomLevels as Array<Float> = [200.0, 400.0, 800.0, 1600.0];
    private var _zoomIndex as Number = 1;
    private var _position as Position.Location?;
    private var _heading as Float?;
    private var _turnDetector as TurnDetector;

    function initialize() {
        View.initialize();
        _turnDetector = new TurnDetector(_route);
    }

    function onShow() as Void {
        Position.enableLocationEvents(Position.LOCATION_CONTINUOUS, method(:onPosition));
    }

    function onHide() as Void {
        Position.enableLocationEvents(Position.LOCATION_DISABLE, method(:onPosition));
    }

    function onPosition(info as Position.Info) as Void {
        _position = info.position;
        _heading = info.heading;
        if (_position != null) {
            var degrees = (_position as Position.Location).toDegrees();
            var direction = _turnDetector.checkPosition(degrees[0].toFloat(),
                                                        degrees[1].toFloat());
            if (direction != 0) {
                vibrateForTurn(direction);
            }
        }
        WatchUi.requestUpdate();
    }

    // Turn alert patterns (issue #4): a left turn is two short
    // pulses, a right turn is one long pulse, so the direction is
    // distinguishable without looking at the screen. The println
    // makes alert firing visible in the simulator console, where
    // vibration itself cannot be felt.
    private function vibrateForTurn(direction as Number) as Void {
        System.println("Turn alert: " + (direction < 0 ? "left" : "right"));
        if (Attention has :vibrate) {
            if (direction < 0) {
                Attention.vibrate([
                    new Attention.VibeProfile(100, 200),
                    new Attention.VibeProfile(0, 150),
                    new Attention.VibeProfile(100, 200)
                ]);
            } else {
                Attention.vibrate([
                    new Attention.VibeProfile(100, 600)
                ]);
            }
        }
    }

    // Replace the road underlay (e.g. with Overpass roads sent from
    // the Android app). Each road is a list of [lat, lon] pairs.
    function setRoads(roads as Array<Array<Array<Float>>>) as Void {
        _roads = roads;
        WatchUi.requestUpdate();
    }

    function zoomIn() as Void {
        if (_zoomIndex > 0) {
            _zoomIndex -= 1;
            WatchUi.requestUpdate();
        }
    }

    function zoomOut() as Void {
        if (_zoomIndex < _zoomLevels.size() - 1) {
            _zoomIndex += 1;
            WatchUi.requestUpdate();
        }
    }

    // Convert lat/lon to screen coordinates relative to a center point.
    // Equirectangular approximation, fine at walking scale.
    private function toScreen(lat as Float, lon as Float, centerLat as Float, centerLon as Float,
                              metersPerPixel as Float, width as Number, height as Number) as Array<Number> {
        var metersPerDegLat = 111320.0;
        var metersPerDegLon = 111320.0 * Math.cos(centerLat * Math.PI / 180.0);
        var dx = (lon - centerLon) * metersPerDegLon;
        var dy = (lat - centerLat) * metersPerDegLat;
        var x = width / 2 + (dx / metersPerPixel).toNumber();
        var y = height / 2 - (dy / metersPerPixel).toNumber();
        return [x, y];
    }

    function onUpdate(dc as Graphics.Dc) as Void {
        dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_WHITE);
        dc.clear();
        dc.setColor(Graphics.COLOR_BLACK, Graphics.COLOR_TRANSPARENT);

        var width = dc.getWidth();
        var height = dc.getHeight();
        var metersPerPixel = _zoomLevels[_zoomIndex] / width;

        // Route center (bounding-box midpoint), used as the fallback
        // center so the line stays on screen when GPS is far away
        // (e.g. a sideload check away from the sample route).
        var minLat = _route[0][0];
        var maxLat = _route[0][0];
        var minLon = _route[0][1];
        var maxLon = _route[0][1];
        for (var j = 1; j < _route.size(); j += 1) {
            if (_route[j][0] < minLat) { minLat = _route[j][0]; }
            if (_route[j][0] > maxLat) { maxLat = _route[j][0]; }
            if (_route[j][1] < minLon) { minLon = _route[j][1]; }
            if (_route[j][1] > maxLon) { maxLon = _route[j][1]; }
        }
        var routeCenterLat = (minLat + maxLat) / 2.0;
        var routeCenterLon = (minLon + maxLon) / 2.0;

        // Center on the current position, unless it is far from the
        // route (more than twice the visible width beyond the route
        // extent), in which case center on the route so the line
        // does not leave the screen. The route radius term keeps the
        // view GPS-centered while actually on the route, even at
        // the closest zoom.
        var metersPerDegLat = 111320.0;
        var metersPerDegLon = 111320.0 * Math.cos(routeCenterLat * Math.PI / 180.0);
        var halfWidthMeters = (maxLon - minLon) / 2.0 * metersPerDegLon;
        var halfHeightMeters = (maxLat - minLat) / 2.0 * metersPerDegLat;
        var routeRadiusMeters = Math.sqrt(halfWidthMeters * halfWidthMeters
                                          + halfHeightMeters * halfHeightMeters);
        var centerLat = routeCenterLat;
        var centerLon = routeCenterLon;
        var gpsLat = 0.0;
        var gpsLon = 0.0;
        if (_position != null) {
            var degrees = (_position as Position.Location).toDegrees();
            gpsLat = degrees[0].toFloat();
            gpsLon = degrees[1].toFloat();
            var dxMeters = (gpsLon - routeCenterLon) * metersPerDegLon;
            var dyMeters = (gpsLat - routeCenterLat) * metersPerDegLat;
            var distanceMeters = Math.sqrt(dxMeters * dxMeters + dyMeters * dyMeters);
            if (distanceMeters <= _zoomLevels[_zoomIndex] * 2.0 + routeRadiusMeters) {
                centerLat = gpsLat;
                centerLon = gpsLon;
            }
        }

        // Road underlay: thin 1px lines under the route. Segments
        // entirely off screen are skipped to save drawing time when
        // zoomed in on a large underlay.
        dc.setPenWidth(1);
        for (var r = 0; r < _roads.size(); r += 1) {
            var road = _roads[r];
            for (var k = 1; k < road.size(); k += 1) {
                var ra = toScreen(road[k - 1][0], road[k - 1][1], centerLat, centerLon, metersPerPixel, width, height);
                var rb = toScreen(road[k][0], road[k][1], centerLat, centerLon, metersPerPixel, width, height);
                var offScreen = (ra[0] < 0 && rb[0] < 0) || (ra[0] >= width && rb[0] >= width)
                    || (ra[1] < 0 && rb[1] < 0) || (ra[1] >= height && rb[1] >= height);
                if (!offScreen) {
                    dc.drawLine(ra[0], ra[1], rb[0], rb[1]);
                }
            }
        }

        // Route line
        dc.setPenWidth(3);
        for (var i = 1; i < _route.size(); i += 1) {
            var a = toScreen(_route[i - 1][0], _route[i - 1][1], centerLat, centerLon, metersPerPixel, width, height);
            var b = toScreen(_route[i][0], _route[i][1], centerLat, centerLon, metersPerPixel, width, height);
            dc.drawLine(a[0], a[1], b[0], b[1]);
        }
        dc.setPenWidth(1);

        // Destination marker
        var dest = _route[_route.size() - 1];
        var destPt = toScreen(dest[0], dest[1], centerLat, centerLon, metersPerPixel, width, height);
        dc.drawCircle(destPt[0], destPt[1], 5);
        dc.fillCircle(destPt[0], destPt[1], 2);

        // Current position + heading arrow, drawn only when it falls
        // inside the visible area (it is off screen when the view is
        // centered on a far-away route).
        if (_position != null) {
            var posPt = toScreen(gpsLat, gpsLon, centerLat, centerLon, metersPerPixel, width, height);
            if (posPt[0] >= 0 && posPt[0] < width && posPt[1] >= 0 && posPt[1] < height) {
                dc.fillCircle(posPt[0], posPt[1], 4);
                if (_heading != null) {
                    var h = _heading as Float;
                    var tipX = posPt[0] + (Math.sin(h) * 14).toNumber();
                    var tipY = posPt[1] - (Math.cos(h) * 14).toNumber();
                    dc.setPenWidth(2);
                    dc.drawLine(posPt[0], posPt[1], tipX, tipY);
                    dc.setPenWidth(1);
                }
            }
        } else {
            dc.drawText(width / 2, 8, Graphics.FONT_XTINY, "GPS...", Graphics.TEXT_JUSTIFY_CENTER);
        }

        // Zoom scale label
        var label = _zoomLevels[_zoomIndex].toNumber().toString() + "m";
        dc.drawText(width / 2, height - 22, Graphics.FONT_XTINY, label, Graphics.TEXT_JUSTIFY_CENTER);

        drawSubdisplay(dc);
    }

    // Distance readout in the top-right circular subdisplay:
    // distance to the next turn (large) over the remaining
    // distance to the destination. Distances are along the route
    // (TurnDetector projection), not straight-line. Without a GPS
    // fix both read "--"; with no turn left the next-turn line
    // reads "--" while the remaining distance keeps counting down.
    private function drawSubdisplay(dc as Graphics.Dc) as Void {
        var box = WatchUi.getSubscreen();
        if (box == null || box.x == null || box.y == null) {
            return;
        }
        var centerX = (box.x as Number) + box.width / 2;
        var centerY = (box.y as Number) + box.height / 2;
        var radius = box.width / 2;

        // Clear the circle so route lines do not run under the text.
        dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_WHITE);
        dc.fillCircle(centerX, centerY, radius);
        dc.setColor(Graphics.COLOR_BLACK, Graphics.COLOR_TRANSPARENT);
        dc.drawCircle(centerX, centerY, radius);

        var nextTurnText = "--";
        var remainingText = "--";
        if (_position != null) {
            var degrees = (_position as Position.Location).toDegrees();
            var lat = degrees[0].toFloat();
            var lon = degrees[1].toFloat();
            var nextTurn = _turnDetector.nextTurnMeters(lat, lon);
            if (nextTurn != null) {
                nextTurnText = formatDistance(nextTurn);
            }
            remainingText = formatDistance(_turnDetector.remainingMeters(lat, lon));
        }
        // "NEXT" + next-turn distance over a divider, remaining
        // distance below it. A "GOAL" label does not fit the 62px
        // circle next to the value (measured 86px in FONT_XTINY),
        // so the order is the label: next turn on top, remaining
        // distance at the bottom.
        dc.drawText(centerX, centerY - 27, Graphics.FONT_XTINY, "NEXT",
                    Graphics.TEXT_JUSTIFY_CENTER);
        dc.drawText(centerX, centerY - 12, Graphics.FONT_TINY, nextTurnText,
                    Graphics.TEXT_JUSTIFY_CENTER);
        dc.drawLine(centerX - 18, centerY + 8, centerX + 18, centerY + 8);
        dc.drawText(centerX, centerY + 9, Graphics.FONT_XTINY, remainingText,
                    Graphics.TEXT_JUSTIFY_CENTER);
    }

    // Compact distance for the 62px subdisplay: whole meters
    // rounded to the nearest 10m below 1km (GPS jitter makes
    // finer precision noise while walking), one decimal km above
    // that, whole km from 10km so the text stays short.
    static function formatDistance(meters as Float) as String {
        if (meters < 995.0) {
            var rounded = ((meters / 10.0) + 0.5).toNumber() * 10;
            return rounded.toString() + "m";
        }
        if (meters < 10000.0) {
            var tenths = ((meters / 100.0) + 0.5).toNumber();
            return (tenths / 10).toString() + "." + (tenths % 10).toString() + "km";
        }
        return ((meters / 1000.0) + 0.5).toNumber().toString() + "km";
    }
}
