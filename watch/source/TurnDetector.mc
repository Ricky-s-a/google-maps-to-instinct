import Toybox.Lang;
import Toybox.Math;

// Detects turns from route geometry and decides when to alert.
//
// Coordinates are meters east/north of the route origin (see
// RouteData). A route vertex counts as a turn when the bearing
// change between the incoming and outgoing segments is at least
// MIN_TURN_ANGLE degrees and both segments are at least
// MIN_SEGMENT_METERS long (the length guard keeps dense polyline
// jitter from counting as turns). One exception (issue #63): a
// vertex within MIN_SEGMENT_METERS of the route start cannot have
// a long incoming segment, so it counts as a turn when it is at
// least MIN_START_TURN_METERS along the route, the outgoing
// segment is long enough, and the bearing from the route start
// to the vertex changes by at least MIN_TURN_ANGLE. Measuring
// from the start (not the previous vertex) keeps dense points
// right after the start from hiding or faking the turn, and the
// MIN_START_TURN_METERS floor keeps start-point jitter out.
//
// Alerting is sequential (issue #63): only the next unpassed
// turn is an alert candidate, so close consecutive corners
// vibrate in route order, once each, instead of the later corner
// firing (or being silently consumed) before the earlier one is
// rounded. The position is projected onto the route (progress
// along the polyline); the candidate alerts when it is at most
// ALERT_RADIUS_METERS ahead along the route. Passage is defined
// as progress moving more than NEXT_TURN_EPSILON_METERS past the
// turn, which advances the candidate to the following turn; a
// turn jumped over between fixes (progress leaps past it without
// entering the alert window) is passed silently rather than
// vibrating late, and the following turn may then alert on the
// same fix. An alerted turn never repeats while the walker stays
// near it; it re-arms only after backtracking more than
// REARM_RADIUS_METERS before it along the route, so walking the
// route again after a long backtrack guides again. While the
// position is more than OFF_ROUTE_SUPPRESS_METERS from the route
// line, alert state is frozen: projection progress is not
// trustworthy that far off the line, so nothing alerts, passes,
// or re-arms until the walker is back near the route, at which
// point the rules above apply to the rejoined progress.
//
// The same geometry also gives route progress for the subdisplay
// distance readout (issue #10): the position is projected onto
// the nearest route segment, and remaining / next-turn distances
// are measured along the route from that projection, not as
// straight-line distances. If the route passes near itself, the
// nearest segment wins, which can pick the wrong leg; acceptable
// at walking scale for now, and the alert sequencing above
// inherits that limitation.
class TurnDetector {
    const MIN_TURN_ANGLE = 30.0;
    const MIN_SEGMENT_METERS = 20.0;
    // Floor for the near-start turn exception: closer than this
    // to the start, bearing noise dominates and the vertex is
    // treated as jitter, not a corner to guide.
    const MIN_START_TURN_METERS = 8.0;
    // Alert when the next turn is this far ahead along the route.
    const ALERT_RADIUS_METERS = 50.0;
    // Backtrack this far before an alerted/passed turn along the
    // route to re-arm it.
    const REARM_RADIUS_METERS = 100.0;
    // A turn this close behind the projection counts as passed,
    // so the candidate switches to the following turn instead of
    // flickering around zero at the corner. Also used by the
    // subdisplay next-turn readout.
    const NEXT_TURN_EPSILON_METERS = 2.0;
    // Beyond this distance from the route line, turn alert state
    // is frozen (see header). Same value as the alert radius: if
    // the walker is farther from the line than the alert distance
    // itself, projection ordering is not trustworthy. The
    // off-route banner/reroute has its own sustained threshold
    // (OffRouteDetector); this is only about not vibrating for a
    // corner based on a meaningless projection.
    const OFF_ROUTE_SUPPRESS_METERS = 50.0;

    private var _data as RouteData;
    private var _turnIndices as Array<Number> = [];
    private var _turnDirections as Array<Number> = [];
    private var _alerted as Array<Boolean> = [];
    // Index into _turnIndices of the next unpassed turn: the
    // only alert candidate. Equals the turn count when every
    // turn has been passed.
    private var _nextTurn as Number = 0;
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
            var outLength = distanceMeters(
                data.routeX(i), data.routeY(i),
                data.routeX(i + 1), data.routeY(i + 1));
            if (outLength < MIN_SEGMENT_METERS) {
                continue;
            }
            var inLength = distanceMeters(
                data.routeX(i - 1), data.routeY(i - 1),
                data.routeX(i), data.routeY(i));
            var angle;
            if (inLength >= MIN_SEGMENT_METERS) {
                angle = turnAngleDegrees(
                    data.routeX(i - 1), data.routeY(i - 1),
                    data.routeX(i), data.routeY(i),
                    data.routeX(i + 1), data.routeY(i + 1));
            } else if (_cumulativeMeters[i] < MIN_SEGMENT_METERS
                    && _cumulativeMeters[i] >= MIN_START_TURN_METERS) {
                // Near-start turn (issue #63): the incoming
                // segment is short because the route just began,
                // not because of polyline jitter, so measure the
                // incoming bearing from the route start.
                angle = turnAngleDegrees(
                    data.routeX(0), data.routeY(0),
                    data.routeX(i), data.routeY(i),
                    data.routeX(i + 1), data.routeY(i + 1));
            } else {
                continue;
            }
            if (angle.abs() >= MIN_TURN_ANGLE) {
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

    // Returns -1 (left), 1 (right) when the next unpassed turn
    // newly enters the alert window for this position (meters
    // from the route origin), otherwise 0. At most one turn
    // alerts per call and turns alert in route order; see the
    // header comment for the passage / re-arm / off-route rules.
    function checkPosition(xMeters as Float, yMeters as Float) as Number {
        if (_turnIndices.size() == 0) {
            return 0;
        }
        var projection = nearestProjection(xMeters, yMeters);
        var progress = projection[0];
        if (projection[1] > OFF_ROUTE_SUPPRESS_METERS) {
            // Far off the route line: freeze alert state until
            // the walker is back near the route.
            return 0;
        }
        // Re-arm on a long backtrack: turns the walker has moved
        // more than REARM_RADIUS_METERS back before become
        // candidates again, latest first.
        while (_nextTurn > 0
                && progress < turnProgressMeters(_nextTurn - 1)
                    - REARM_RADIUS_METERS) {
            _nextTurn -= 1;
            _alerted[_nextTurn] = false;
        }
        if (_nextTurn < _turnIndices.size() && _alerted[_nextTurn]
                && progress < turnProgressMeters(_nextTurn)
                    - REARM_RADIUS_METERS) {
            _alerted[_nextTurn] = false;
        }
        // Passage: advance past every turn now behind the
        // projection. Turns jumped over without alerting are
        // passed silently (no late vibration).
        while (_nextTurn < _turnIndices.size()
                && progress > turnProgressMeters(_nextTurn)
                    + NEXT_TURN_EPSILON_METERS) {
            _nextTurn += 1;
        }
        if (_nextTurn < _turnIndices.size() && !_alerted[_nextTurn]
                && turnProgressMeters(_nextTurn) - progress
                    <= ALERT_RADIUS_METERS) {
            _alerted[_nextTurn] = true;
            return _turnDirections[_nextTurn];
        }
        return 0;
    }

    // Distance along the route from the start to turn i.
    private function turnProgressMeters(i as Number) as Float {
        return _cumulativeMeters[_turnIndices[i]];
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
