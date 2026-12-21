import Toybox.Lang;
import Toybox.Math;

// Detects turns from route geometry and decides when to alert.
//
// Coordinates are meters east/north of the route origin (see
// RouteData). A route vertex counts as a turn when the bearing
// change between the incoming and outgoing segments is at least
// MIN_TURN_ANGLE degrees and both segments are at least
// MIN_SEGMENT_METERS long (the length guard keeps dense polyline
// jitter from counting as turns). checkPosition() returns the
// direction of the nearest turn the position has just come within
// ALERT_RADIUS_METERS of: -1 for a left turn, 1 for a right turn,
// 0 for no new alert. Each turn alerts only once until the
// position moves more than REARM_RADIUS_METERS away from it, so
// GPS jitter around the alert radius does not vibrate repeatedly
// for the same corner.
class TurnDetector {
    const MIN_TURN_ANGLE = 30.0;
    const MIN_SEGMENT_METERS = 20.0;
    const ALERT_RADIUS_METERS = 50.0;
    const REARM_RADIUS_METERS = 100.0;

    private var _data as RouteData;
    private var _turnIndices as Array<Number> = [];
    private var _turnDirections as Array<Number> = [];
    private var _alerted as Array<Boolean> = [];

    function initialize(data as RouteData) {
        _data = data;
        for (var i = 1; i < data.routePointCount - 1; i += 1) {
            var angle = turnAngleDegrees(
                data.routeX(i - 1), data.routeY(i - 1),
                data.routeX(i), data.routeY(i),
                data.routeX(i + 1), data.routeY(i + 1));
            var inLength = distanceMeters(
                data.routeX(i - 1), data.routeY(i - 1),
                data.routeX(i), data.routeY(i));
            var outLength = distanceMeters(
                data.routeX(i), data.routeY(i),
                data.routeX(i + 1), data.routeY(i + 1));
            if (angle.abs() >= MIN_TURN_ANGLE
                    && inLength >= MIN_SEGMENT_METERS
                    && outLength >= MIN_SEGMENT_METERS) {
                _turnIndices.add(i);
                _turnDirections.add(angle > 0 ? 1 : -1);
                _alerted.add(false);
            }
        }
    }

    function turnCount() as Number {
        return _turnIndices.size();
    }

    // Returns -1 (left), 1 (right) when a new turn alert fires for
    // this position (meters from the route origin), otherwise 0.
    // When several turns trigger at once only the nearest is
    // reported, but all are marked as alerted so they do not fire
    // again on the next fix.
    function checkPosition(xMeters as Float, yMeters as Float) as Number {
        var triggered = 0;
        var nearest = ALERT_RADIUS_METERS + 1.0;
        for (var i = 0; i < _turnIndices.size(); i += 1) {
            var vertexIndex = _turnIndices[i];
            var dx = _data.routeX(vertexIndex) - xMeters;
            var dy = _data.routeY(vertexIndex) - yMeters;
            var distance = Math.sqrt(dx * dx + dy * dy).toFloat();
            if (distance > REARM_RADIUS_METERS) {
                _alerted[i] = false;
            } else if (distance <= ALERT_RADIUS_METERS && !_alerted[i]) {
                _alerted[i] = true;
                if (distance < nearest) {
                    nearest = distance;
                    triggered = _turnDirections[i];
                }
            }
        }
        return triggered;
    }

    // Signed bearing change at the vertex in degrees, normalized
    // to (-180, 180]. Positive means the route turns right
    // (bearing increases clockwise), negative means left.
    static function turnAngleDegrees(previousX as Number, previousY as Number,
                                     vertexX as Number, vertexY as Number,
                                     nextX as Number, nextY as Number) as Float {
        var inBearing = bearingDegrees(previousX, previousY, vertexX, vertexY);
        var outBearing = bearingDegrees(vertexX, vertexY, nextX, nextY);
        var change = outBearing - inBearing;
        while (change > 180.0) {
            change -= 360.0;
        }
        while (change <= -180.0) {
            change += 360.0;
        }
        return change;
    }

    // Compass bearing from one point to another, 0 = north,
    // increasing clockwise. Points are meters east/north.
    static function bearingDegrees(fromX as Number, fromY as Number,
                                   toX as Number, toY as Number) as Float {
        var dx = (toX - fromX).toFloat();
        var dy = (toY - fromY).toFloat();
        return (Math.atan2(dx, dy) * 180.0 / Math.PI).toFloat();
    }

    static function distanceMeters(x1 as Number, y1 as Number,
                                   x2 as Number, y2 as Number) as Float {
        var dx = (x2 - x1).toFloat();
        var dy = (y2 - y1).toFloat();
        return Math.sqrt(dx * dx + dy * dy).toFloat();
    }
}
