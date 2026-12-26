import Toybox.Attention;
import Toybox.Communications;
import Toybox.Graphics;
import Toybox.Lang;
import Toybox.Math;
import Toybox.Position;
import Toybox.Sensor;
import Toybox.System;
import Toybox.Timer;
import Toybox.WatchUi;

// Draws the route polyline over a thin road underlay, with flag
// markers at the start (hollow) and goal (filled), plus the
// current GPS position and heading. Zoom levels are meters across
// the screen width. Until the first payload arrives from the
// Android companion app, a "no route" prompt is shown instead of
// a sample route (issue #107). A route-less payload is a
// surrounding map: roads around the phone's location, no route
// line, no flags, and the subdisplay shows MAP plus the map age
// (or OUT when the position has left the fetched area) instead
// of turn/remaining distances. With a route, the top-right
// circular subdisplay shows the distance to the next turn (with
// a direction arrow) and the remaining distance to the
// destination, marked with a flag (issues #10, #19).
class RouteView extends WatchUi.View {
    private var _data as RouteData;
    // False until the first payload (route or surrounding map)
    // arrives; _data is RouteData.empty() with a meaningless
    // origin until then (issue #107).
    private var _hasData as Boolean = false;
    private var _dataReceivedAtMs as Number = 0;
    private var _zoomLevels as Array<Float> = zoomLevels();
    private var _zoomIndex as Number = 1;
    private var _position as Position.Location?;
    private var _heading as Float?;
    private var _turnDetector as TurnDetector;
    // Heading-up (issue #22): when on, the map rotates so the
    // smoothed heading points up. The heading comes from GPS
    // while moving and from the compass while standing still
    // (real-device feedback: rotation matters most when stopped
    // at a corner deciding which way to turn). North-up is the
    // default so the familiar orientation is one Enter press
    // away either way.
    private var _headingUp as Boolean = false;
    private var _mapHeading as Float = 0.0;
    private var _hasMapHeading as Boolean = false;
    private var _speed as Float?;
    private var _speedAtMs as Number?;
    // Smoothed GPS speed for the ETA estimate (issue #108);
    // raw fixes jitter too much to divide by directly.
    private var _smoothedSpeed as Float?;
    private var _gpsHeading as Float?;
    private var _gpsHeadingAtMs as Number?;
    private var _compassHeading as Float?;
    // Pan (issue #28): world-meter offset added to the view
    // center while panning, so the route ahead can be inspected.
    // Exiting pan mode (Menu hold again, or 20s without a press)
    // zeroes it and the view returns to the current position.
    private var _panMode as Boolean = false;
    private var _panOffsetX as Float = 0.0;
    private var _panOffsetY as Float = 0.0;
    private var _panTimer as Timer.Timer?;
    // Activity recording (issue #23): the recorder owns the FIT
    // session; the view owns the menu / finish-confirmation
    // overlay that drives it. Menu (hold Up) opens the overlay
    // while a recording is active and pans otherwise, so the
    // existing pan entry point is preserved when not recording
    // and stays one menu item away while recording.
    private var _recorder as ActivityRecorder = new ActivityRecorder();
    // Off-route detection (issue #109) and the last position in
    // route meters, fed by onPosition (real GPS) or directly by
    // the simulator injection app through onGpsMeters. The map
    // and subdisplay read this instead of converting the GPS
    // fix on every redraw, so both paths behave identically.
    private var _offRoute as OffRouteDetector = new OffRouteDetector();
    private var _lastGpsMeters as Array<Float>?;
    // Automatic rerouting (issue #12): attempt policy, the
    // dedicated Routes key provisioned by the phone for the
    // current route (memory only, issue #119; null disables
    // rerouting), and the destination in microdegrees, kept
    // explicitly across reroutes so repeated reroutes aim at
    // the original goal instead of a snapped polyline end
    // that drifts a little each time. The pending-request
    // fields remember the request-time position (new origin
    // and underlay shift) for when the response arrives.
    private var _reroutePolicy as ReroutePolicy = new ReroutePolicy();
    private var _rerouteApiKey as String?;
    private var _destinationLatMicro as Number?;
    private var _destinationLonMicro as Number?;
    private var _rerouteOriginLatMicro as Number = 0;
    private var _rerouteOriginLonMicro as Number = 0;
    private var _rerouteShiftXMeters as Number = 0;
    private var _rerouteShiftYMeters as Number = 0;
    // Test seam: unit tests and the simulator injection app
    // disable the real network call and feed a recorded
    // response through applyRerouteResponse instead. Always
    // enabled in production.
    private var _rerouteTransportEnabled as Boolean = true;
    private var _menuOpen as Boolean = false;
    // True while the held route is reversed (issue #115);
    // reset when a new route arrives.
    private var _reversed as Boolean = false;
    private var _menuIndex as Number = 0;
    private var _confirmIndex as Number = 0;
    // Exit confirmation while no recording is active is the
    // ExitConfirmView page pushed by RouteDelegate (issue
    // #96); it is not part of this view's overlay.
    // Plan B course import (issue #53): status from
    // CourseImporter, shown as a Personality prompt page
    // (issue #96) drawn over the map in the prompt
    // selectors' geometry (title left of the subwindow,
    // title icon inside it, body below it). It is drawn by
    // this view rather than a layout-XML page of its own:
    // a separate view/delegate/layout cost about 4 kB of
    // the 91.8 kB heap and pushed route-chunk injection
    // into OOM in the simulator, while the prompt geometry
    // and system icons carry the native look on their own.
    // Enter/Start while ready hands the course to the
    // native activity through the start method, from the
    // prompt or, after dismissing it, from the map. A
    // dismissed prompt stays dismissed for that exact
    // status body; a changed status (downloading -> ready
    // / failed) shows it again. Up/Down page the body.
    private var _courseTitle as String?;
    private var _courseBody as String?;
    private var _courseReady as Boolean = false;
    private var _courseWarning as Boolean = false;
    private var _courseStartMethod as Method() as Void?;
    private var _coursePromptShown as Boolean = false;
    private var _coursePromptDismissedBody as String?;
    private var _coursePage as Number = 0;
    // Route persistence (issue #70): wall-clock receive time
    // of the held route/map, whether it came back from
    // storage at launch, whether it is older than the
    // freshness window (OLD ROUTE banner; recording then
    // only starts manually), and whether persisting it or
    // recovering a recording failed (shown, never silent).
    private var _receivedAtEpochSec as Number = 0;
    private var _restoredRoute as Boolean = false;
    private var _staleRoute as Boolean = false;
    private var _routePersistFailed as Boolean = false;
    private var _persistPending as Boolean = false;
    private var _recordingRecoverFailed as Boolean = false;

    function initialize() {
        View.initialize();
        _data = RouteData.empty();
        _turnDetector = new TurnDetector(_data);
    }

    function hasData() as Boolean {
        return _hasData;
    }

    function hasRoute() as Boolean {
        return _hasData && _data.hasRoute();
    }

    // Surrounding-map status for the banner/subdisplay
    // (issue #107): 0 = fresh and covering the position,
    // 1 = position outside the fetched radius, 2 = map older
    // than OLD_MAP_MS, 3 = no data yet. Route mode is always 0.
    // A stale or out-of-coverage map is never presented as the
    // current surroundings without this marker.
    static function mapStatus(hasData as Boolean,
                              hasRoute as Boolean,
                              gpsDistanceFromOriginMeters as Float?,
                              mapRadiusMeters as Number,
                              ageMs as Number) as Number {
        if (!hasData) {
            return 3;
        }
        if (hasRoute) {
            return 0;
        }
        if (gpsDistanceFromOriginMeters != null
                && mapRadiusMeters > 0
                && (gpsDistanceFromOriginMeters as Float)
                    > mapRadiusMeters.toFloat()) {
            return 1;
        }
        if (ageMs > 900000) {
            return 2;
        }
        return 0;
    }

    // Route freshness (issues #70, #64): 0 fresh, 1 stale,
    // 2 unknown basis. A route counts as fresh for 30
    // minutes from when the phone sent it (issue #64; a
    // restored route without a sent time uses its receive
    // time): long enough to share a route and get ready, short
    // enough that a route queued in the mailbox overnight or
    // restored the next day is visibly old and never
    // auto-starts a recording. A basis more than 5 minutes
    // in the future is stale too: phone and watch clocks
    // normally agree within seconds (both sync from the
    // phone/GPS), so a large future offset means the time
    // cannot be trusted for an auto-start decision.
    static function routeFreshness(basisEpochSec as Number,
                                   nowEpochSec as Number)
            as Number {
        if (basisEpochSec <= 0) {
            return 2;
        }
        var ageSec = nowEpochSec - basisEpochSec;
        if (ageSec < -300 || ageSec > 1800) {
            return 1;
        }
        return 0;
    }

    // Whether a live route arrival may auto-start its
    // recording (issue #64): only a fresh sent time counts.
    // Stale (queued too long, or a clock offset too large to
    // trust) and unknown (old phone app, lost sent-time
    // message) both wait for the manual menu Start, so
    // opening the app never silently begins recording an
    // old route.
    static function shouldAutoStartRecording(
            activityCode as Number,
            sentAtEpochSec as Number,
            nowEpochSec as Number) as Boolean {
        return activityCode != 0
            && routeFreshness(sentAtEpochSec, nowEpochSec) == 0;
    }

    function isStaleRoute() as Boolean {
        return _staleRoute;
    }

    function isRestoredRoute() as Boolean {
        return _restoredRoute;
    }

    function routePersistFailed() as Boolean {
        return _routePersistFailed;
    }

    // Activity code waiting for a manual recording start:
    // the held route asked for recording but no session is
    // active (restored route, stale route, or a finished
    // recording on a route still held). 0 when there is
    // nothing to start.
    function pendingActivityCode() as Number {
        if (_recorder.isActive() || !_hasData
                || !_data.hasRoute()) {
            return 0;
        }
        return _data.activityCode;
    }

    // Replaces the displayed route with one received from the phone.
    // Recording (issue #23) starts here, only once the whole route
    // has arrived and validated, so a failed transfer never starts
    // an activity. A re-sent route while a session is active only
    // swaps the displayed route; the running session is untouched
    // (ActivityRecorder.startForRoute refuses to restart it).
    function setRouteData(data as RouteData) as Void {
        if (data.version == 5) {
            // Road-underlay follow-up (issue #65): merge into
            // the displayed route only, or drop it. Never a
            // route replacement, recording start or state reset.
            applyUnderlayUpdate(data);
            return;
        }
        var nowEpochSec = RouteStore.nowEpochSec();
        applyRouteData(data, nowEpochSec, false, false);
        if (data.hasRoute()) {
            System.println("Route received: " + data.routePointCount
                           + " points, " + data.distanceMeters + " m, "
                           + data.roadCount + " roads, activity code "
                           + data.activityCode);
        } else {
            System.println("Surrounding map received: "
                           + data.roadCount + " roads, radius "
                           + data.mapRadiusMeters() + " m");
        }
        persistRoute();
        if (data.hasRoute()) {
            // Completion toast (issue #96): the watch had no
            // route-arrival signal before. A surrounding map
            // does not toast; it is a background refresh, not
            // the awaited route.
            showCompletionToast("Received",
                                Rez.Drawables.CheckToastIcon);
        }
        if (data.hasRoute() && data.activityCode != 0
                && !shouldAutoStartRecording(
                       data.activityCode, data.sentAtEpochSec,
                       nowEpochSec)) {
            // Old or unknown-age route (issue #64): show it
            // with the OLD ROUTE banner and wait for the
            // manual menu Start instead of recording.
        } else if (!_recorder.startForRoute(data.activityCode)
                && _recorder.isActive() && data.activityCode != 0) {
            System.println("Recording already active; keeping "
                           + ActivityRecorder.labelForCode(
                               _recorder.code()));
        }
        WatchUi.requestUpdate();
    }

    // Sent time arriving after its route completed
    // (issue #64): re-judge the held route's freshness,
    // persist the time, and auto-start only when the route
    // turns out fresh and was a live arrival (a restored
    // route never auto-starts, issue #70). A stale verdict
    // just raises the OLD ROUTE banner; a recording already
    // active is never touched either way.
    function onSentAtReceived(transferId as Number,
                              sentAtEpochSec as Number) as Void {
        if (!_hasData || _data.transferId != transferId
                || _data.sentAtEpochSec != 0) {
            return;
        }
        _data.sentAtEpochSec = sentAtEpochSec;
        var nowEpochSec = RouteStore.nowEpochSec();
        _staleRoute = _data.hasRoute()
            && routeFreshness(sentAtEpochSec, nowEpochSec) != 0;
        persistRoute();
        if (!_restoredRoute
                && shouldAutoStartRecording(
                       _data.activityCode, sentAtEpochSec,
                       nowEpochSec)) {
            _recorder.startForRoute(_data.activityCode);
        }
        WatchUi.requestUpdate();
    }

    // Shared route/map swap for a live arrival and a storage
    // restore. Never starts a recording and never persists:
    // the caller decides both (a restore must not auto-start,
    // issue #70; a live arrival persists, a restore is
    // already stored).
    private function applyRouteData(data as RouteData,
                                    receivedAtEpochSec as Number,
                                    reversed as Boolean,
                                    restored as Boolean) as Void {
        exitPanMode();
        _menuOpen = false;
        clearCourseStatus();
        _data = data;
        _hasData = true;
        _receivedAtEpochSec = receivedAtEpochSec;
        _restoredRoute = restored;
        var nowEpochSec = RouteStore.nowEpochSec();
        var ageMs = (nowEpochSec - receivedAtEpochSec) * 1000;
        _dataReceivedAtMs = System.getTimer()
            - (ageMs > 0 ? ageMs : 0);
        // Staleness is judged from the phone's send time
        // (issue #64). A restored route without one falls
        // back to its receive time; a live arrival without
        // one is unknown-age and counts as old, because how
        // long it sat queued cannot be known.
        var basis = data.sentAtEpochSec > 0
            ? data.sentAtEpochSec
            : (restored ? receivedAtEpochSec : 0);
        _staleRoute = data.hasRoute()
            && routeFreshness(basis, nowEpochSec) != 0;
        _turnDetector = new TurnDetector(data);
        // The old route's excursion state and last position are
        // meaningless in the new route's coordinates.
        _offRoute.reset();
        _lastGpsMeters = null;
        _reversed = reversed;
        // A reroute still in flight belongs to the old route;
        // resetting the policy makes its late response a no-op.
        // The key is not touched here: the receiver applies or
        // clears it right after this call (issue #119). A
        // restored route has no key (memory only), so
        // rerouting stays off until a fresh share.
        _reroutePolicy.reset();
        if (data.hasRoute()) {
            var goal = Rerouter.latLonMicroFromMeters(
                data.originLatMicrodegrees,
                data.originLonMicrodegrees,
                data.routeX(data.routePointCount - 1).toFloat(),
                data.routeY(data.routePointCount - 1).toFloat());
            _destinationLatMicro = goal[0];
            _destinationLonMicro = goal[1];
        } else {
            _destinationLatMicro = null;
            _destinationLonMicro = null;
        }
    }

    // Persists the held route/map, remembering failure so
    // the map can show NOT SAVED instead of silently losing
    // the route on the next restart (issue #70). Deferred
    // to the next draw: persisting inside the phone-message
    // handler OOMed in the simulator (the chunk messages and
    // receiver buffers are still referenced by caller frames
    // there, on a 96 KB heap), while by onUpdate they are
    // gone. persistState (onStop) flushes immediately, so
    // exiting before the draw still saves.
    private function persistRoute() as Void {
        _persistPending = true;
    }

    private function persistRouteNow() as Void {
        _persistPending = false;
        if (!_hasData) {
            return;
        }
        _routePersistFailed = !RouteStore.saveRoute(
            _data, _receivedAtEpochSec, _reversed);
    }

    // Restores the persisted route and recording at launch
    // (issue #70), called by RouteApp before phone messages
    // are registered so a queued fresh route still wins.
    // The route comes back for display/navigation only: it
    // never auto-starts a recording, however fresh it is.
    // A recording that was active at exit is adopted through
    // its snapshot even when no route survived, so it can
    // always be resumed or finished. Returns whether a
    // route was restored.
    function restorePersistedState() as Boolean {
        var restoredRoute = false;
        var stored = RouteStore.loadRoute();
        if (stored != null) {
            var route = stored as StoredRoute;
            applyRouteData(route.data, route.receivedAtEpochSec,
                           route.reversed, true);
            restoredRoute = true;
        }
        var recording = RouteStore.loadRecording();
        if (recording != null
                && !_recorder.recoverRecording(
                       recording as StoredRecording)) {
            _recordingRecoverFailed = true;
        }
        WatchUi.requestUpdate();
        return restoredRoute;
    }

    // Final persist on app stop (RouteApp.onStop): the route
    // as currently held (reversed/rerouted included) and the
    // recording snapshot. Both are also written at every
    // change, so this is a belt-and-braces flush, not the
    // only save point an abrupt kill would miss.
    function persistState() as Void {
        persistRouteNow();
        _recorder.persistSnapshot();
    }


    // Merges a road-underlay follow-up (protocol version 5,
    // issue #65) into the displayed route. Applied only when
    // the follow-up carries exactly the route on screen (in
    // its current orientation: a reversed route receives the
    // reversed underlay), so a late follow-up for an older
    // route, a rerouted route, a surrounding map or no route
    // is dropped instead of painting wrong roads. Everything
    // else is preserved: turn/off-route state, pan and menu,
    // reversed flag, reroute policy/key/destination, course
    // status and the recording session. Returns whether the
    // underlay was applied.
    function applyUnderlayUpdate(data as RouteData) as Boolean {
        if (!_hasData || !_data.hasRoute() || !data.hasRoute()) {
            System.println("Underlay update dropped: no route shown");
            return false;
        }
        var candidate = _reversed ? data.reversed() : data;
        if (!_data.sameRouteAs(candidate)) {
            System.println("Underlay update dropped: route mismatch");
            return false;
        }
        candidate.activityCode = _data.activityCode;
        candidate.sentAtEpochSec = _data.sentAtEpochSec;
        candidate.transferId = _data.transferId;
        _data = candidate;
        persistRoute();
        System.println("Underlay applied: " + data.roadCount
                       + " roads, " + data.roadPointCount + " points");
        WatchUi.requestUpdate();
        return true;
    }

    // Road lines in the displayed payload (0 before any data);
    // lets tests observe an underlay merge.
    function underlayRoadCount() as Number {
        return _hasData ? _data.roadCount : 0;
    }

    function setCourseStartMethod(method as Method() as Void) as Void {
        _courseStartMethod = method;
    }

    function setCourseStatus(title as String, body as String,
                             ready as Boolean,
                             warning as Boolean) as Void {
        if (_courseBody == null
                || !body.equals(_courseBody as String)) {
            _coursePage = 0;
        }
        _courseTitle = title;
        _courseBody = body;
        _courseReady = ready;
        _courseWarning = warning;
        var dismissed = _coursePromptDismissedBody;
        _coursePromptShown = dismissed == null
            || !body.equals(dismissed as String);
        if (_coursePromptShown) {
            _coursePromptDismissedBody = null;
            // The prompt replaces the map; an open overlay
            // or pan underneath would confuse Back/Enter.
            _menuOpen = false;
            exitPanMode();
        }
        WatchUi.requestUpdate();
    }

    function isCourseReady() as Boolean {
        return _courseReady;
    }

    function isCoursePromptShown() as Boolean {
        return _coursePromptShown;
    }

    // Back on the course prompt: back to the map, keeping a
    // ready course ready (Enter there still starts it). The
    // same status does not re-show the prompt; the next
    // changed status does.
    function dismissCoursePrompt() as Void {
        _coursePromptDismissedBody = _courseBody;
        _coursePromptShown = false;
        WatchUi.requestUpdate();
    }

    function coursePromptMove(delta as Number) as Void {
        var body = _courseBody;
        if (body != null) {
            _coursePage = coursePromptClampedPage(
                body as String, _coursePage + delta);
        }
        WatchUi.requestUpdate();
    }

    // A fresh route/map replaces any course status (the
    // course flow and the route flow are alternatives from
    // the phone): forget the status, so Enter on the map
    // means heading toggle again, not a stale course start.
    private function clearCourseStatus() as Void {
        _courseTitle = null;
        _courseBody = null;
        _courseReady = false;
        _courseWarning = false;
        _coursePromptShown = false;
        _coursePromptDismissedBody = null;
        _coursePage = 0;
    }

    // Body pages at four lines: the prompt body area is
    // 99px tall in FONT_TINY (23px lines on this device).
    static function coursePromptPageCount(body as String)
            as Number {
        var lines = 1;
        var rest = body;
        while (true) {
            var cut = rest.find("\n");
            if (cut == null) {
                break;
            }
            lines += 1;
            var tail = rest.substring(cut + 1, rest.length());
            rest = tail == null ? "" : tail as String;
        }
        var pages = (lines + 3) / 4;
        return pages < 1 ? 1 : pages;
    }

    static function coursePromptClampedPage(body as String,
                                            page as Number)
            as Number {
        var last = coursePromptPageCount(body) - 1;
        return page < 0 ? 0 : (page > last ? last : page);
    }

    // One page of the body, keeping the CourseImporter's
    // line structure.
    static function coursePromptPageText(body as String,
                                         page as Number)
            as String {
        var first = coursePromptClampedPage(body, page) * 4;
        var text = "";
        var line = 0;
        var rest = body;
        while (true) {
            var cut = rest.find("\n");
            var head = cut == null ? rest
                : rest.substring(0, cut);
            if (line >= first && line < first + 4) {
                text += (text.length() > 0 ? "\n" : "")
                    + (head == null ? "" : head as String);
            }
            if (cut == null) {
                return text;
            }
            line += 1;
            var tail = rest.substring(cut + 1, rest.length());
            rest = tail == null ? "" : tail as String;
        }
        return text;
    }

    // Personality prompt page for the course status
    // (issues #53, #96), in the instinct2x prompt
    // selectors' geometry: dark background, title in the
    // 67x60 area left of the subwindow (x=25, y=9, right
    // justified, FONT_TINY), title icon centered in the
    // subwindow (145, 31), body from y=77 in FONT_TINY
    // centered, page label top-left when the diagnostics
    // page, Enter hint while ready. Nothing runs under
    // the subwindow except its icon.
    private function drawCoursePrompt(dc as Graphics.Dc,
                                      width as Number,
                                      height as Number)
            as Void {
        dc.setColor(Graphics.COLOR_BLACK, Graphics.COLOR_BLACK);
        dc.fillRectangle(0, 0, width, height);
        dc.setColor(Graphics.COLOR_WHITE,
                    Graphics.COLOR_TRANSPARENT);
        var title = _courseTitle;
        if (title != null) {
            // Two-word titles ("Course failed") wrap into
            // the narrow title area like the layout text
            // area would.
            var wrapped = title as String;
            var space = wrapped.find(" ");
            if (space != null) {
                var head = wrapped.substring(0, space);
                var tail = wrapped.substring(
                    space + 1, wrapped.length());
                wrapped = (head == null ? "" : head as String)
                    + "\n"
                    + (tail == null ? "" : tail as String);
            }
            dc.drawText(92, 39, Graphics.FONT_TINY, wrapped,
                        Graphics.TEXT_JUSTIFY_RIGHT
                        | Graphics.TEXT_JUSTIFY_VCENTER);
        }
        // Title icon: warning on failure, check when ready,
        // none while downloading.
        var icon = _courseWarning ? 2
            : (_courseReady ? 1 : 0);
        if (icon != 0) {
            try {
                var bitmap = WatchUi.loadResource(
                    icon == 2
                        ? Rez.Drawables.WarningPromptIcon
                        : Rez.Drawables.CheckToastIcon)
                    as WatchUi.BitmapResource;
                dc.drawBitmap(145 - bitmap.getWidth() / 2,
                              31 - bitmap.getHeight() / 2,
                              bitmap);
            } catch (e) {
                // Icon is decoration; text carries the status.
            }
        }
        var body = _courseBody;
        if (body != null) {
            var pages = coursePromptPageCount(
                body as String);
            if (pages > 1) {
                dc.drawText(8, 8, Graphics.FONT_XTINY,
                            (_coursePage + 1).toString()
                                + "/" + pages.toString(),
                            Graphics.TEXT_JUSTIFY_LEFT);
            }
            dc.drawText(width / 2, 77, Graphics.FONT_TINY,
                        coursePromptPageText(
                            body as String, _coursePage),
                        Graphics.TEXT_JUSTIFY_CENTER);
        }
        if (_courseReady) {
            drawEnterHintIcon(dc);
        }
        dc.setColor(Graphics.COLOR_BLACK,
                    Graphics.COLOR_TRANSPARENT);
    }

    function startCourse() as Void {
        var start = _courseStartMethod;
        if (_courseReady && start != null) {
            start.invoke();
        }
    }

    // Completion toast (issue #96): WatchUi.showToast with a
    // system icon, for the few completions that had no
    // watch-side signal (route received, lap, saved,
    // discarded). Deliberately not used for frequent or
    // already-visible state changes (pause/resume, reverse,
    // zoom), so it does not become running noise. A toast
    // failure must never break the completion it announces,
    // hence the guard and catch; the console line is how
    // firing is confirmed in the simulator.
    static function showCompletionToast(
            text as String,
            icon as Lang.ResourceId) as Void {
        System.println("Toast: " + text);
        if (WatchUi has :showToast) {
            try {
                WatchUi.showToast(text, {:icon => icon});
            } catch (e) {
                System.println("Toast failed: " + e);
            }
        }
    }

    // The hint icon at its personality location: centered at
    // (166, 31) on this device, against the right edge next
    // to the physical Enter/Start button. The layout pages
    // (exit confirmation, course prompt) place the same icon
    // through the system_loc__hint_button_right_top selector;
    // this view draws by hand, so it uses the selector's
    // coordinates for the instinct2x definition.
    static function drawEnterHintIcon(dc as Graphics.Dc)
            as Void {
        try {
            var icon = WatchUi.loadResource(
                Rez.Drawables.EnterHintIcon)
                as WatchUi.BitmapResource;
            dc.drawBitmap(166 - icon.getWidth() / 2,
                          31 - icon.getHeight() / 2, icon);
        } catch (e) {
            // A hint must never break the screen under it.
        }
    }

    function recorderState() as Number {
        return _recorder.state();
    }

    function isRecordingActive() as Boolean {
        return _recorder.isActive();
    }

    // Accessors for the activity data screen (issue #102),
    // which reads the recorder through this view so the
    // session stays owned here.
    function recorderCode() as Number {
        return _recorder.code();
    }

    function recorderElapsedMs() as Number {
        return _recorder.elapsedMs();
    }

    function togglePauseRecording() as Void {
        _recorder.togglePause();
    }

    // Opens the recording menu overlay; used when the data
    // screen hands back to the map with Menu, so lap and
    // finish stay reachable from there.
    function openRecordingMenu() as Void {
        if (_recorder.isActive()) {
            _menuOpen = true;
            _menuIndex = 0;
        }
        WatchUi.requestUpdate();
    }

    // Pushes the activity data screen (issue #102). Only
    // reachable from the recording menu, which only exists
    // while a session is active, so No recording never
    // shows it.
    function openDataScreen() as Void {
        System.println("ActivityScreen: open");
        var screenView = new ActivityScreenView(self);
        WatchUi.pushView(
            screenView,
            new ActivityScreenDelegate(screenView, self),
            WatchUi.SLIDE_IMMEDIATE);
    }

    function isOverlayOpen() as Boolean {
        return _menuOpen || _recorder.isConfirming();
    }

    // Back while idle (no menu, no finish confirmation, no
    // recording) opens the exit confirmation instead of
    // exiting at once. RouteDelegate pushes ExitConfirmView
    // when this is true.
    function shouldOpenExitConfirmation() as Boolean {
        return !_menuOpen && !_recorder.isConfirming()
            && !_recorder.isActive();
    }

    // Menu items for a recorder state (ActivityRecorder STATE_*:
    // 1 recording, 2 paused, 0 idle; literals because static
    // functions cannot read another class's consts either).
    // "Data" (the activity data screen, issue #102) is first
    // and preselected while recording, so Menu then Enter
    // opens it without disturbing any existing map button.
    // "Reverse" (issue #115) sits before "Finish" and is also
    // on the idle menu, so reversing works with no recording;
    // that makes idle pan Menu -> Enter (Pan preselected)
    // instead of Menu alone, the price of giving Reverse an
    // entry point. The confirming state has no menu.
    static function menuItems(state as Number) as Array<String> {
        return menuItemsWithPending(state, 0);
    }

    // Idle menu with a recording waiting to be started
    // manually (restored/stale route, issue #70): Start is
    // first and preselected, so Menu then Enter starts it,
    // the same deliberate two-press shape as the other
    // entries. Without a pending code the idle menu is the
    // existing Pan/Reverse pair, unchanged.
    static function menuItemsWithPending(state as Number,
                                         pendingCode as Number)
            as Array<String> {
        if (state == 1) {
            return ["Data", "Pan", "Pause", "Lap", "Reverse",
                    "Finish"];
        }
        if (state == 2) {
            return ["Data", "Pan", "Resume", "Reverse", "Finish"];
        }
        if (state == 0) {
            return pendingCode != 0
                ? ["Start", "Pan", "Reverse"]
                : ["Pan", "Reverse"];
        }
        return [] as Array<String>;
    }

    // Menu action for an item index: 0 none, 1 pan,
    // 2 pause/resume, 3 lap, 4 finish, 5 data screen,
    // 6 reverse route, 7 start pending recording.
    static function menuAction(state as Number, index as Number)
            as Number {
        return menuActionWithPending(state, index, 0);
    }

    static function menuActionWithPending(state as Number,
                                          index as Number,
                                          pendingCode as Number)
            as Number {
        if (state == 1) {
            if (index == 0) { return 5; }
            if (index == 1) { return 1; }
            if (index == 2) { return 2; }
            if (index == 3) { return 3; }
            if (index == 4) { return 6; }
            if (index == 5) { return 4; }
            return 0;
        }
        if (state == 2) {
            if (index == 0) { return 5; }
            if (index == 1) { return 1; }
            if (index == 2) { return 2; }
            if (index == 3) { return 6; }
            if (index == 4) { return 4; }
            return 0;
        }
        if (state == 0) {
            if (pendingCode != 0) {
                if (index == 0) { return 7; }
                if (index == 1) { return 1; }
                if (index == 2) { return 6; }
                return 0;
            }
            if (index == 0) { return 1; }
            if (index == 1) { return 6; }
            return 0;
        }
        return 0;
    }

    function isReversed() as Boolean {
        return _reversed;
    }

    // Reverse the held route in place (issue #115): start and
    // goal swap, turn guidance and remaining distance measure
    // the other way, and choosing Reverse again restores the
    // original direction. The recording session is not
    // touched, so reversing mid-recording cannot break it; the
    // last known position shifts into the new coordinates so
    // the map does not jump. No-op without a route (surrounding
    // map / nothing received yet).
    function reverseRoute() as Void {
        if (!_data.hasRoute()) {
            return;
        }
        var goalX = _data.routeX(_data.routePointCount - 1);
        var goalY = _data.routeY(_data.routePointCount - 1);
        // The destination after reversing is the old start,
        // which is the old origin itself.
        _destinationLatMicro = _data.originLatMicrodegrees;
        _destinationLonMicro = _data.originLonMicrodegrees;
        _data = _data.reversed();
        _turnDetector = new TurnDetector(_data);
        _offRoute.reset();
        _reroutePolicy.reset();
        if (_lastGpsMeters != null) {
            var gps = _lastGpsMeters as Array<Float>;
            _lastGpsMeters = [gps[0] - goalX, gps[1] - goalY];
        }
        _reversed = !_reversed;
        System.println("Route reversed: reversed=" + _reversed);
        // The reversed direction is what a restart restores;
        // the receive time (and so the age) does not reset.
        persistRoute();
        WatchUi.requestUpdate();
    }

    static function confirmItems() as Array<String> {
        return ["Save", "Discard", "Cancel"];
    }

    static function confirmItemsAfterFailure() as Array<String> {
        return ["Retry Save", "Discard", "Cancel"];
    }

    // Menu / confirmation overlay layout for a width x height
    // display: [boxX, boxY, boxWidth, boxHeight, titleY,
    // firstItemY, itemStep]. The 112px box is centered, so on
    // the 176px display its edges sit at x=32 and x=144, inside
    // the chamfered corners. Six menu items (Reverse added,
    // issue #115) plus the title fit the 144px height at an
    // 18px step.
    static function overlayLayout(width as Number, height as Number)
            as Array<Number> {
        return [(width - 112) / 2, 16, 112, 144, 20, 44, 18];
    }

    // Menu button (hold Up): leave pan, or open the menu
    // (recording menu while a session is active, route menu
    // with Pan/Reverse otherwise, issue #115). While the
    // overlay is open the delegate ignores Menu, so this is
    // not called then.
    function onMenuButton() as Void {
        if (_panMode) {
            exitPanMode();
        } else {
            _menuOpen = true;
            _menuIndex = 0;
        }
        WatchUi.requestUpdate();
    }

    // Back button outside pan mode, while an overlay is open
    // or a recording is active: closes the menu, cancels the
    // finish confirmation, or opens the finish confirmation.
    // While idle RouteDelegate pushes the exit confirmation
    // page instead (shouldOpenExitConfirmation), so this
    // returns false then and never exits at once.
    function onBackButton() as Boolean {
        if (_menuOpen) {
            _menuOpen = false;
            WatchUi.requestUpdate();
            return true;
        }
        if (_recorder.isConfirming()) {
            _recorder.cancelFinish();
            WatchUi.requestUpdate();
            return true;
        }
        if (_recorder.isActive()) {
            _confirmIndex = 0;
            _recorder.requestFinish();
            WatchUi.requestUpdate();
            return true;
        }
        return false;
    }

    // Up/Down while the overlay is open: move the selection,
    // wrapping at both ends.
    function overlayMove(delta as Number) as Void {
        if (_recorder.isConfirming()) {
            var count = confirmItems().size();
            _confirmIndex = (_confirmIndex + delta + count) % count;
        } else if (_menuOpen) {
            var items = menuItemsWithPending(
                _recorder.state(), pendingActivityCode());
            if (items.size() == 0) {
                return;
            }
            _menuIndex = (_menuIndex + delta + items.size())
                % items.size();
        } else {
            return;
        }
        WatchUi.requestUpdate();
    }

    // Enter while the overlay is open: run the selected item.
    function overlaySelect() as Void {
        if (_recorder.isConfirming()) {
            if (_confirmIndex == 0) {
                if (_recorder.confirmSave()) {
                    showCompletionToast(
                        "Saved", Rez.Drawables.CheckToastIcon);
                }
            } else if (_confirmIndex == 1) {
                if (_recorder.confirmDiscard()) {
                    showCompletionToast(
                        "Discarded",
                        Rez.Drawables.CheckToastIcon);
                }
            } else {
                _recorder.cancelFinish();
            }
            WatchUi.requestUpdate();
            return;
        }
        if (!_menuOpen) {
            return;
        }
        var action = menuActionWithPending(
            _recorder.state(), _menuIndex, pendingActivityCode());
        _menuOpen = false;
        if (action == 5) {
            openDataScreen();
            return;
        }
        if (action == 1) {
            togglePanMode();
            return;
        }
        if (action == 7) {
            // Manual start for a restored/stale route: the
            // deliberate confirmation issue #64 requires
            // instead of an auto-start.
            if (!_recorder.startForRoute(_data.activityCode)) {
                System.println("Manual recording start failed");
            }
        } else if (action == 2) {
            _recorder.togglePause();
        } else if (action == 3) {
            if (_recorder.addLap()) {
                showCompletionToast(
                    "Lap", Rez.Drawables.CheckToastIcon);
            }
        } else if (action == 6) {
            reverseRoute();
        } else if (action == 4) {
            _confirmIndex = 0;
            _recorder.requestFinish();
        }
        WatchUi.requestUpdate();
    }

    function onShow() as Void {
        Position.enableLocationEvents(Position.LOCATION_CONTINUOUS, method(:onPosition));
        // Compass heading for standing-still rotation. Sensor
        // events arrive about once a second.
        Sensor.enableSensorEvents(method(:onSensor));
    }

    function onHide() as Void {
        Position.enableLocationEvents(Position.LOCATION_DISABLE, method(:onPosition));
        Sensor.enableSensorEvents(null);
        stopPanTimer();
    }

    function onSensor(info as Sensor.Info) as Void {
        if (info.heading == null) {
            return;
        }
        _compassHeading = info.heading;
        var nowMs = System.getTimer();
        var speed = isFreshReading(nowMs, _speedAtMs, 5000)
            ? _speed : null;
        var hasGpsHeading = _gpsHeading != null
            && isFreshReading(nowMs, _gpsHeadingAtMs, 5000);
        if (headingSource(speed, hasGpsHeading, true) == 2
                && applyHeading(info.heading as Float, 0.4, 0.035)) {
            WatchUi.requestUpdate();
        }
    }

    // Which heading drives the map: 0 = none (keep the last
    // heading), 1 = GPS, 2 = compass. GPS heading is only
    // meaningful while moving, so at walking speed and above it
    // wins; below that the compass takes over so the map still
    // rotates while standing still. With no compass reading at
    // low speed the heading stays fixed instead of chasing the
    // wandering GPS heading. Before the first speed reading the
    // compass wins when available, with GPS as the fallback.
    static function headingSource(speed as Float?,
                                  hasGpsHeading as Boolean,
                                  hasCompassHeading as Boolean)
            as Number {
        if (speed != null && (speed as Float) >= 0.5) {
            return hasGpsHeading ? 1 : (hasCompassHeading ? 2 : 0);
        }
        if (speed != null) {
            return hasCompassHeading ? 2 : 0;
        }
        return hasCompassHeading ? 2 : (hasGpsHeading ? 1 : 0);
    }

    // Feeds one heading reading into the smoothed map heading.
    // The deadband ignores compass jitter of a couple of
    // degrees, and the per-update step cap keeps a source
    // switch (GPS <-> compass) or a magnetometer jump from
    // snapping the map around in one frame. Returns whether
    // the map heading actually moved.
    private function applyHeading(nextHeading as Float, alpha as Float,
                                  deadband as Float) as Boolean {
        _heading = nextHeading;
        if (!_hasMapHeading) {
            _mapHeading = normalizeAngle(nextHeading);
            _hasMapHeading = true;
            return true;
        }
        if (!shouldApplyHeading(_mapHeading, nextHeading, deadband)) {
            return false;
        }
        _mapHeading = smoothHeadingCapped(_mapHeading, nextHeading,
                                          alpha, 0.44);
        return true;
    }

    static function shouldApplyHeading(previous as Float, next as Float,
                                       deadband as Float) as Boolean {
        return normalizeAngle(next - previous).abs() > deadband;
    }

    // A GPS heading/speed reading is fresh for a few seconds.
    // Sensor events arrive about once a second and position events
    // can pause, so stale GPS values must not keep the compass
    // suppressed after stopping (issue #62).
    static function isFreshReading(nowMs as Number,
                                   readingAtMs as Number?,
                                   maxAgeMs as Number) as Boolean {
        if (readingAtMs == null) {
            return false;
        }
        var ageMs = nowMs - (readingAtMs as Number);
        return ageMs >= 0 && ageMs <= maxAgeMs;
    }

    function onPosition(info as Position.Info) as Void {
        _position = info.position;
        _speed = info.speed;
        if (info.speed != null) {
            var speed = info.speed as Float;
            _smoothedSpeed = _smoothedSpeed == null
                ? speed
                : (_smoothedSpeed as Float) * 0.7 + speed * 0.3;
        }
        var nowMs = System.getTimer();
        _speedAtMs = info.speed != null ? nowMs : null;
        _gpsHeading = info.heading;
        _gpsHeadingAtMs = info.heading != null ? nowMs : null;
        var source = headingSource(_speed, info.heading != null,
                                   _compassHeading != null);
        if (source == 1) {
            applyHeading(info.heading as Float, 0.35, 0.0);
        } else if (source == 2) {
            applyHeading(_compassHeading as Float, 0.4, 0.035);
        }
        if (_position != null && _hasData) {
            var gps = gpsMeters();
            onGpsMeters(gps[0], gps[1], nowMs);
        }
        WatchUi.requestUpdate();
    }

    // Position pipeline shared by real GPS fixes and the
    // simulator injection app (issue #109): turn alerts and
    // off-route detection both run here, so an injected
    // position exercises exactly the production path. nowMs is
    // a millisecond timestamp (System.getTimer for real fixes;
    // synthetic values let the injection app confirm an
    // excursion without waiting out the 10s window).
    function onGpsMeters(xMeters as Float, yMeters as Float,
                         nowMs as Number) as Void {
        _lastGpsMeters = [xMeters, yMeters];
        if (!_data.hasRoute()) {
            // Surrounding map: no turns to alert and no route
            // to be off (issue #107).
            WatchUi.requestUpdate();
            return;
        }
        var direction = _turnDetector.checkPosition(xMeters, yMeters);
        if (direction != 0) {
            vibrateForTurn(direction);
        }
        var distance = _turnDetector.nearestDistanceMeters(
            xMeters, yMeters);
        var transition = _offRoute.update(distance, nowMs);
        if (transition == 1) {
            vibrateOffRoute();
            maybeStartReroute(xMeters, yMeters, nowMs);
        } else if (transition == -1) {
            System.println("Back on route");
            _reroutePolicy.onBackOnRoute();
        } else if (_offRoute.isOffRoute()) {
            // Still out: a retry may be due after cooldown /
            // backoff once the position has moved (issue #12).
            maybeStartReroute(xMeters, yMeters, nowMs);
        }
        WatchUi.requestUpdate();
    }

    function isOffRoute() as Boolean {
        return _offRoute.isOffRoute();
    }

    // Provisions or clears the dedicated auto-reroute API key
    // (issue #119). Memory only: never stored, never logged.
    // An empty key clears.
    function setRerouteApiKey(key as String) as Void {
        if (key.length() == 0) {
            _rerouteApiKey = null;
            System.println("Reroute key cleared");
        } else {
            _rerouteApiKey = key;
            System.println("Reroute key received");
        }
    }

    function hasRerouteKey() as Boolean {
        return _rerouteApiKey != null;
    }

    function isRerouting() as Boolean {
        return _reroutePolicy.isInFlight();
    }

    function rerouteAttempts() as Number {
        return _reroutePolicy.attempts();
    }

    // Test seam (unit tests / simulator injection): when
    // disabled, a reroute attempt is recorded but no network
    // request is made; the test feeds a recorded response
    // through applyRerouteResponse.
    function setRerouteTransportEnabled(enabled as Boolean)
            as Void {
        _rerouteTransportEnabled = enabled;
    }

    // Starts a reroute request when off route, a key is
    // provisioned and the policy allows an attempt (cooldown,
    // backoff, movement, per-excursion cap; issue #12). The
    // request goes from the current position to the stored
    // destination with the route's travel mode. Without a
    // key this is a no-op and the OFF ROUTE banner plus
    // manual re-share remain the fallback.
    private function maybeStartReroute(xMeters as Float,
                                       yMeters as Float,
                                       nowMs as Number) as Void {
        if (!_data.hasRoute() || _rerouteApiKey == null
                || _destinationLatMicro == null
                || _destinationLonMicro == null) {
            return;
        }
        if (!_reroutePolicy.shouldAttempt(nowMs, xMeters,
                                          yMeters)) {
            return;
        }
        var origin = Rerouter.latLonMicroFromMeters(
            _data.originLatMicrodegrees,
            _data.originLonMicrodegrees, xMeters, yMeters);
        _rerouteOriginLatMicro = origin[0];
        _rerouteOriginLonMicro = origin[1];
        _rerouteShiftXMeters = RouteData.roundToNumber(xMeters);
        _rerouteShiftYMeters = RouteData.roundToNumber(yMeters);
        _reroutePolicy.markStarted(nowMs, xMeters, yMeters);
        System.println("Reroute requested attempt="
                       + _reroutePolicy.attempts());
        if (!_rerouteTransportEnabled) {
            WatchUi.requestUpdate();
            return;
        }
        var params = Rerouter.buildRequestParams(
            _rerouteOriginLatMicro, _rerouteOriginLonMicro,
            _destinationLatMicro as Number,
            _destinationLonMicro as Number,
            Rerouter.travelModeForActivityCode(
                _data.activityCode));
        Communications.makeWebRequest(
            "https://routes.googleapis.com/directions/v2:computeRoutes",
            params,
            {:method =>
                 Communications.HTTP_REQUEST_METHOD_POST,
             :headers => {
                 "Content-Type" =>
                     Communications.REQUEST_CONTENT_TYPE_JSON,
                 "X-Goog-Api-Key" => _rerouteApiKey as String,
                 "X-Goog-FieldMask" => Rerouter.fieldMask()
             },
             :responseType =>
                 Communications.HTTP_RESPONSE_CONTENT_TYPE_JSON},
            method(:onRerouteResponse));
        WatchUi.requestUpdate();
    }

    function onRerouteResponse(
            responseCode as Number,
            data as Dictionary or String or Null) as Void {
        applyRerouteResponse(responseCode, data,
                             System.getTimer());
    }

    // Applies a Routes response to the held route. Only a
    // fully validated new route replaces the old one; every
    // failure (HTTP error, malformed body, undecodable or
    // implausible polyline) keeps the old route and the OFF
    // ROUTE banner, and schedules the policy backoff. A late
    // response for a route that has since been replaced,
    // reversed or rejoined is ignored. The recording session
    // is never touched. Returns whether the route changed.
    function applyRerouteResponse(
            responseCode as Number,
            data as Dictionary or String or Null,
            nowMs as Number) as Boolean {
        if (!_reroutePolicy.isInFlight()) {
            System.println("Reroute response ignored code="
                           + responseCode);
            return false;
        }
        var parsed = data instanceof Dictionary
            ? Rerouter.parseResponse(responseCode,
                                     data as Dictionary)
            : null;
        if (parsed == null) {
            _reroutePolicy.markFailed(nowMs);
            System.println("Reroute failed code="
                           + responseCode);
            WatchUi.requestUpdate();
            return false;
        }
        var distanceMeters = parsed.distanceMeters;
        var decoded = Rerouter.decodePolylineToMeters(
            parsed.encodedPolyline,
            _rerouteOriginLatMicro, _rerouteOriginLonMicro);
        if (decoded == null) {
            _reroutePolicy.markFailed(nowMs);
            System.println("Reroute failed: bad polyline");
            WatchUi.requestUpdate();
            return false;
        }
        var simplified = Rerouter.simplifyPoints(
            decoded as Array<Number>, 200);
        // Plausibility: the route must start near the request
        // position (the new origin) and end near the stored
        // destination. 1000 m allows road snapping away from
        // the exact points while rejecting a wrong response.
        var pointCount = simplified.size() / 2;
        var startDist = Math.sqrt(
            (simplified[0] * simplified[0]
             + simplified[1] * simplified[1]).toFloat());
        var destMeters = destinationMetersInCurrentRoute();
        var endDx = simplified[(pointCount - 1) * 2].toFloat()
            - (destMeters[0] - _rerouteShiftXMeters);
        var endDy = simplified[(pointCount - 1) * 2 + 1].toFloat()
            - (destMeters[1] - _rerouteShiftYMeters);
        var endDist = Math.sqrt(endDx * endDx + endDy * endDy);
        if (startDist > 1000.0 || endDist > 1000.0) {
            _reroutePolicy.markFailed(nowMs);
            System.println("Reroute failed: implausible route");
            WatchUi.requestUpdate();
            return false;
        }
        var newData = Rerouter.buildReroutedRouteData(
            _data, simplified, distanceMeters,
            _rerouteOriginLatMicro, _rerouteOriginLonMicro,
            _rerouteShiftXMeters, _rerouteShiftYMeters);
        if (newData == null) {
            _reroutePolicy.markFailed(nowMs);
            System.println("Reroute failed: invalid route data");
            WatchUi.requestUpdate();
            return false;
        }
        var oldTransferId = _data.transferId;
        _data = newData as RouteData;
        _data.transferId = oldTransferId;
        // A rerouted route is generated now, on the watch:
        // it is fresh by construction and replaces the
        // persisted route, so a restart restores the route
        // actually being followed (issue #70).
        _data.sentAtEpochSec = RouteStore.nowEpochSec();
        _receivedAtEpochSec = _data.sentAtEpochSec;
        _restoredRoute = false;
        _staleRoute = false;
        _turnDetector = new TurnDetector(_data);
        _offRoute.reset();
        _reroutePolicy.markSucceeded();
        // The request-time position is the new origin; the
        // next GPS fix corrects for movement since then.
        _lastGpsMeters = [0.0, 0.0];
        _dataReceivedAtMs = nowMs;
        persistRoute();
        System.println("Reroute succeeded points="
                       + _data.routePointCount
                       + " distance=" + _data.distanceMeters);
        vibrateRerouted();
        WatchUi.requestUpdate();
        return true;
    }

    // Stored destination in meters east/north of the current
    // route origin. Caller ensures a destination is stored.
    private function destinationMetersInCurrentRoute()
            as Array<Float> {
        var originLat = _data.originLatMicrodegrees / 1000000.0;
        var metersPerDegLon = 111320.0
            * Math.cos(originLat * Math.PI / 180.0);
        var x = ((_destinationLonMicro as Number)
                 - _data.originLonMicrodegrees) / 1000000.0
            * metersPerDegLon;
        var y = ((_destinationLatMicro as Number)
                 - _data.originLatMicrodegrees) / 1000000.0
            * 111320.0;
        return [x.toFloat(), y.toFloat()];
    }

    // Reroute success: one short pulse, distinct from the
    // turn patterns (two short / one long) and the off-route
    // pattern (three long). The banner also disappears
    // because the new route starts at the current position.
    private function vibrateRerouted() as Void {
        if (Attention has :vibrate) {
            Attention.vibrate([
                new Attention.VibeProfile(100, 150)
            ]);
        }
    }

    // Remaining distance / next turn / ETA for the activity
    // data screen's third page (issue #108), read through this
    // view like the recorder accessors above. All null / "--"
    // before the first position fix. The ETA uses the smoothed
    // GPS speed while it is fresh and moving, and the assumed
    // speed for the activity otherwise (EtaEstimator); a stale
    // speed (GPS lost) must not keep an old pace alive.
    function remainingMeters() as Float? {
        if (_lastGpsMeters == null || !_data.hasRoute()) {
            // No fix yet, or a surrounding map with no route
            // to measure along (issue #107).
            return null;
        }
        var gps = _lastGpsMeters as Array<Float>;
        return _turnDetector.remainingMeters(gps[0], gps[1]);
    }

    function nextTurnMeters() as Float? {
        if (_lastGpsMeters == null || !_data.hasRoute()) {
            return null;
        }
        var gps = _lastGpsMeters as Array<Float>;
        return _turnDetector.nextTurnMeters(gps[0], gps[1]);
    }

    function nextTurnDirection() as Number {
        if (_lastGpsMeters == null || !_data.hasRoute()) {
            return 0;
        }
        var gps = _lastGpsMeters as Array<Float>;
        return _turnDetector.nextTurnDirection(gps[0], gps[1]);
    }

    function etaSeconds() as Number? {
        var remaining = remainingMeters();
        if (remaining == null) {
            return null;
        }
        var speed = isFreshReading(System.getTimer(),
                                   _speedAtMs, 10000)
            ? _smoothedSpeed : null;
        var code = _recorder.isActive()
            ? _recorder.code() : _data.activityCode;
        // Recorder state 2 is paused (see ActivityRecorder).
        return EtaEstimator.estimateSeconds(
            remaining, speed, code,
            _recorder.state() == 2, _offRoute.isOffRoute());
    }

    function etaText() as String {
        return EtaEstimator.formatEta(etaSeconds());
    }

    // Last known position in route meters, or null before the
    // first fix (and right after a new route arrives).
    function lastGpsMeters() as Array<Float>? {
        return _lastGpsMeters;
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
    // Off-route alert (issue #109): three long pulses, distinct
    // from both turn patterns (two short / one long), fired
    // once when the excursion is confirmed. The println is the
    // simulator-visible marker, as with turn alerts.
    private function vibrateOffRoute() as Void {
        System.println("Off route");
        if (Attention has :vibrate) {
            Attention.vibrate([
                new Attention.VibeProfile(100, 300),
                new Attention.VibeProfile(0, 150),
                new Attention.VibeProfile(100, 300),
                new Attention.VibeProfile(0, 150),
                new Attention.VibeProfile(100, 300)
            ]);
        }
    }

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
    // position within it can be grasped; issue #113: 6400m added
    // as the wide-map overview now that the road underlay covers
    // twice the area -- corridor 500m each side, surrounding map
    // 1600m box -- thinned to a major-road skeleton at that
    // scale instead of blank edges).
    static function zoomLevels() as Array<Float> {
        return [200.0, 400.0, 800.0, 1600.0, 3200.0, 6400.0];
    }

    function currentZoomMeters() as Float {
        return _zoomLevels[_zoomIndex];
    }

    static function zoomLabel(meters as Float) as String {
        return meters.toNumber().toString() + "m";
    }

    function toggleHeadingUp() as Void {
        _headingUp = !_headingUp;
        WatchUi.requestUpdate();
    }

    function isHeadingUp() as Boolean {
        return _headingUp;
    }

    function isPanMode() as Boolean {
        return _panMode;
    }

    function togglePanMode() as Void {
        if (_panMode) {
            exitPanMode();
        } else {
            _panMode = true;
            _panOffsetX = 0.0;
            _panOffsetY = 0.0;
            restartPanTimer();
        }
        WatchUi.requestUpdate();
    }

    function exitPanMode() as Void {
        _panMode = false;
        _panOffsetX = 0.0;
        _panOffsetY = 0.0;
        stopPanTimer();
    }

    private function restartPanTimer() as Void {
        stopPanTimer();
        _panTimer = new Timer.Timer();
        (_panTimer as Timer.Timer).start(method(:onPanTimeout), 20000, false);
    }

    private function stopPanTimer() as Void {
        if (_panTimer != null) {
            (_panTimer as Timer.Timer).stop();
            _panTimer = null;
        }
    }

    function onPanTimeout() as Void {
        exitPanMode();
        WatchUi.requestUpdate();
    }

    // Pan by a quarter of the visible width per press, in screen
    // direction: in heading-up mode "up" pans toward the heading,
    // not toward north, matching what the user sees.
    function panScreen(screenDx as Number, screenDy as Number) as Void {
        if (!_panMode) {
            return;
        }
        var step = _zoomLevels[_zoomIndex] / 4.0;
        var world = screenPanToWorld(screenDx * step, screenDy * step,
                                     _headingUp ? _mapHeading : 0.0);
        _panOffsetX += world[0];
        _panOffsetY += world[1];
        restartPanTimer();
        WatchUi.requestUpdate();
    }

    function panOffsetMeters() as Array<Float> {
        return [_panOffsetX, _panOffsetY];
    }

    // Normalize an angle in radians to (-pi, pi].
    static function normalizeAngle(angle as Float) as Float {
        var a = angle;
        while (a > Math.PI) {
            a -= 2.0 * Math.PI;
        }
        while (a <= -Math.PI) {
            a += 2.0 * Math.PI;
        }
        return a;
    }

    // Circular smoothing of the map heading: move alpha of the
    // shortest arc from previous to next, so crossing north
    // (359 -> 1 degrees) rotates 2 degrees, not 358.
    static function smoothHeading(previous as Float, next as Float,
                                  alpha as Float) as Float {
        return normalizeAngle(previous
                              + normalizeAngle(next - previous) * alpha);
    }

    // smoothHeading with the rotation per update capped at
    // maxStep radians (about 25 degrees), so switching heading
    // source or a compass jump turns the map over a few updates
    // instead of snapping.
    static function smoothHeadingCapped(previous as Float, next as Float,
                                        alpha as Float,
                                        maxStep as Float) as Float {
        var step = normalizeAngle(next - previous) * alpha;
        if (step > maxStep) {
            step = maxStep;
        } else if (step < -maxStep) {
            step = -maxStep;
        }
        return normalizeAngle(previous + step);
    }

    // North indicator badge layout: [centerX, centerY, tipX,
    // tipY]. The Instinct 2X display is not a full square: its
    // corners are cut off, so a badge centered at (28, 28) sat
    // on the chamfer and the "N" clipped on the real device
    // (photo, 2026-12-22). Center the 26px badge at (38, 38),
    // inside the safe area, with the "N" in the middle and the
    // arrow tip on the rim pointing toward north on the
    // rotated map.
    static function northIndicatorLayout(mapHeading as Float)
            as Array<Number> {
        var centerX = 38;
        var centerY = 38;
        var tipX = centerX + (-Math.sin(mapHeading) * 12).toNumber();
        var tipY = centerY + (-Math.cos(mapHeading) * 12).toNumber();
        return [centerX, centerY, tipX, tipY];
    }

    // Bottom label layout: [modeX, labelY, scaleX]. The mode
    // label (N-UP/HDG/PAN) and the zoom scale sit above the
    // cut-off bottom corners: at x=4 only the last letter of
    // "HDG" was visible on the real device. Keep the mode
    // label at x=32 and both labels 30px above the bottom.
    static function bottomLabelLayout(width as Number,
                                      height as Number)
            as Array<Number> {
        return [32, height - 30, width / 2];
    }

    // ETA label layout: [x, y] above the mode label, same left
    // edge inside the safe area. One row above the version
    // label: at height-54 the ETA text ("ETA ~1h44m") ran into
    // the version/commit text in the simulator screenshot.
    static function etaLabelLayout(width as Number,
                                   height as Number)
            as Array<Number> {
        return [32, height - 78];
    }

    // World offset (meters east/north of the view center) to
    // screen offset in meters (right/down), for a map rotated so
    // headingRad points up. Heading 0 is north-up: east is right,
    // north is up (negative screen y).
    static function worldToScreenOffset(dx as Float, dy as Float,
                                        headingRad as Float)
            as Array<Float> {
        var cosH = Math.cos(headingRad);
        var sinH = Math.sin(headingRad);
        return [(dx * cosH - dy * sinH).toFloat(),
                (-(dx * sinH + dy * cosH)).toFloat()];
    }

    // Inverse of worldToScreenOffset: a screen-direction pan
    // (meters right/down) as a world offset (east/north).
    static function screenPanToWorld(screenDx as Float, screenDy as Float,
                                     headingRad as Float)
            as Array<Float> {
        var cosH = Math.cos(headingRad);
        var sinH = Math.sin(headingRad);
        return [(screenDx * cosH - screenDy * sinH).toFloat(),
                (-screenDx * sinH - screenDy * cosH).toFloat()];
    }


    // Stacking order of a layer kind (issue #112), bottom
    // first; mirrors LayerKind.drawOrder on the phone.
    static function layerDrawOrder(kind as Number) as Number {
        if (kind == 1) { return 0; }        // contours
        if (kind == 2) { return 1; }        // forest/water outline
        if (kind == 3) { return 2; }        // waterways
        if (kind == 0) { return 3; }        // roads/trails
        if (kind >= 7) { return 5; }        // point markers
        return 4;                           // railway/lift/cliff
    }

    // [penWidth, dashOnPx, dashOffPx] per layer kind; dash 0
    // means solid. Styles differ so layers read on the 176px
    // monochrome screen without colour.
    static function layerStyle(kind as Number) as Array<Number> {
        if (kind == 1) { return [1, 2, 3]; }  // contour: dotted
        if (kind == 2) { return [1, 4, 3]; }  // outline: short dash
        if (kind == 3) { return [1, 6, 3]; }  // waterway: dash
        if (kind == 4) { return [2, 0, 0]; }  // railway: thick solid
        if (kind == 5) { return [1, 8, 4]; }  // lift: long dash
        return [1, 0, 0];                     // road/cliff: solid
    }

    // One segment in the layer's dash pattern (screen pixels).
    static function drawStyledSegment(dc as Graphics.Dc,
                                      x1 as Number, y1 as Number,
                                      x2 as Number, y2 as Number,
                                      dashOn as Number,
                                      dashOff as Number) as Void {
        if (dashOn <= 0) {
            dc.drawLine(x1, y1, x2, y2);
            return;
        }
        var dx = (x2 - x1).toFloat();
        var dy = (y2 - y1).toFloat();
        var length = Math.sqrt(dx * dx + dy * dy);
        if (length < 1.0) {
            dc.drawPoint(x1, y1);
            return;
        }
        var step = (dashOn + dashOff).toFloat();
        var at = 0.0;
        while (at < length) {
            var end = at + dashOn;
            if (end > length) { end = length; }
            dc.drawLine(
                (x1 + dx * at / length).toNumber(),
                (y1 + dy * at / length).toNumber(),
                (x1 + dx * end / length).toNumber(),
                (y1 + dy * end / length).toNumber());
            at += step;
        }
    }

    // Point markers by shape: peak triangle, hut square,
    // drinking water filled dot in a ring.
    static function drawLayerMarker(dc as Graphics.Dc,
                                    kind as Number,
                                    x as Number, y as Number) as Void {
        dc.setPenWidth(1);
        if (kind == 7) {
            dc.drawLine(x, y - 5, x - 5, y + 4);
            dc.drawLine(x - 5, y + 4, x + 5, y + 4);
            dc.drawLine(x + 5, y + 4, x, y - 5);
        } else if (kind == 8) {
            dc.drawRectangle(x - 4, y - 4, 8, 8);
        } else {
            dc.drawCircle(x, y, 4);
            dc.fillCircle(x, y, 2);
        }
    }

    function onUpdate(dc as Graphics.Dc) as Void {
        if (_persistPending) {
            persistRouteNow();
        }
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
        var hasGps = _lastGpsMeters != null;
        if (hasGps) {
            var gps = _lastGpsMeters as Array<Float>;
            gpsX = gps[0];
            gpsY = gps[1];
            var dxMeters = gpsX - _data.centerX;
            var dyMeters = gpsY - _data.centerY;
            var distanceMeters = Math.sqrt(dxMeters * dxMeters
                                           + dyMeters * dyMeters);
            if (!_data.hasRoute()
                    || distanceMeters <= _zoomLevels[_zoomIndex] * 2.0
                        + _data.radiusMeters) {
                // Surrounding map stays centered on the current
                // position even outside the fetched area; the
                // OUT OF MAP marker says the roads no longer
                // cover here instead of silently re-centering
                // on the stale map (issue #107).
                centerX = gpsX;
                centerY = gpsY;
            }
        }

        if (_panMode) {
            centerX += _panOffsetX;
            centerY += _panOffsetY;
        }
        // One rotation for roads, route, flags and the position
        // marker (issues #22, #28): heading-up rotates by the
        // smoothed heading (GPS while moving, compass while
        // standing still), north-up is heading 0, and pan only
        // shifts the center above. The subdisplay is drawn
        // unrotated at the end.
        var mapHeading = _headingUp ? _mapHeading : 0.0;
        var cosH = Math.cos(mapHeading);
        var sinH = Math.sin(mapHeading);

        // Map layers under the route (issue #112), drawn bottom
        // first: contours, forest/water outlines, waterways,
        // roads/trails, railway/lifts/cliffs, point markers;
        // the route line and current position go on top below.
        // Kinds are told apart by line style, not colour:
        // contours dotted, outlines/waterways/lifts dashed with
        // different dash lengths, roads solid 1px, railway
        // solid 2px, markers by shape. Segments entirely off
        // screen are skipped to save drawing time.
        var stream = _data.stream;
        var lineOffsets = new Array<Number>[_data.roadCount];
        var offsetCursor = _data.roadsOffset;
        for (var r = 0; r < _data.roadCount; r += 1) {
            lineOffsets[r] = offsetCursor;
            offsetCursor += _data.roadLength(r) * 2;
        }
        for (var order = 0; order <= 5; order += 1) {
            for (var r = 0; r < _data.roadCount; r += 1) {
                var kind = _data.roadKind(r);
                if (layerDrawOrder(kind) != order) {
                    continue;
                }
                var length = _data.roadLength(r);
                var roadOffset = lineOffsets[r];
                if (kind >= 7) {
                    var mdx = stream[roadOffset] - centerX;
                    var mdy = stream[roadOffset + 1] - centerY;
                    var mx = halfWidth
                        + ((mdx * cosH - mdy * sinH)
                           / metersPerPixel).toNumber();
                    var my = halfHeight
                        - ((mdx * sinH + mdy * cosH)
                           / metersPerPixel).toNumber();
                    if (mx >= 0 && mx < width && my >= 0
                            && my < height) {
                        drawLayerMarker(dc, kind, mx, my);
                    }
                    continue;
                }
                var style = layerStyle(kind);
                dc.setPenWidth(style[0]);
                var prevDx = stream[roadOffset] - centerX;
                var prevDy = stream[roadOffset + 1] - centerY;
                var prevX = halfWidth
                    + ((prevDx * cosH - prevDy * sinH)
                       / metersPerPixel).toNumber();
                var prevY = halfHeight
                    - ((prevDx * sinH + prevDy * cosH)
                       / metersPerPixel).toNumber();
                for (var k = 1; k < length; k += 1) {
                    var pointOffset = roadOffset + k * 2;
                    var dx = stream[pointOffset] - centerX;
                    var dy = stream[pointOffset + 1] - centerY;
                    var x = halfWidth
                        + ((dx * cosH - dy * sinH)
                           / metersPerPixel).toNumber();
                    var y = halfHeight
                        - ((dx * sinH + dy * cosH)
                           / metersPerPixel).toNumber();
                    var offScreen = (prevX < 0 && x < 0)
                        || (prevX >= width && x >= width)
                        || (prevY < 0 && y < 0)
                        || (prevY >= height && y >= height);
                    // At wide zooms many segments collapse onto
                    // a single pixel; drawing them is wasted
                    // work, and skipping keeps the last drawn
                    // point as the segment start.
                    if (!offScreen && (x != prevX || y != prevY)) {
                        drawStyledSegment(dc, prevX, prevY, x, y,
                                          style[1], style[2]);
                        prevX = x;
                        prevY = y;
                    } else if (offScreen) {
                        prevX = x;
                        prevY = y;
                    }
                }
            }
        }
        dc.setPenWidth(1);

        // Route line and flags, only when a route is loaded;
        // a surrounding map has no route line (issue #107).
        if (_data.hasRoute()) {
        dc.setPenWidth(3);
        var routePrevDx = _data.routeX(0) - centerX;
        var routePrevDy = _data.routeY(0) - centerY;
        var routePrevX = halfWidth
            + ((routePrevDx * cosH - routePrevDy * sinH)
               / metersPerPixel).toNumber();
        var routePrevY = halfHeight
            - ((routePrevDx * sinH + routePrevDy * cosH)
               / metersPerPixel).toNumber();
        for (var i = 1; i < _data.routePointCount; i += 1) {
            var rdx = _data.routeX(i) - centerX;
            var rdy = _data.routeY(i) - centerY;
            var x = halfWidth
                + ((rdx * cosH - rdy * sinH) / metersPerPixel).toNumber();
            var y = halfHeight
                - ((rdx * sinH + rdy * cosH) / metersPerPixel).toNumber();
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

        // Start and goal flags, drawn after the route line so
        // they are not buried under it (issue #19 feedback). The
        // start flag is hollow and the goal flag filled, so the
        // two ends are distinguishable on the monochrome screen.
        // The goal is drawn last so it wins if a loop route puts
        // both flags on the same spot.
        var startOffset = worldToScreenOffset(_data.routeX(0) - centerX,
                                              _data.routeY(0) - centerY,
                                              mapHeading);
        drawRouteFlag(dc,
                      halfWidth + (startOffset[0] / metersPerPixel).toNumber(),
                      halfHeight + (startOffset[1] / metersPerPixel).toNumber(),
                      false, width);
        var destIndex = _data.routePointCount - 1;
        var destOffset = worldToScreenOffset(_data.routeX(destIndex) - centerX,
                                             _data.routeY(destIndex) - centerY,
                                             mapHeading);
        drawRouteFlag(dc,
                      halfWidth + (destOffset[0] / metersPerPixel).toNumber(),
                      halfHeight + (destOffset[1] / metersPerPixel).toNumber(),
                      true, width);
        }

        // Current position + heading arrow, drawn only when it falls
        // inside the visible area (it is off screen when the view is
        // centered on a far-away route).
        if (hasGps) {
            var posOffset = worldToScreenOffset(gpsX - centerX, gpsY - centerY,
                                                mapHeading);
            var posX = halfWidth + (posOffset[0] / metersPerPixel).toNumber();
            var posY = halfHeight + (posOffset[1] / metersPerPixel).toNumber();
            if (posX >= 0 && posX < width && posY >= 0 && posY < height) {
                dc.fillCircle(posX, posY, 4);
                if (_heading != null) {
                    // Arrow direction relative to the rotated map:
                    // in heading-up mode it points up by construction.
                    var h = (_heading as Float) - mapHeading;
                    var tipX = posX + (Math.sin(h) * 14).toNumber();
                    var tipY = posY - (Math.cos(h) * 14).toNumber();
                    dc.setPenWidth(2);
                    dc.drawLine(posX, posY, tipX, tipY);
                    dc.setPenWidth(1);
                }
            }
        } else if (_hasData) {
            dc.drawText(width / 2, 8, Graphics.FONT_XTINY, "GPS...", Graphics.TEXT_JUSTIFY_CENTER);
        }

        if (!_hasData) {
            dc.drawText(width / 2, halfHeight - 24, Graphics.FONT_SMALL,
                        "NO ROUTE", Graphics.TEXT_JUSTIFY_CENTER);
            dc.drawText(width / 2, halfHeight + 4, Graphics.FONT_XTINY,
                        "Send route or map", Graphics.TEXT_JUSTIFY_CENTER);
            dc.drawText(width / 2, halfHeight + 28, Graphics.FONT_XTINY,
                        "from phone", Graphics.TEXT_JUSTIFY_CENTER);
        } else if (!_data.hasRoute()) {
            var gpsDistance = null;
            if (hasGps) {
                gpsDistance = Math.sqrt(gpsX * gpsX + gpsY * gpsY)
                    .toFloat();
            }
            var status = mapStatus(
                true, false, gpsDistance, _data.mapRadiusMeters(),
                System.getTimer() - _dataReceivedAtMs);
            if (status == 1 || status == 2) {
                dc.drawText(width / 2, 8, Graphics.FONT_XTINY,
                            status == 1 ? "OUT OF MAP" : "OLD MAP",
                            Graphics.TEXT_JUSTIFY_CENTER);
            }
        }
        if (_hasData && _data.roadCount > 0) {
            // OSM attribution for the map linework (issues #71,
            // #112; full attribution text lives on the phone).
            dc.drawText(8, height - 52, Graphics.FONT_XTINY, "(c)OSM",
                        Graphics.TEXT_JUSTIFY_LEFT);
        }

        // Zoom scale and mode labels, inside the safe area
        // above the cut-off bottom corners.
        var bottom = bottomLabelLayout(width, height);
        var label = zoomLabel(_zoomLevels[_zoomIndex]);
        dc.drawText(bottom[2], bottom[1], Graphics.FONT_XTINY, label, Graphics.TEXT_JUSTIFY_CENTER);

        // Version/commit, bottom right above the zoom label, so a
        // real-device check can confirm phone and watch builds match
        // (issue #67). BuildInfo is updated by the build procedure.
        dc.drawText(width - 24, bottom[1] - 24, Graphics.FONT_XTINY,
                    BuildInfo.VERSION + " " + BuildInfo.COMMIT,
                    Graphics.TEXT_JUSTIFY_RIGHT);

        // Mode label, bottom left: PAN while panning, HDG in
        // heading-up, N-UP in north-up.
        dc.drawText(bottom[0], bottom[1], Graphics.FONT_XTINY,
                    _panMode ? "PAN" : (_headingUp ? "HDG" : "N-UP"),
                    Graphics.TEXT_JUSTIFY_LEFT);

        // Remaining time on the map (issue #108): next turn and
        // remaining distance live in the subdisplay, and the ETA
        // sits above the mode label so all three are visible
        // without leaving the map. The 62px subdisplay has no
        // room for a third row at readable size (its two rows
        // already fill the circle), so the ETA goes here
        // instead of shrinking the subdisplay text. Hidden
        // before the first fix and while paused or off route
        // (no meaningful ETA then; the data screen page shows
        // "--"), which also keeps it clear of the off-route
        // banner. This is remaining time, not elapsed time, so
        // the no-REC/elapsed-on-map rule (issue #102) stands.
        var eta = etaSeconds();
        if (eta != null) {
            var etaLayout = etaLabelLayout(width, height);
            var etaLabel = "ETA " + EtaEstimator.formatEta(eta);
            // White backing so route/road lines do not strike
            // through the text.
            var etaWidth = dc.getTextWidthInPixels(
                etaLabel, Graphics.FONT_XTINY);
            dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_WHITE);
            dc.fillRectangle(etaLayout[0] - 2, etaLayout[1],
                             etaWidth + 4, 23);
            dc.setColor(Graphics.COLOR_BLACK,
                        Graphics.COLOR_TRANSPARENT);
            dc.drawText(etaLayout[0], etaLayout[1],
                        Graphics.FONT_XTINY, etaLabel,
                        Graphics.TEXT_JUSTIFY_LEFT);
        }

        if (_headingUp) {
            // North indicator badge, top left (the subdisplay
            // owns the top right): a white circle with "N" in
            // the middle and an arrow on the rim pointing toward
            // north on the rotated map, so orientation is never
            // lost and nothing clips at the screen edge.
            var layout = northIndicatorLayout(mapHeading);
            var badgeX = layout[0];
            var badgeY = layout[1];
            var tipX = layout[2];
            var tipY = layout[3];
            dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_WHITE);
            dc.fillCircle(badgeX, badgeY, 13);
            dc.setColor(Graphics.COLOR_BLACK, Graphics.COLOR_TRANSPARENT);
            dc.drawCircle(badgeX, badgeY, 13);
            // Arrow from just outside the "N" to the rim, with a
            // small filled head at the tip.
            var dirX = -sinH;
            var dirY = -cosH;
            dc.setPenWidth(2);
            dc.drawLine(badgeX + (dirX * 7).toNumber(),
                        badgeY + (dirY * 7).toNumber(), tipX, tipY);
            dc.setPenWidth(1);
            dc.fillPolygon([
                [tipX, tipY],
                [tipX + (-dirX * 5 - dirY * 3).toNumber(),
                 tipY + (-dirY * 5 + dirX * 3).toNumber()],
                [tipX + (-dirX * 5 + dirY * 3).toNumber(),
                 tipY + (-dirY * 5 - dirX * 3).toNumber()]
            ]);
            dc.drawText(badgeX, badgeY, Graphics.FONT_XTINY, "N",
                        Graphics.TEXT_JUSTIFY_CENTER
                        | Graphics.TEXT_JUSTIFY_VCENTER);
        }

        if (_panMode) {
            // Center cross marking what the pan is centered on;
            // the position marker may be off screen.
            dc.drawLine(halfWidth - 8, halfHeight, halfWidth + 8, halfHeight);
            dc.drawLine(halfWidth, halfHeight - 8, halfWidth, halfHeight + 8);
        }

        if (_data.hasRoute()
                && (_offRoute.isOffRoute()
                    || _reroutePolicy.isInFlight())) {
            drawOffRouteBanner(dc, width, height);
        }
        drawRouteStatusBanner(dc, width, height);

        // No REC / PAUSE / elapsed indicator on the map
        // (issue #102): it gets in the way while navigating.
        // Elapsed time and the paused state live on the
        // activity data screen and in the menu title.
        drawSubdisplay(dc);
        if (isOverlayOpen()) {
            drawOverlay(dc, width, height);
        }
        if (_coursePromptShown) {
            drawCoursePrompt(dc, width, height);
            return;
        }
        // Enter hint (issue #96) over the overlay / pan map /
        // ready-course map (prompt dismissed).
        // Enter hint only where Enter is the next step
        // (overlay select, pan, Press Start), never on the
        // plain map.
        if (isOverlayOpen() || _panMode || _courseReady) {
            drawEnterHintIcon(dc);
        }
    }

    // Off-route banner layout: [x, y, width, height], centered
    // below the map center and above the version label and
    // bottom labels (simulator screenshot: at height-58 the
    // banner covered the version/commit text), clear of the
    // subdisplay and the north badge.
    static function offRouteBannerLayout(width as Number,
                                         height as Number)
            as Array<Number> {
        return [(width - 104) / 2, height - 80, 104, 22];
    }

    // Inverted banner while off route (issue #109), drawn over
    // the map so it is visible at any zoom; it disappears as
    // soon as the position is back within the return threshold.
    private function drawOffRouteBanner(dc as Graphics.Dc,
                                        width as Number,
                                        height as Number) as Void {
        var layout = offRouteBannerLayout(width, height);
        dc.setColor(Graphics.COLOR_BLACK, Graphics.COLOR_BLACK);
        dc.fillRectangle(layout[0], layout[1], layout[2], layout[3]);
        dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_TRANSPARENT);
        dc.drawText(width / 2, layout[1] + layout[3] / 2,
                    Graphics.FONT_XTINY,
                    _reroutePolicy.isInFlight()
                        ? "REROUTING" : "OFF ROUTE",
                    Graphics.TEXT_JUSTIFY_CENTER
                    | Graphics.TEXT_JUSTIFY_VCENTER);
        dc.setColor(Graphics.COLOR_BLACK, Graphics.COLOR_TRANSPARENT);
    }

    // Route status banner (issues #70, #64), top center
    // below the GPS/OLD MAP line and clear of the north
    // badge; drawn before the subdisplay, which covers any
    // overlap at its rim. This is route state, not recording
    // state, so the no-REC-on-map rule (ADR-0004) stands:
    // OLD ROUTE marks a route past the freshness window
    // (restored or queued too long; recording only starts
    // manually from the menu), NOT SAVED marks a failed
    // persist, NOT RESTORED a recording snapshot that could
    // not be adopted. Failures outrank staleness.
    private function drawRouteStatusBanner(dc as Graphics.Dc,
                                           width as Number,
                                           height as Number)
            as Void {
        var text = null;
        if (_recordingRecoverFailed
                || _recorder.lastPersistFailed()) {
            text = "NOT RESTORED";
        } else if (_routePersistFailed) {
            text = "NOT SAVED";
        } else if (_staleRoute && _data.hasRoute()) {
            text = "OLD ROUTE";
        }
        if (text == null) {
            return;
        }
        var layout = [(width - 104) / 2, 26, 104, 22];
        dc.setColor(Graphics.COLOR_BLACK, Graphics.COLOR_BLACK);
        dc.fillRectangle(layout[0], layout[1], layout[2],
                         layout[3]);
        dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_TRANSPARENT);
        dc.drawText(width / 2, layout[1] + layout[3] / 2,
                    Graphics.FONT_XTINY, text as String,
                    Graphics.TEXT_JUSTIFY_CENTER
                    | Graphics.TEXT_JUSTIFY_VCENTER);
        dc.setColor(Graphics.COLOR_BLACK, Graphics.COLOR_TRANSPARENT);
    }

    // Recording menu / finish confirmation overlay
    // (issue #23).
    // Up/Down move, Enter selects, Back closes/cancels (see
    // RouteDelegate). Drawn last so it covers the map and part
    // of the subdisplay while open.
    private function drawOverlay(dc as Graphics.Dc, width as Number,
                                 height as Number) as Void {
        var layout = overlayLayout(width, height);
        var boxX = layout[0];
        var boxY = layout[1];
        var boxWidth = layout[2];
        var boxHeight = layout[3];
        dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_WHITE);
        dc.fillRectangle(boxX, boxY, boxWidth, boxHeight);
        dc.setColor(Graphics.COLOR_BLACK, Graphics.COLOR_TRANSPARENT);
        dc.setPenWidth(2);
        dc.drawRectangle(boxX, boxY, boxWidth, boxHeight);
        dc.setPenWidth(1);

        var confirming = _recorder.isConfirming();
        var elapsed = ActivityRecorder.formatElapsed(
            _recorder.elapsedMs());
        var title = confirming
            ? (_recorder.lastFinishFailed()
                ? "Save failed"
                : "Finish? " + elapsed)
            : (_recorder.isActive()
                ? (_recorder.isRecording()
                    ? ActivityRecorder.labelForCode(
                        _recorder.code()) + " "
                    : "PAUSED ")
                    + elapsed
                : (_staleRoute && _data.hasRoute()
                    ? "OLD ROUTE"
                    : (_reversed ? "Reversed" : "Route")));
        // Title centered left of the subwindow, which would
        // otherwise cover its right end ("Walk 0:15").
        dc.drawText(width / 2 - 12, layout[4], Graphics.FONT_XTINY,
                    title,
                    Graphics.TEXT_JUSTIFY_CENTER);

        var items = confirming
            ? (_recorder.lastFinishFailed()
                ? confirmItemsAfterFailure()
                : confirmItems())
            : menuItemsWithPending(_recorder.state(),
                                   pendingActivityCode());
        var selected = confirming ? _confirmIndex : _menuIndex;
        for (var i = 0; i < items.size(); i += 1) {
            var itemY = layout[5] + i * layout[6];
            if (i == selected) {
                dc.setColor(Graphics.COLOR_BLACK, Graphics.COLOR_BLACK);
                dc.fillRectangle(boxX + 4, itemY, boxWidth - 8,
                                 layout[6]);
                dc.setColor(Graphics.COLOR_WHITE,
                            Graphics.COLOR_TRANSPARENT);
            } else {
                dc.setColor(Graphics.COLOR_BLACK,
                            Graphics.COLOR_TRANSPARENT);
            }
            dc.drawText(width / 2, itemY, Graphics.FONT_XTINY,
                        items[i], Graphics.TEXT_JUSTIFY_CENTER);
        }
        dc.setColor(Graphics.COLOR_BLACK, Graphics.COLOR_TRANSPARENT);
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

        if (!_data.hasRoute()) {
            // Surrounding map / no data (issue #107): no turn
            // arrow, no remaining distance. MAP over the map
            // age in minutes, OUT when the position has left
            // the fetched area, -- before the first payload.
            dc.drawText(centerX, centerY - 18, Graphics.FONT_TINY,
                        "MAP", Graphics.TEXT_JUSTIFY_CENTER);
            dc.drawLine(centerX - 18, centerY + 4,
                        centerX + 18, centerY + 4);
            var mapText = "--";
            if (_hasData) {
                var gpsDistance = null;
                if (_lastGpsMeters != null) {
                    var gps = _lastGpsMeters as Array<Float>;
                    gpsDistance = Math.sqrt(
                        gps[0] * gps[0] + gps[1] * gps[1]).toFloat();
                }
                var status = mapStatus(
                    true, false, gpsDistance,
                    _data.mapRadiusMeters(),
                    System.getTimer() - _dataReceivedAtMs);
                if (status == 1) {
                    mapText = "OUT";
                } else {
                    var ageMinutes = (System.getTimer()
                        - _dataReceivedAtMs) / 60000;
                    mapText = ageMinutes.toString() + "m";
                }
            }
            dc.drawText(centerX, centerY + 4, Graphics.FONT_XTINY,
                        mapText, Graphics.TEXT_JUSTIFY_CENTER);
            return;
        }

        var nextTurnText = "--";
        var remainingText = "--";
        var nextDirection = 0;
        if (_lastGpsMeters != null) {
            var gps = _lastGpsMeters as Array<Float>;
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
        // Center the flag and the remaining distance as one unit
        // using the measured text width (40px for "990m", 45px
        // for "9.8km" in FONT_XTINY, measured in the simulator).
        // The previous fixed flag position sat at the circle
        // edge and was partly hidden on the real device.
        var remainingWidth = dc.getTextWidthInPixels(
            remainingText, Graphics.FONT_XTINY);
        var layout = subdisplayRemainingLayout(centerX, remainingWidth);
        drawFlagIcon(dc, layout[0], centerY + 5);
        dc.drawText(layout[1], centerY + 4, Graphics.FONT_XTINY,
                    remainingText, Graphics.TEXT_JUSTIFY_LEFT);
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

    // Destination flag for the subdisplay, 5px wide and 10px
    // tall with its top-left at (x, y): a pole with a filled
    // triangular flag. Shrunk so it stays inside the 62px
    // circle next to a 40-45px wide distance value; at 6px
    // wide its pole still touched the circle edge on the
    // real device (photo, 2026-12-22).
    private function drawFlagIcon(dc as Graphics.Dc, x as Number,
                                  y as Number) as Void {
        dc.setPenWidth(2);
        dc.drawLine(x, y, x, y + 10);
        dc.setPenWidth(1);
        dc.fillPolygon([[x, y], [x + 5, y + 2], [x, y + 5]]);
    }

    // Layout of the subdisplay lower row: [flagX, textX] for a
    // 5px flag, a 2px gap, and a distance value textWidth px
    // wide, centered as a unit on centerX. The flag pole is
    // clamped to centerX - 22: on the real device the pole at
    // centerX - 24 was partly hidden behind the subdisplay
    // rim next to a "690m" value (photo, 2026-12-22), even
    // though the geometric chord of the 62px circle is wider.
    static function subdisplayRemainingLayout(centerX as Number,
                                              textWidth as Number)
            as Array<Number> {
        var flagX = centerX - (5 + 2 + textWidth) / 2;
        if (flagX < centerX - 22) {
            flagX = centerX - 22;
        }
        return [flagX, flagX + 7];
    }

    // Which way a map flag flies: right (1) normally, left (-1)
    // near the right screen edge so the flag is not cut off or
    // hidden under the subdisplay.
    static function flagDirection(x as Number, width as Number) as Number {
        return x > width - 18 ? -1 : 1;
    }

    // Start/goal flag on the map: a 14px pole standing on the
    // route point with a 10px triangular flag at the top. The
    // goal flag is filled; the start flag is hollow (white fill
    // with a black outline, which also knocks out the route
    // line behind it). Fixed pixel size, so it stays visible at
    // every zoom level from 200m to 6400m.
    private function drawRouteFlag(dc as Graphics.Dc, x as Number,
                                   y as Number, filled as Boolean,
                                   width as Number) as Void {
        if (x < -12 || x >= width + 12 || y < -16 || y >= dc.getHeight() + 4) {
            return;
        }
        var direction = flagDirection(x, width);
        var tipX = x + direction * 10;
        var triangle = [[x, y - 14], [tipX, y - 11], [x, y - 7]];
        if (filled) {
            dc.fillPolygon(triangle);
        } else {
            dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_TRANSPARENT);
            dc.fillPolygon(triangle);
            dc.setColor(Graphics.COLOR_BLACK, Graphics.COLOR_TRANSPARENT);
            dc.drawLine(x, y - 14, tipX, y - 11);
            dc.drawLine(tipX, y - 11, x, y - 7);
        }
        dc.setPenWidth(2);
        dc.drawLine(x, y, x, y - 14);
        dc.setPenWidth(1);
        if (filled) {
            dc.fillCircle(x, y, 2);
        } else {
            dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_TRANSPARENT);
            dc.fillCircle(x, y, 3);
            dc.setColor(Graphics.COLOR_BLACK, Graphics.COLOR_TRANSPARENT);
            dc.drawCircle(x, y, 3);
        }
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
