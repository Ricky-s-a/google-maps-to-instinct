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
//
// The same geometry also gives route progress for the subdisplay
// distance readout (issue #10): the position is projected onto
// the nearest route segment, and remaining / next-turn distances
// are measured along the route from that projection, not as
// straight-line distances. If the route passes near itself, the
// nearest segment wins, which can pick the wrong leg; acceptable
// at walking scale for now.
class TurnDetector {
    const MIN_TURN_ANGLE = 30.0;
    const MIN_SEGMENT_METERS = 20.0;
    const ALERT_RADIUS_METERS = 50.0;
    const REARM_RADIUS_METERS = 100.0;
    // A turn this close behind the projection no longer counts as
    // the "next" turn, so the readout switches to the following
    // turn instead of flickering around zero at the corner.
    const NEXT_TURN_EPSILON_METERS = 2.0;

    private var _route as Array<Array<Float>>;
    private var _turnIndices as Array<Number> = [];
    private var _turnDirections as Array<Number> = [];
    private var _alerted as Array<Boolean> = [];
    // Distance along the route from the start to each vertex.
    private var _cumulativeMeters as Array<Float> = [];

    function initialize(route as Array<Array<Float>>) {
        _route = route;
        var cumulative = 0.0;
        _cumulativeMeters.add(0.0);
        for (var s = 1; s < route.size(); s += 1) {
            cumulative += distanceMeters(route[s - 1][0], route[s - 1][1],
                                         route[s][0], route[s][1]);
            _cumulativeMeters.add(cumulative);
        }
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

    function totalRouteMeters() as Float {
        return _cumulativeMeters[_cumulativeMeters.size() - 1];
    }

    // Distance along the route of the point nearest to the given
    // position (projection onto the nearest segment, clamped to
    // the segment ends).
    function progressMeters(lat as Float, lon as Float) as Float {
        var bestDistanceSquared = -1.0;
        var bestProgress = 0.0;
        for (var i = 1; i < _route.size(); i += 1) {
            var start = _route[i - 1];
            var end = _route[i];
            var metersPerDegLat = 111320.0;
            var metersPerDegLon = 111320.0 * Math.cos(start[0] * Math.PI / 180.0);
            var segmentX = (end[1] - start[1]) * metersPerDegLon;
            var segmentY = (end[0] - start[0]) * metersPerDegLat;
            var pointX = (lon - start[1]) * metersPerDegLon;
            var pointY = (lat - start[0]) * metersPerDegLat;
            var segmentLengthSquared = segmentX * segmentX + segmentY * segmentY;
            var fraction = 0.0;
            if (segmentLengthSquared > 0.0) {
                fraction = (pointX * segmentX + pointY * segmentY)
                    / segmentLengthSquared;
                if (fraction < 0.0) {
                    fraction = 0.0;
                }
                if (fraction > 1.0) {
                    fraction = 1.0;
                }
            }
            var dx = pointX - fraction * segmentX;
            var dy = pointY - fraction * segmentY;
            var distanceSquared = dx * dx + dy * dy;
            if (bestDistanceSquared < 0.0 || distanceSquared < bestDistanceSquared) {
                bestDistanceSquared = distanceSquared;
                bestProgress = _cumulativeMeters[i - 1]
                    + fraction * (_cumulativeMeters[i] - _cumulativeMeters[i - 1]);
            }
        }
        return bestProgress.toFloat();
    }

    // Distance along the route from the position to the destination.
    function remainingMeters(lat as Float, lon as Float) as Float {
        var remaining = totalRouteMeters() - progressMeters(lat, lon);
        return remaining > 0.0 ? remaining : 0.0;
    }

    // Distance along the route to the next turn, or null when no
    // turn remains (past the last turn, or a route with no turns).
    function nextTurnMeters(lat as Float, lon as Float) as Float? {
        var progress = progressMeters(lat, lon);
        for (var i = 0; i < _turnIndices.size(); i += 1) {
            var turnProgress = _cumulativeMeters[_turnIndices[i]];
            if (turnProgress > progress + NEXT_TURN_EPSILON_METERS) {
                return turnProgress - progress;
            }
        }
        return null;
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
