import Toybox.Activity;
import Toybox.ActivityRecording;
import Toybox.Lang;
import Toybox.Sensor;
import Toybox.System;

// In-app FIT activity recording (issue #23). The phone picks the
// activity type at share time and sends its code in the protocol
// version 2 chunk header (see RoutePayload.kt); when the route
// arrives, RouteView asks this recorder to start a session of that
// type, so navigation and recording run in the same app (a standard
// Garmin activity cannot run alongside it). GPS is already enabled
// continuously by RouteView; the heart-rate sensor is enabled here
// before the session starts, otherwise the optical HR stays in
// 24/7 low-power mode and the FIT file only gets sparse samples.
//
// State machine (nextState below is the pure transition table and
// is unit-tested; the instance methods apply it to the real
// session):
//
//   IDLE --route with code--> RECORDING --pause--> PAUSED
//     ^                         |  ^                  |
//     |                         |  +-----resume-------+
//     |                    finish request        finish request
//     |                         v                     v
//     +---save / discard--- CONFIRMING --cancel--> back to
//                                                  RECORDING/PAUSED
//
// Save/discard are only reachable from CONFIRMING, so a stray
// button press cannot end a recording. A route re-sent while a
// session is active never stops, restarts, or re-types it: the
// running session wins and only the displayed route changes.
//
// Every transition also persists a snapshot (RouteStore,
// issue #70): if the app exits or is killed while recording,
// the next launch adopts the unsaved session createSession()
// hands back, rebuilds the elapsed timer from the snapshot's
// wall-clock times, and the user can resume or finish it
// instead of the recording being stranded. A finish
// confirmation open at exit is stored as paused. The snapshot
// is cleared only after a successful save/discard, so a failed
// save (issue #49) still recovers on the next launch.
class ActivityRecorder {
    // Activity codes, shared with ActivityType.kt on the phone.
    // Append-only: never renumber (mixed old/new versions).
    const CODE_NONE = 0;
    const CODE_WALK = 1;
    const CODE_RUN = 2;
    const CODE_TRAIL_RUN = 3;
    const CODE_HIKE = 4;
    const CODE_MOUNTAINEERING = 5;
    const CODE_CYCLING = 6;
    const CODE_MOTORBIKE = 7;

    const STATE_IDLE = 0;
    const STATE_RECORDING = 1;
    const STATE_PAUSED = 2;
    const STATE_CONFIRMING = 3;

    const EVENT_START = 0;
    const EVENT_PAUSE = 1;
    const EVENT_RESUME = 2;
    const EVENT_FINISH_REQUEST = 3;
    const EVENT_SAVE = 4;
    const EVENT_DISCARD = 5;
    const EVENT_CANCEL_FINISH = 6;
    const EVENT_LAP = 7;

    private var _session as ActivityRecording.Session?;
    private var _state as Number = STATE_IDLE;
    private var _code as Number = CODE_NONE;
    // Whether the session was recording (vs paused) when the
    // finish confirmation opened, so cancelling returns to the
    // same state and the timer only pauses for the confirmation.
    private var _wasRecording as Boolean = false;
    private var _startedAtMs as Number = 0;
    private var _pausedTotalMs as Number = 0;
    private var _pauseStartedAtMs as Number = 0;
    private var _lastFinishFailed as Boolean = false;
    // Wall-clock mirrors of the timer fields above, for the
    // persisted snapshot (System.getTimer does not survive a
    // restart; epoch seconds do).
    private var _startedAtEpochSec as Number = 0;
    private var _pauseStartedAtEpochSec as Number = 0;
    private var _lastPersistFailed as Boolean = false;

    function initialize() {
    }

    // Static functions cannot read the class consts above (see
    // RouteData.fromStream), so the helpers below use literals
    // mirroring them: codes 0 none, 1 walk, 2 run, 3 trail run,
    // 4 hike, 5 mountaineering, 6 cycling, 7 motorbike (issue
    // #105); states 0 idle,
    // 1 recording, 2 paused, 3 confirming; events 0 start, 1 pause,
    // 2 resume, 3 finish request, 4 save, 5 discard,
    // 6 cancel finish, 7 lap.
    static function isValidCode(code as Number) as Boolean {
        return code >= 0 && code <= 7;
    }

    // Short label for the menu / indicator; also the FIT session
    // name shown in Garmin Connect.
    static function labelForCode(code as Number) as String {
        if (code == 1) { return "Walk"; }
        if (code == 2) { return "Run"; }
        if (code == 3) { return "Trail Run"; }
        if (code == 4) { return "Hike"; }
        if (code == 5) { return "Mountaineering"; }
        if (code == 6) { return "Cycling"; }
        if (code == 7) { return "Motorbike"; }
        return "None";
    }

    static function sportForCode(code as Number) as Activity.Sport {
        if (code == 2 || code == 3) {
            return Activity.SPORT_RUNNING;
        }
        if (code == 4) { return Activity.SPORT_HIKING; }
        if (code == 5) {
            return Activity.SPORT_MOUNTAINEERING;
        }
        if (code == 6) { return Activity.SPORT_CYCLING; }
        if (code == 7) { return Activity.SPORT_MOTORCYCLING; }
        return Activity.SPORT_WALKING;
    }

    static function subSportForCode(code as Number) as Activity.SubSport {
        if (code == 3) { return Activity.SUB_SPORT_TRAIL; }
        return Activity.SUB_SPORT_GENERIC;
    }

    // Pure transition table. wasRecording only matters for the
    // cancel-finish event from the confirming state. Events that
    // do not apply to a state leave it unchanged (in particular,
    // save/discard outside the confirmation do nothing).
    static function nextState(state as Number, event as Number,
                              wasRecording as Boolean) as Number {
        if (state == 0) {
            return event == 0 ? 1 : 0;
        }
        if (state == 1) {
            if (event == 1) { return 2; }
            if (event == 3) { return 3; }
            return 1;
        }
        if (state == 2) {
            if (event == 2) { return 1; }
            if (event == 3) { return 3; }
            return 2;
        }
        // Confirming.
        if (event == 4 || event == 5) {
            return 0;
        }
        if (event == 6) {
            return wasRecording ? 1 : 2;
        }
        return 3;
    }

    // Elapsed recording time for the menu title: m:ss under an
    // hour, h:mm:ss above it.
    static function formatElapsed(elapsedMs as Number) as String {
        var totalSeconds = elapsedMs / 1000;
        if (totalSeconds < 0) {
            totalSeconds = 0;
        }
        var seconds = totalSeconds % 60;
        var minutes = (totalSeconds / 60) % 60;
        var hours = totalSeconds / 3600;
        var secondsText = seconds < 10
            ? "0" + seconds.toString() : seconds.toString();
        if (hours > 0) {
            var minutesText = minutes < 10
                ? "0" + minutes.toString() : minutes.toString();
            return hours.toString() + ":" + minutesText
                + ":" + secondsText;
        }
        return minutes.toString() + ":" + secondsText;
    }

    function state() as Number {
        return _state;
    }

    function code() as Number {
        return _code;
    }

    function isActive() as Boolean {
        return _state != STATE_IDLE;
    }

    function isRecording() as Boolean {
        return _state == STATE_RECORDING;
    }

    function isPaused() as Boolean {
        return _state == STATE_PAUSED;
    }

    function isConfirming() as Boolean {
        return _state == STATE_CONFIRMING;
    }

    function lastFinishFailed() as Boolean {
        return _lastFinishFailed;
    }

    // True when the last snapshot write failed; the view
    // shows it instead of silently risking the recording on
    // the next restart (issue #70).
    function lastPersistFailed() as Boolean {
        return _lastPersistFailed;
    }

    // Persists the current session state, or clears the
    // snapshot while idle. Confirming is stored as paused:
    // requestFinish already stopped the session, and landing
    // back in paused after a restart is resumable and
    // finishable, unlike a stale confirmation.
    function persistSnapshot() as Void {
        if (_state == STATE_IDLE || _code == CODE_NONE) {
            RouteStore.clearRecording();
            _lastPersistFailed = false;
            return;
        }
        var storedState = _state == STATE_RECORDING
            ? STATE_RECORDING : STATE_PAUSED;
        _lastPersistFailed = !RouteStore.saveRecording(
            _code, storedState, _startedAtEpochSec,
            _pausedTotalMs, _pauseStartedAtEpochSec);
    }

    // Adopts a recording left active by a previous app run
    // (issue #70). createSession returns the existing unsaved
    // session; start/stop then matches the snapshot state.
    // Elapsed time is rebuilt from wall-clock times, clamped
    // so a clock change cannot make it negative. Returns
    // false without touching anything when a session is
    // already active here or the snapshot is unusable.
    function recoverRecording(stored as StoredRecording)
            as Boolean {
        if (_state != STATE_IDLE || !isValidCode(stored.code)
                || stored.code == CODE_NONE
                || (stored.state != STATE_RECORDING
                    && stored.state != STATE_PAUSED)) {
            return false;
        }
        if (!(Toybox has :ActivityRecording)) {
            System.println("ActivityRecording not available");
            return false;
        }
        Sensor.setEnabledSensors([Sensor.SENSOR_HEARTRATE]);
        var session = ActivityRecording.createSession({
            :name => labelForCode(stored.code),
            :sport => sportForCode(stored.code),
            :subSport => subSportForCode(stored.code)
        });
        var nowEpochSec = RouteStore.nowEpochSec();
        var nowMs = System.getTimer();
        var startedAgeMs = (nowEpochSec
            - stored.startedAtEpochSec) * 1000;
        if (startedAgeMs < 0) {
            startedAgeMs = 0;
        }
        _session = session;
        _lastFinishFailed = false;
        _code = stored.code;
        _wasRecording = false;
        _startedAtEpochSec = stored.startedAtEpochSec;
        _startedAtMs = nowMs - startedAgeMs;
        _pausedTotalMs = stored.pausedTotalMs;
        _pauseStartedAtEpochSec = stored.pauseStartedAtEpochSec;
        var pauseAgeMs = (nowEpochSec
            - stored.pauseStartedAtEpochSec) * 1000;
        if (pauseAgeMs < 0 || stored.pauseStartedAtEpochSec == 0) {
            pauseAgeMs = 0;
        }
        _pauseStartedAtMs = nowMs - pauseAgeMs;
        if (stored.state == STATE_RECORDING) {
            session.start();
            _state = STATE_RECORDING;
        } else {
            // Already stopped before the exit; stop again in
            // case the system kept it running, so the paused
            // snapshot and the FIT file agree.
            session.stop();
            _state = STATE_PAUSED;
        }
        System.println("Recording recovered: "
                       + labelForCode(_code) + " state="
                       + _state);
        persistSnapshot();
        return true;
    }

    // Starts recording for a newly received route. Returns false
    // without touching anything when the code asks for no
    // recording, is unknown, or a session is already active (a
    // re-sent route must not restart or re-type the recording).
    function startForRoute(code as Number) as Boolean {
        if (_state != STATE_IDLE || !isValidCode(code)
                || code == CODE_NONE) {
            return false;
        }
        if (!(Toybox has :ActivityRecording)) {
            System.println("ActivityRecording not available");
            return false;
        }
        // Enable HR before creating/starting the session so it is
        // recorded at activity rate, not 24/7 rate.
        Sensor.setEnabledSensors([Sensor.SENSOR_HEARTRATE]);
        var session = ActivityRecording.createSession({
            :name => labelForCode(code),
            :sport => sportForCode(code),
            :subSport => subSportForCode(code)
        });
        _session = session;
        _lastFinishFailed = false;
        _code = code;
        _wasRecording = false;
        _startedAtMs = System.getTimer();
        _startedAtEpochSec = RouteStore.nowEpochSec();
        _pausedTotalMs = 0;
        _pauseStartedAtMs = _startedAtMs;
        _pauseStartedAtEpochSec = _startedAtEpochSec;
        // createSession returns the existing session if one was
        // left unsaved by a previous app run; start() then resumes
        // it under its original sport. Adopt it either way so the
        // finish/save flow below can close it out.
        session.start();
        _state = nextState(_state, EVENT_START, false);
        System.println("Recording started: " + labelForCode(code));
        persistSnapshot();
        return true;
    }

    // Pause when recording, resume when paused. No-op otherwise.
    function togglePause() as Boolean {
        if (_session == null) {
            return false;
        }
        var session = _session as ActivityRecording.Session;
        if (_state == STATE_RECORDING) {
            session.stop();
            _pauseStartedAtMs = System.getTimer();
            _pauseStartedAtEpochSec = RouteStore.nowEpochSec();
            _state = nextState(_state, EVENT_PAUSE, false);
            System.println("Recording paused");
            persistSnapshot();
            return true;
        }
        if (_state == STATE_PAUSED) {
            session.start();
            _pausedTotalMs += System.getTimer() - _pauseStartedAtMs;
            _state = nextState(_state, EVENT_RESUME, false);
            System.println("Recording resumed");
            persistSnapshot();
            return true;
        }
        return false;
    }

    function addLap() as Boolean {
        if (_session == null || _state != STATE_RECORDING) {
            return false;
        }
        (_session as ActivityRecording.Session).addLap();
        System.println("Lap");
        return true;
    }

    // Opens the save/discard confirmation. The timer pauses while
    // confirming, like the native activity stop screen.
    function requestFinish() as Boolean {
        if (_session == null
                || (_state != STATE_RECORDING && _state != STATE_PAUSED)) {
            return false;
        }
        _wasRecording = _state == STATE_RECORDING;
        if (_wasRecording) {
            (_session as ActivityRecording.Session).stop();
            _pauseStartedAtMs = System.getTimer();
            _pauseStartedAtEpochSec = RouteStore.nowEpochSec();
        }
        _lastFinishFailed = false;
        _state = nextState(_state, EVENT_FINISH_REQUEST, _wasRecording);
        persistSnapshot();
        return true;
    }

    function cancelFinish() as Boolean {
        if (_session == null || _state != STATE_CONFIRMING) {
            return false;
        }
        if (_wasRecording) {
            (_session as ActivityRecording.Session).start();
            _pausedTotalMs += System.getTimer() - _pauseStartedAtMs;
        }
        _state = nextState(_state, EVENT_CANCEL_FINISH, _wasRecording);
        persistSnapshot();
        return true;
    }

    function confirmSave() as Boolean {
        return finishSession(true);
    }

    function confirmDiscard() as Boolean {
        return finishSession(false);
    }

    private function finishSession(save as Boolean) as Boolean {
        if (_session == null || _state != STATE_CONFIRMING) {
            return false;
        }
        var session = _session as ActivityRecording.Session;
        // The session is already stopped (requestFinish paused it);
        // save/discard closes the FIT file either way. Their Boolean
        // result matters: on failure keep the session and stay in the
        // confirmation so the user can retry or discard instead of
        // silently losing the recording (issue #49).
        var succeeded = false;
        try {
            succeeded = save ? session.save() : session.discard();
        } catch (e) {
            System.println("Recording finish threw: " + e);
            succeeded = false;
        }
        if (!succeeded) {
            _lastFinishFailed = true;
            System.println(save ? "Recording save failed"
                                : "Recording discard failed");
            // Keep the snapshot: if the app exits now, the
            // next launch recovers the session for another
            // save attempt instead of losing it silently.
            persistSnapshot();
            return false;
        }
        _lastFinishFailed = false;
        System.println(save ? "Recording saved" : "Recording discarded");
        _session = null;
        _state = nextState(_state,
                           save ? EVENT_SAVE : EVENT_DISCARD,
                           _wasRecording);
        _code = CODE_NONE;
        _wasRecording = false;
        RouteStore.clearRecording();
        _lastPersistFailed = false;
        // Back to the pre-recording sensor set (compass heading
        // events in RouteView do not need an enabled sensor).
        Sensor.setEnabledSensors([]);
        return true;
    }

    function elapsedMs() as Number {
        if (_state == STATE_IDLE) {
            return 0;
        }
        var now = System.getTimer();
        var elapsed = now - _startedAtMs - _pausedTotalMs;
        if (_state == STATE_PAUSED || _state == STATE_CONFIRMING) {
            elapsed -= now - _pauseStartedAtMs;
        }
        return elapsed < 0 ? 0 : elapsed;
    }
}
