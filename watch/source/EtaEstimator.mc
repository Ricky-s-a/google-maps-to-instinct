import Toybox.Lang;

// Remaining-time (ETA) estimation (issue #108). Pure logic, no
// protocol change: the watch estimates from the remaining
// distance along the route and an effective speed.
//
// Effective speed: the smoothed GPS speed while actually
// moving (>= 0.5 m/s); when stopped, crawling, or without a
// speed reading, an assumed speed for the activity type, so
// the ETA neither explodes toward infinity at a standstill
// nor needs a phone-side duration. The assumed-speed path is
// also what a GPX route (no duration from a directions API)
// uses. While paused or off route there is no meaningful ETA,
// so estimateSeconds returns null and the screen shows "--"
// instead of a number that would be wrong.
class EtaEstimator {
    // Activity codes mirror ActivityRecorder: 0 none, 1 walk,
    // 2 run, 3 trail run, 4 hike, 5 mountaineering, 6 cycling.
    // Literals because static functions cannot read another
    // class's consts.
    static function assumedSpeedMps(activityCode as Number)
            as Float {
        if (activityCode == 2) { return 2.8; }
        if (activityCode == 3) { return 2.2; }
        if (activityCode == 4) { return 1.2; }
        if (activityCode == 5) { return 0.8; }
        if (activityCode == 6) { return 4.5; }
        // Walk, and no recording / unknown (GPX default).
        return 1.4;
    }

    // Estimated seconds to the destination, or null when no
    // ETA should be shown (paused, or off route). Within 10m
    // of the goal the answer is 0 regardless of speed.
    static function estimateSeconds(remainingMeters as Float,
                                    speedMps as Float?,
                                    activityCode as Number,
                                    paused as Boolean,
                                    offRoute as Boolean)
            as Number? {
        if (paused || offRoute) {
            return null;
        }
        if (remainingMeters <= 10.0) {
            return 0;
        }
        var effective = assumedSpeedMps(activityCode);
        if (speedMps != null && (speedMps as Float) >= 0.5) {
            effective = speedMps as Float;
        }
        return (remainingMeters / effective + 0.5).toNumber();
    }

    // Compact ETA text: "--" for no estimate, "0min" at the
    // goal, "<1min" under a minute, "~12min" under an hour,
    // "~1h05m" above. Minutes round up so the estimate does
    // not promise an earlier arrival than the math says; the
    // "~" marks it as an estimate, not a schedule.
    static function formatEta(seconds as Number?) as String {
        if (seconds == null) {
            return "--";
        }
        var total = seconds as Number;
        if (total <= 0) {
            return "0min";
        }
        if (total < 60) {
            return "<1min";
        }
        var minutes = (total + 59) / 60;
        if (minutes < 60) {
            return "~" + minutes.toString() + "min";
        }
        var hours = minutes / 60;
        var rest = minutes % 60;
        return "~" + hours.toString() + "h"
            + (rest < 10 ? "0" : "") + rest.toString() + "m";
    }
}
