import Toybox.Lang;
import Toybox.Math;

// Detects turns from route geometry and decides when to alert.
//
// A route vertex counts as a turn when the bearing change between
// the incoming and outgoing segments is at least MIN_TURN_ANGLE
// degrees and both segments are at least MIN_SEGMENT_METERS long
// (the length guard keeps dense polyline jitter from counting as
// turns). checkPosition() returns the direction of the nearest
// turn the position has just come within ALERT_RADIUS_METERS of:
// -1 for a left turn, 1 for a right turn, 0 for no new alert.
// Each turn alerts only once until the position moves more than
// REARM_RADIUS_METERS away from it, so GPS jitter around the
// alert radius does not vibrate repeatedly for the same corner.
class TurnDetector {
    const MIN_TURN_ANGLE = 30.0;
    const MIN_SEGMENT_METERS = 20.0;
    const ALERT_RADIUS_METERS = 50.0;
    const REARM_RADIUS_METERS = 100.0;

    private var _route as Array<Array<Float>>;
    private var _turnIndices as Array<Number> = [];
    private var _turnDirections as Array<Number> = [];
    private var _alerted as Array<Boolean> = [];

    function initialize(route as Array<Array<Float>>) {
        _route = route;
        for (var i = 1; i < route.size() - 1; i += 1) {
            var angle = turnAngleDegrees(route[i - 1], route[i], route[i + 1]);
            var inLength = distanceMeters(route[i - 1][0], route[i - 1][1],
                                          route[i][0], route[i][1]);
            var outLength = distanceMeters(route[i][0], route[i][1],
                                           route[i + 1][0], route[i + 1][1]);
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
    // this position, otherwise 0. When several turns trigger at
    // once only the nearest is reported, but all are marked as
    // alerted so they do not fire again on the next fix.
    function checkPosition(lat as Float, lon as Float) as Number {
        var triggered = 0;
        var nearest = ALERT_RADIUS_METERS + 1.0;
        for (var i = 0; i < _turnIndices.size(); i += 1) {
            var vertex = _route[_turnIndices[i]];
            var distance = distanceMeters(lat, lon, vertex[0], vertex[1]);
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
    static function turnAngleDegrees(previous as Array<Float>, vertex as Array<Float>,
                                     next as Array<Float>) as Float {
        var inBearing = bearingDegrees(previous[0], previous[1], vertex[0], vertex[1]);
        var outBearing = bearingDegrees(vertex[0], vertex[1], next[0], next[1]);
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
    // increasing clockwise. Equirectangular approximation, fine
    // at walking scale.
    static function bearingDegrees(fromLat as Float, fromLon as Float,
                                   toLat as Float, toLon as Float) as Float {
        var metersPerDegLat = 111320.0;
        var metersPerDegLon = 111320.0 * Math.cos(fromLat * Math.PI / 180.0);
        var dx = (toLon - fromLon) * metersPerDegLon;
        var dy = (toLat - fromLat) * metersPerDegLat;
        return (Math.atan2(dx, dy) * 180.0 / Math.PI).toFloat();
    }

    static function distanceMeters(lat1 as Float, lon1 as Float,
                                   lat2 as Float, lon2 as Float) as Float {
        var metersPerDegLat = 111320.0;
        var metersPerDegLon = 111320.0 * Math.cos(lat1 * Math.PI / 180.0);
        var dx = (lon2 - lon1) * metersPerDegLon;
        var dy = (lat2 - lat1) * metersPerDegLat;
        return Math.sqrt(dx * dx + dy * dy).toFloat();
    }
}
