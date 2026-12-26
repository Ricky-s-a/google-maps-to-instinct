import Toybox.Lang;

// Off-route detection state machine (issue #109). Pure logic:
// the caller feeds the distance from the current position to
// the route polyline (TurnDetector.nearestDistanceMeters) with
// a millisecond timestamp, and update() reports transitions:
//
//   0 = no transition, 1 = just went off route,
//  -1 = just came back on route.
//
// GPS fixes jump around by tens of meters, so a single far fix
// must not alarm: the position has to stay beyond
// OFF_ROUTE_METERS for CONFIRM_MS continuously before the
// off-route state (banner + vibration in RouteView) starts.
// Coming back uses a tighter RETURN_METERS threshold
// (hysteresis), so hovering near one threshold does not flap
// the banner on and off. While off route, further far fixes
// report no transition, so the vibration fires once per
// excursion, not on every fix.
class OffRouteDetector {
    const OFF_ROUTE_METERS = 40.0;
    const RETURN_METERS = 25.0;
    const CONFIRM_MS = 10000;

    private var _offRoute as Boolean = false;
    // Timestamp of the first consecutive far fix, or null when
    // the position is not (yet) beyond the threshold.
    private var _farSinceMs as Number?;

    function initialize() {
    }

    function isOffRoute() as Boolean {
        return _offRoute;
    }

    // New route (or reversed route): forget any excursion in
    // progress so the old route's state cannot alarm on the new
    // one.
    function reset() as Void {
        _offRoute = false;
        _farSinceMs = null;
    }

    function update(distanceMeters as Float, nowMs as Number)
            as Number {
        if (_offRoute) {
            if (distanceMeters < RETURN_METERS) {
                _offRoute = false;
                _farSinceMs = null;
                return -1;
            }
            return 0;
        }
        if (distanceMeters > OFF_ROUTE_METERS) {
            if (_farSinceMs == null) {
                _farSinceMs = nowMs;
                return 0;
            }
            if (nowMs - (_farSinceMs as Number) >= CONFIRM_MS) {
                _offRoute = true;
                _farSinceMs = null;
                return 1;
            }
            return 0;
        }
        // Back within the threshold before confirming: the far
        // fixes were a GPS jump, not an excursion.
        _farSinceMs = null;
        return 0;
    }
}
