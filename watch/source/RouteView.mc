import Toybox.Attention;
import Toybox.Graphics;
import Toybox.Lang;
import Toybox.Math;
import Toybox.Position;
import Toybox.System;
import Toybox.WatchUi;

// Draws the route polyline over a thin road underlay, plus the
// current GPS position and heading. Zoom levels are meters across
// the screen width. Until the first route arrives from the Android
// companion app (issue #3), a built-in sample route is shown. The
// top-right circular subdisplay shows the distance to the next
// turn (with a direction arrow) and the remaining distance to
// the destination, marked with a flag (issues #10, #19).
class RouteView extends WatchUi.View {
    private var _data as RouteData;
    private var _zoomLevels as Array<Float> = zoomLevels();
    private var _zoomIndex as Number = 1;
    private var _position as Position.Location?;
    private var _heading as Float?;
    private var _turnDetector as TurnDetector;

    function initialize() {
        View.initialize();
        _data = RouteData.sample();
        _turnDetector = new TurnDetector(_data);
    }

    // Replaces the displayed route with one received from the phone.
    function setRouteData(data as RouteData) as Void {
        _data = data;
        _turnDetector = new TurnDetector(data);
        System.println("Route received: " + data.routePointCount
                       + " points, " + data.distanceMeters + " m, "
                       + data.roadCount + " roads");
        WatchUi.requestUpdate();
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
            var gps = gpsMeters();
            var direction = _turnDetector.checkPosition(gps[0], gps[1]);
            if (direction != 0) {
                vibrateForTurn(direction);
            }
        }
        WatchUi.requestUpdate();
    }

    // Current GPS position in meters east/north of the route origin.
    // Equirectangular approximation, fine at walking scale. Caller
    // must ensure _position is not null.
    private function gpsMeters() as Array<Float> {
        var degrees = (_position as Position.Location).toDegrees();
        var originLat = _data.originLatMicrodegrees / 1000000.0;
        var originLon = _data.originLonMicrodegrees / 1000000.0;
        var metersPerDegLat = 111320.0;
        var metersPerDegLon = 111320.0 * Math.cos(originLat * Math.PI / 180.0);
        var x = ((degrees[1].toFloat() - originLon) * metersPerDegLon).toFloat();
        var y = ((degrees[0].toFloat() - originLat) * metersPerDegLat).toFloat();
        return [x, y];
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

    // Zoom levels in meters across the screen width (issue #20:
    // 3200m added so a long route overall shape and the current
    // position within it can be grasped; road detail is expected
    // to crush at that scale).
    static function zoomLevels() as Array<Float> {
        return [200.0, 400.0, 800.0, 1600.0, 3200.0];
    }

    function currentZoomMeters() as Float {
        return _zoomLevels[_zoomIndex];
    }

    static function zoomLabel(meters as Float) as String {
        return meters.toNumber().toString() + "m";
    }

    function onUpdate(dc as Graphics.Dc) as Void {
        dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_WHITE);
        dc.clear();
        dc.setColor(Graphics.COLOR_BLACK, Graphics.COLOR_TRANSPARENT);

        var width = dc.getWidth();
        var height = dc.getHeight();
        var metersPerPixel = _zoomLevels[_zoomIndex] / width;
        var halfWidth = width / 2;
        var halfHeight = height / 2;

        // Center on the current position, unless it is far from the
        // route (more than twice the visible width beyond the route
        // extent), in which case center on the route so the line
        // does not leave the screen. The route radius term keeps the
        // view GPS-centered while actually on the route, even at
        // the closest zoom.
        var centerX = _data.centerX;
        var centerY = _data.centerY;
        var gpsX = 0.0;
        var gpsY = 0.0;
        var hasGps = _position != null;
        if (hasGps) {
            var gps = gpsMeters();
            gpsX = gps[0];
            gpsY = gps[1];
            var dxMeters = gpsX - _data.centerX;
            var dyMeters = gpsY - _data.centerY;
            var distanceMeters = Math.sqrt(dxMeters * dxMeters
                                           + dyMeters * dyMeters);
            if (distanceMeters <= _zoomLevels[_zoomIndex] * 2.0
                    + _data.radiusMeters) {
                centerX = gpsX;
                centerY = gpsY;
            }
        }

        // Road underlay: thin 1px lines under the route. Segments
        // entirely off screen are skipped to save drawing time when
        // zoomed in on a large underlay.
        dc.setPenWidth(1);
        var stream = _data.stream;
        var roadOffset = _data.roadsOffset;
        for (var r = 0; r < _data.roadCount; r += 1) {
            var length = _data.roadLength(r);
            var prevX = halfWidth
                + ((stream[roadOffset] - centerX) / metersPerPixel).toNumber();
            var prevY = halfHeight
                - ((stream[roadOffset + 1] - centerY) / metersPerPixel).toNumber();
            for (var k = 1; k < length; k += 1) {
                var pointOffset = roadOffset + k * 2;
                var x = halfWidth
                    + ((stream[pointOffset] - centerX) / metersPerPixel).toNumber();
                var y = halfHeight
                    - ((stream[pointOffset + 1] - centerY)
                       / metersPerPixel).toNumber();
                var offScreen = (prevX < 0 && x < 0)
                    || (prevX >= width && x >= width)
                    || (prevY < 0 && y < 0)
                    || (prevY >= height && y >= height);
                // At wide zooms (3200m across 176px) many segments
                // collapse onto a single pixel; drawing them is
                // wasted work, and skipping keeps the last drawn
                // point as the segment start.
                if (!offScreen && (x != prevX || y != prevY)) {
                    dc.drawLine(prevX, prevY, x, y);
                    prevX = x;
                    prevY = y;
                } else if (offScreen) {
                    prevX = x;
                    prevY = y;
                }
            }
            roadOffset += length * 2;
        }

        // Route line
        dc.setPenWidth(3);
        var routePrevX = halfWidth
            + ((_data.routeX(0) - centerX) / metersPerPixel).toNumber();
        var routePrevY = halfHeight
            - ((_data.routeY(0) - centerY) / metersPerPixel).toNumber();
        for (var i = 1; i < _data.routePointCount; i += 1) {
            var x = halfWidth
                + ((_data.routeX(i) - centerX) / metersPerPixel).toNumber();
            var y = halfHeight
                - ((_data.routeY(i) - centerY) / metersPerPixel).toNumber();
            var offScreen = (routePrevX < 0 && x < 0)
                || (routePrevX >= width && x >= width)
                || (routePrevY < 0 && y < 0)
                || (routePrevY >= height && y >= height);
            if (!offScreen && (x != routePrevX || y != routePrevY)) {
                dc.drawLine(routePrevX, routePrevY, x, y);
                routePrevX = x;
                routePrevY = y;
            } else if (offScreen) {
                routePrevX = x;
                routePrevY = y;
            }
        }
        dc.setPenWidth(1);

        // Destination marker
        var destIndex = _data.routePointCount - 1;
        var destX = halfWidth
            + ((_data.routeX(destIndex) - centerX) / metersPerPixel).toNumber();
        var destY = halfHeight
            - ((_data.routeY(destIndex) - centerY) / metersPerPixel).toNumber();
        dc.drawCircle(destX, destY, 5);
        dc.fillCircle(destX, destY, 2);

        // Current position + heading arrow, drawn only when it falls
        // inside the visible area (it is off screen when the view is
        // centered on a far-away route).
        if (hasGps) {
            var posX = halfWidth + ((gpsX - centerX) / metersPerPixel).toNumber();
            var posY = halfHeight - ((gpsY - centerY) / metersPerPixel).toNumber();
            if (posX >= 0 && posX < width && posY >= 0 && posY < height) {
                dc.fillCircle(posX, posY, 4);
                if (_heading != null) {
                    var h = _heading as Float;
                    var tipX = posX + (Math.sin(h) * 14).toNumber();
                    var tipY = posY - (Math.cos(h) * 14).toNumber();
                    dc.setPenWidth(2);
                    dc.drawLine(posX, posY, tipX, tipY);
                    dc.setPenWidth(1);
                }
            }
        } else {
            dc.drawText(width / 2, 8, Graphics.FONT_XTINY, "GPS...", Graphics.TEXT_JUSTIFY_CENTER);
        }

        // Zoom scale label
        var label = zoomLabel(_zoomLevels[_zoomIndex]);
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
        var nextDirection = 0;
        if (_position != null) {
            var gps = gpsMeters();
            var nextTurn = _turnDetector.nextTurnMeters(gps[0], gps[1]);
            if (nextTurn != null) {
                nextTurnText = formatDistance(nextTurn);
            }
            nextDirection = _turnDetector.nextTurnDirection(gps[0], gps[1]);
            remainingText = formatDistance(
                _turnDetector.remainingMeters(gps[0], gps[1]));
        }
        // Icons instead of text labels (issue #19): a bent arrow
        // (pointing the way the next turn goes, straight when no
        // turn remains) over the next-turn distance, and a flag
        // next to the remaining distance below the divider. Text
        // labels do not fit: measured in the simulator, values
        // are up to 45px wide ("9.8km") and FONT_XTINY/FONT_TINY
        // are both 23px tall on this device, so label rows plus
        // value rows overflow the 62px circle.
        drawTurnArrow(dc, centerX, centerY - 29, nextDirection);
        dc.drawText(centerX, centerY - 18, Graphics.FONT_TINY, nextTurnText,
                    Graphics.TEXT_JUSTIFY_CENTER);
        dc.drawLine(centerX - 18, centerY + 4, centerX + 18, centerY + 4);
        drawFlagIcon(dc, centerX - 26, centerY + 7);
        dc.drawText(centerX + 4, centerY + 6, Graphics.FONT_XTINY,
                    remainingText, Graphics.TEXT_JUSTIFY_CENTER);
    }

    // Bent navigation arrow, 18px wide and 11px tall with its top
    // at topY: the stem rises and bends left (-1) or right (1)
    // with an arrowhead at the tip, matching the turn vibration
    // direction. Direction 0 (no turn left, or no GPS fix yet)
    // draws a straight up arrow.
    private function drawTurnArrow(dc as Graphics.Dc, centerX as Number,
                                   topY as Number, direction as Number) as Void {
        dc.setPenWidth(3);
        if (direction == 0) {
            dc.drawLine(centerX, topY + 11, centerX, topY + 2);
            dc.fillPolygon([[centerX - 5, topY + 6], [centerX + 5, topY + 6],
                            [centerX, topY]]);
        } else {
            var stemX = centerX - direction * 7;
            var tipX = centerX + direction * 9;
            dc.drawLine(stemX, topY + 11, stemX, topY + 4);
            dc.drawLine(stemX, topY + 4, tipX - direction * 4, topY + 4);
            dc.fillPolygon([[tipX, topY + 4],
                            [tipX - direction * 6, topY],
                            [tipX - direction * 6, topY + 8]]);
        }
        dc.setPenWidth(1);
    }

    // Destination flag, 9px wide and 13px tall with its top-left
    // at (x, y): a pole with a filled triangular flag.
    private function drawFlagIcon(dc as Graphics.Dc, x as Number,
                                  y as Number) as Void {
        dc.setPenWidth(2);
        dc.drawLine(x, y, x, y + 13);
        dc.setPenWidth(1);
        dc.fillPolygon([[x, y], [x + 9, y + 3], [x, y + 7]]);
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
