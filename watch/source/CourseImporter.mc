import Toybox.Communications;
import Toybox.Lang;
import Toybox.PersistedContent;
import Toybox.System;
import Toybox.Timer;
import Toybox.WatchUi;

// Plan B course import (issue #53): the phone serves a course
// FIT file from a one-shot loopback HTTP server and sends
// ["course", port, token, courseName] over the phone-app
// message channel. This importer downloads the file with
// makeWebRequest (responseType FIT), which stores it as
// PersistedContent, finds the imported course by name, shows
// "Press Start", and hands it to the native activity with
// System.exitTo(course.toIntent()). Recording then belongs to
// the native activity, not this app.
//
// The mechanism follows the gimporter/gexporter precedent
// (Apache-2.0); this is an independent implementation. Whether
// Instinct 2X accepts the FIT download over 127.0.0.1 through
// Garmin Connect Mobile is a real-device check: failures are
// surfaced on screen with the response code so the phone-side
// plan A fallback can be used.
class CourseImporter {
    // States reported to the view as status text.
    const STATE_IDLE = 0;
    const STATE_DOWNLOADING = 1;
    const STATE_READY = 2;
    const STATE_ERROR = 3;

    private var _statusMethod as Method(text as String, ready as Boolean) as Void;
    private var _state as Number = STATE_IDLE;
    private var _courseName as String = "";
    private var _course as PersistedContent.Course?;
    private var _searchTimer as Timer.Timer?;
    private var _searchAttempts as Number = 0;
    private var _triedGpx as Boolean = false;
    private var _port as Number = 0;
    private var _token as String = "";

    function initialize(
            statusMethod as Method(text as String, ready as Boolean) as Void) {
        _statusMethod = statusMethod;
    }

    function state() as Number {
        return _state;
    }

    function isReady() as Boolean {
        return _state == STATE_READY && _course != null;
    }

    // Entry point for the ["course", port, token, name] phone
    // message. Returns false when the message is not a course
    // notification, so the caller can route it to the route
    // receiver instead.
    static function isCourseMessage(data as Object?) as Boolean {
        if (!(data instanceof Array)) {
            return false;
        }
        var message = data as Array;
        return (message.size() >= 4
            && message[0] instanceof String
            && (message[0] as String).equals("course")
            && message[1] instanceof Number
            && message[2] instanceof String
            && message[3] instanceof String) as Boolean;
    }

    function handleMessage(data as Object?) as Boolean {
        if (!isCourseMessage(data)) {
            return false;
        }
        var message = data as Array;
        _port = (message[1] as Number).toNumber();
        _token = message[2] as String;
        _courseName = message[3] as String;
        _course = null;
        _triedGpx = false;
        download(false);
        return true;
    }

    private function download(asGpx as Boolean) as Void {
        _state = STATE_DOWNLOADING;
        _statusMethod.invoke(
            "Downloading course\n" + _courseName + "\n...",
            false);
        var url = "http://127.0.0.1:" + _port + "/" + _token
            + (asGpx ? "/course.gpx" : "/course.fit");
        var options = {
            :method => Communications.HTTP_REQUEST_METHOD_GET,
            :responseType => asGpx
                ? Communications.HTTP_RESPONSE_CONTENT_TYPE_GPX
                : Communications.HTTP_RESPONSE_CONTENT_TYPE_FIT,
        };
        try {
            Communications.makeWebRequest(
                url, null, options, method(:onDownload));
        } catch (e) {
            // Instinct 2X throws synchronously for the GPX
            // response type instead of calling back with an
            // error code (real-device crash, issue #53).
            System.println("Course download threw: " + e);
            if (!asGpx && !_triedGpx) {
                _triedGpx = true;
                download(true);
                return;
            }
            fail("Course download\nfailed.\nUse Garmin Connect\ncourse flow instead.");
        }
    }

    function onDownload(responseCode as Number,
                        data as Lang.Dictionary or Lang.String
                            or PersistedContent.Iterator or Null) as Void {
        System.println("Course download response " + responseCode);
        if (responseCode != 200) {
            if (!_triedGpx) {
                // Some devices accept GPX instead of FIT; try the
                // other format once before giving up.
                _triedGpx = true;
                download(true);
                return;
            }
            fail("Course download\nfailed (" + responseCode
                 + ").\nUse Garmin Connect\ncourse flow instead.");
            return;
        }
        // The file is stored as PersistedContent in the
        // background; it may not be enumerable immediately, so
        // search a few times before declaring failure.
        _searchAttempts = 0;
        searchForCourse();
    }

    private function searchForCourse() as Void {
        var found = null;
        try {
            found = findCourse(_courseName);
        } catch (e) {
            System.println("Course search threw: " + e);
            fail("Course search\nfailed.\nUse Garmin Connect\ncourse flow instead.");
            return;
        }
        if (found != null) {
            _course = found;
            _state = STATE_READY;
            _statusMethod.invoke(
                _courseName + "\nPress Start", true);
            return;
        }
        _searchAttempts += 1;
        if (_searchAttempts >= 15) {
            if (!_triedGpx) {
                _triedGpx = true;
                download(true);
                return;
            }
            fail("Course imported\nbut not found.\n"
                 + "Open a native\nactivity and pick\n"
                 + "the course under\nNavigation.");
            return;
        }
        if (_searchTimer == null) {
            _searchTimer = new Timer.Timer();
        }
        (_searchTimer as Timer.Timer).start(
            method(:onSearchTimer), 1000, false);
    }

    function onSearchTimer() as Void {
        searchForCourse();
    }

    // Finds an imported course by name, checking this app's
    // content first and then all courses. Name matching
    // ignores a trailing _course/.fit/.gpx suffix, as devices
    // may store the file name instead of the course name.
    private function findCourse(
            name as String) as PersistedContent.Course? {
        if (PersistedContent has :getAppCourses) {
            var appCourses = PersistedContent.getAppCourses();
            var course = appCourses.next();
            while (course != null) {
                System.println("Course candidate: " + course.getName());
                if (namesMatch(course.getName(), name)) {
                    return course as PersistedContent.Course;
                }
                course = appCourses.next();
            }
        }
        if (PersistedContent has :getCourses) {
            var courses = PersistedContent.getCourses();
            var course = courses.next();
            while (course != null) {
                System.println("Course candidate: " + course.getName());
                if (namesMatch(course.getName(), name)) {
                    return course as PersistedContent.Course;
                }
                course = courses.next();
            }
        }
        return null;
    }

    static function normalizeName(name as String) as String {
        var result = name;
        var suffixes = ["_course.fit", "_course.gpx",
                        ".fit", ".gpx", "_course"];
        for (var i = 0; i < suffixes.size(); i += 1) {
            var suffix = suffixes[i];
            var tail = result.length() > suffix.length()
                ? result.substring(
                    result.length() - suffix.length(),
                    result.length())
                : null;
            if (tail != null && tail.equals(suffix)) {
                result = result.substring(
                    0, result.length() - suffix.length()) as String;
                break;
            }
        }
        return result;
    }

    static function namesMatch(a as String, b as String) as Boolean {
        var na = normalizeName(a);
        var nb = normalizeName(b);
        if (na.equals(nb)) {
            return true;
        }
        // Devices may truncate the stored course name.
        var shorter = na.length() < nb.length() ? na : nb;
        var longer = na.length() < nb.length() ? nb : na;
        if (shorter.length() < 8) {
            return false;
        }
        var prefix = longer.substring(0, shorter.length());
        return prefix != null && prefix.equals(shorter);
    }

    // Start button while ready: hand the course to the native
    // activity. exitTo shows a confirmation; declining returns
    // to this app with the course still ready.
    function startCourse() as Void {
        var course = _course;
        if (_state != STATE_READY || course == null) {
            return;
        }
        try {
            System.exitTo(course.toIntent());
        } catch (e) {
            fail("Could not start\nthe course.\n"
                 + "Open a native\nactivity and pick\n"
                 + "the course under\nNavigation.");
        }
    }

    private function fail(text as String) as Void {
        _state = STATE_ERROR;
        _statusMethod.invoke(text, false);
    }
}
