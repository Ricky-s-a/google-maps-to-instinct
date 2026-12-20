import Toybox.Graphics;
import Toybox.Lang;
import Toybox.Math;
import Toybox.Position;
import Toybox.WatchUi;

// Prototype: draws a sample route polyline, the current GPS position,
// and heading. Zoom levels are meters across the screen width.
// The sample route will later be replaced by coordinates sent from
// the Android companion app (issue #3).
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
    private var _zoomLevels as Array<Float> = [200.0, 400.0, 800.0, 1600.0];
    private var _zoomIndex as Number = 1;
    private var _position as Position.Location?;
    private var _heading as Float?;

    function initialize() {
        View.initialize();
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

        // Center on current position when available, else route start.
        var centerLat = _route[0][0];
        var centerLon = _route[0][1];
        if (_position != null) {
            var degrees = (_position as Position.Location).toDegrees();
            centerLat = degrees[0].toFloat();
            centerLon = degrees[1].toFloat();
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

        // Current position + heading arrow
        if (_position != null) {
            var cx = width / 2;
            var cy = height / 2;
            dc.fillCircle(cx, cy, 4);
            if (_heading != null) {
                var h = _heading as Float;
                var tipX = cx + (Math.sin(h) * 14).toNumber();
                var tipY = cy - (Math.cos(h) * 14).toNumber();
                dc.setPenWidth(2);
                dc.drawLine(cx, cy, tipX, tipY);
                dc.setPenWidth(1);
            }
        } else {
            dc.drawText(width / 2, 8, Graphics.FONT_XTINY, "GPS...", Graphics.TEXT_JUSTIFY_CENTER);
        }

        // Zoom scale label
        var label = _zoomLevels[_zoomIndex].toNumber().toString() + "m";
        dc.drawText(width / 2, height - 22, Graphics.FONT_XTINY, label, Graphics.TEXT_JUSTIFY_CENTER);
    }
}
