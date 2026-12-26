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

    private var _data as RouteData;
    private var _turnIndices as Array<Number> = [];
    private var _turnDirections as Array<Number> = [];
    private var _alerted as Array<Boolean> = [];
    // Distance along the route from the start to each vertex.
    private var _cumulativeMeters as Array<Float> = [];

    function initialize(data as RouteData) {
        _data = data;
        var cumulative = 0.0;
        _cumulativeMeters.add(0.0);
        for (var s = 1; s < data.routePointCount; s += 1) {
            cumulative += distanceMeters(
                data.routeX(s - 1), data.routeY(s - 1),
                data.routeX(s), data.routeY(s));
            _cumulativeMeters.add(cumulative);
        }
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

    function totalRouteMeters() as Float {
        return _cumulativeMeters[_cumulativeMeters.size() - 1];
    }

    // Distance along the route of the point nearest to the given
    // position in meters from the route origin (projection onto
    // the nearest segment, clamped to the segment ends).
    function progressMeters(xMeters as Float, yMeters as Float) as Float {
        return nearestProjection(xMeters, yMeters)[0];
    }

    // Shortest distance from the position to the route polyline
    // (issue #109, off-route detection). Same nearest-segment
    // projection as progressMeters, so the two never disagree
    // about which leg of a self-crossing route is nearest.
    function nearestDistanceMeters(xMeters as Float,
                                   yMeters as Float) as Float {
        return nearestProjection(xMeters, yMeters)[1];
    }

    // [progress along route, distance to route] for the nearest
    // point on the polyline.
    private function nearestProjection(xMeters as Float,
                                       yMeters as Float)
            as Array<Float> {
        var bestDistanceSquared = -1.0;
        var bestProgress = 0.0;
        for (var i = 1; i < _data.routePointCount; i += 1) {
            var startX = _data.routeX(i - 1).toFloat();
            var startY = _data.routeY(i - 1).toFloat();
            var segmentX = _data.routeX(i).toFloat() - startX;
            var segmentY = _data.routeY(i).toFloat() - startY;
            var pointX = xMeters - startX;
            var pointY = yMeters - startY;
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
        var bestDistance = bestDistanceSquared > 0.0
            ? Math.sqrt(bestDistanceSquared).toFloat() : 0.0;
        return [bestProgress.toFloat(), bestDistance];
    }

    // Distance along the route from the position to the destination.
    function remainingMeters(xMeters as Float, yMeters as Float) as Float {
        var remaining = totalRouteMeters() - progressMeters(xMeters, yMeters);
        return remaining > 0.0 ? remaining : 0.0;
    }

    // Distance along the route to the next turn, or null when no
    // turn remains (past the last turn, or a route with no turns).
    function nextTurnMeters(xMeters as Float, yMeters as Float) as Float? {
        var progress = progressMeters(xMeters, yMeters);
        for (var i = 0; i < _turnIndices.size(); i += 1) {
            var turnProgress = _cumulativeMeters[_turnIndices[i]];
            if (turnProgress > progress + NEXT_TURN_EPSILON_METERS) {
                return turnProgress - progress;
            }
        }
        return null;
    }

    // Direction of the next turn ahead of the position: -1 for
    // left, 1 for right, 0 when no turn remains. Used by the
    // subdisplay turn arrow (issue #19); same next-turn selection
    // as nextTurnMeters().
    function nextTurnDirection(xMeters as Float, yMeters as Float) as Number {
        var progress = progressMeters(xMeters, yMeters);
        for (var i = 0; i < _turnIndices.size(); i += 1) {
            var turnProgress = _cumulativeMeters[_turnIndices[i]];
            if (turnProgress > progress + NEXT_TURN_EPSILON_METERS) {
                return _turnDirections[i];
            }
        }
        return 0;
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
