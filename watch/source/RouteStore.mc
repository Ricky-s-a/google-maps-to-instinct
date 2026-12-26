import Toybox.Application;
import Toybox.Lang;
import Toybox.System;
import Toybox.Time;

// Persistent storage for the received route and the recording
// state (issue #70), so closing and reopening the app does not
// lose the route, and a recording that was active when the app
// exited can be adopted again and finished (save/discard)
// instead of being stranded.
//
// The route stream (up to 4800 ints, see RouteReceiver) is too
// large for one Storage value: the SDK documents an 8 KB limit
// per key/value (Core Topics: Persisting Data), so the stream
// is split into 800-int chunks under separate keys. Two slots
// alternate: a save writes the chunks of the inactive slot
// first and flips the meta value last, so an exit or a
// StorageFullException mid-save leaves the previous route
// intact and loadable. The meta value carries the stream
// length, protocol version, activity code, received/sent wall
// times, the reversed flag and a checksum; a load that fails
// any check returns null rather than restoring a corrupt
// route. The reroute API key is never stored here (memory
// only, issue #119).
//
// Restoring a route never auto-starts a recording: a recording
// only comes back through the recording snapshot below, which
// exists only when a session was actually active. A restored
// route whose activity type was never started (or was already
// finished) can be started manually from the route menu.
class StoredRoute {
    var data as RouteData;
    var receivedAtEpochSec as Number;
    var reversed as Boolean;

    function initialize(dataIn as RouteData,
                        receivedAtEpochSecIn as Number,
                        reversedIn as Boolean) {
        data = dataIn;
        receivedAtEpochSec = receivedAtEpochSecIn;
        reversed = reversedIn;
    }
}

// Snapshot of an active FIT recording: enough to adopt the
// session createSession() hands back after a restart and to
// rebuild the elapsed timer from wall-clock times. State is
// ActivityRecorder STATE_RECORDING (1) or STATE_PAUSED (2); a
// finish confirmation open at exit is stored as paused, so the
// user lands back in a resumable/finishable state instead of
// a confirmation for a session they may have forgotten.
class StoredRecording {
    var code as Number;
    var state as Number;
    var startedAtEpochSec as Number;
    var pausedTotalMs as Number;
    var pauseStartedAtEpochSec as Number;

    function initialize(codeIn as Number, stateIn as Number,
                        startedAtEpochSecIn as Number,
                        pausedTotalMsIn as Number,
                        pauseStartedAtEpochSecIn as Number) {
        code = codeIn;
        state = stateIn;
        startedAtEpochSec = startedAtEpochSecIn;
        pausedTotalMs = pausedTotalMsIn;
        pauseStartedAtEpochSec = pauseStartedAtEpochSecIn;
    }
}

class RouteStore {
    // Ints per Storage value. 800 ints stay well under the
    // documented 8 KB per-value limit however the device
    // serializes numbers, and 6 chunks cover the 4800-int
    // receiver cap.
    const CHUNK_INTS = 800;
    const MAX_CHUNKS = 6;

    static function nowEpochSec() as Number {
        return Time.now().value();
    }

    // Corruption checksum over the stream ints. Not a security
    // measure: it only has to catch a torn or mixed-slot write
    // that the length checks cannot. Literals because static
    // functions cannot read the class consts (see RouteData).
    static function checksum(stream as Array<Number>) as Number {
        var sum = 17;
        for (var i = 0; i < stream.size(); i += 1) {
            sum = (sum * 31 + (stream[i] & 65535) + 1) % 1000003;
        }
        return sum;
    }

    static function chunkCountFor(totalInts as Number) as Number {
        return (totalInts + 799) / 800;
    }

    static function splitChunk(stream as Array<Number>,
                               chunkIndex as Number)
            as Array<Number> {
        var from = chunkIndex * 800;
        var to = from + 800;
        if (to > stream.size()) {
            to = stream.size();
        }
        var chunk = new Array<Number>[to - from];
        for (var i = from; i < to; i += 1) {
            chunk[i - from] = stream[i];
        }
        return chunk;
    }

    // Reassembles chunk arrays into one stream, or null when
    // the chunks do not add up to totalInts exactly.
    static function joinChunks(
            chunks as Array<Array<Number> >,
            totalInts as Number) as Array<Number>? {
        if (chunks.size() != RouteStore.chunkCountFor(totalInts)) {
            return null;
        }
        var stream = new Array<Number>[totalInts];
        var offset = 0;
        for (var c = 0; c < chunks.size(); c += 1) {
            var chunk = chunks[c];
            var expected = totalInts - offset;
            if (expected > 800) {
                expected = 800;
            }
            if (chunk.size() != expected) {
                return null;
            }
            for (var i = 0; i < chunk.size(); i += 1) {
                stream[offset + i] = chunk[i];
            }
            offset += chunk.size();
        }
        return offset == totalInts ? stream : null;
    }

    // Meta value layout (format version 1):
    // [1, slot, totalInts, chunkCount, streamVersion,
    //  activityCode, receivedAtEpochSec, reversed (0/1),
    //  sentAtEpochSec, transferId, checksum]
    // sentAt/transferId are 0 until the phone sends them
    // (issue #64); they are stored from the start so the
    // format does not change when they arrive.
    static function encodeMeta(slot as Number,
                               totalInts as Number,
                               streamVersion as Number,
                               activityCode as Number,
                               receivedAtEpochSec as Number,
                               reversed as Boolean,
                               sentAtEpochSec as Number,
                               transferId as Number,
                               streamChecksum as Number)
            as Array<Number> {
        return [1, slot, totalInts,
                RouteStore.chunkCountFor(totalInts),
                streamVersion, activityCode, receivedAtEpochSec,
                reversed ? 1 : 0, sentAtEpochSec, transferId,
                streamChecksum];
    }

    // Validates a stored meta value, returning it as ints or
    // null. Anything unexpected (older/newer format, torn
    // write, hand-corrupted storage) is rejected whole.
    static function decodeMeta(value as Object?)
            as Array<Number>? {
        if (!(value instanceof Array)) {
            return null;
        }
        var array = value as Array;
        if (array.size() != 11) {
            return null;
        }
        var meta = new Array<Number>[11];
        for (var i = 0; i < 11; i += 1) {
            if (!(array[i] instanceof Number)) {
                return null;
            }
            meta[i] = (array[i] as Number).toNumber();
        }
        if (meta[0] != 1
                || (meta[1] != 0 && meta[1] != 1)
                || meta[2] < 6 || meta[2] > 4800
                || meta[3] != RouteStore.chunkCountFor(meta[2])
                || meta[4] < 1 || meta[4] > 4
                || meta[5] < 0 || meta[5] > 7
                || meta[6] < 0
                || (meta[7] != 0 && meta[7] != 1)
                || meta[8] < 0 || meta[9] < 0
                || meta[10] < 0 || meta[10] >= 1000003) {
            return null;
        }
        return meta;
    }

    // Recording snapshot layout (format version 1):
    // [1, code, state, startedAtEpochSec, pausedTotalMs,
    //  pauseStartedAtEpochSec]
    static function encodeRecording(code as Number,
                                    state as Number,
                                    startedAtEpochSec as Number,
                                    pausedTotalMs as Number,
                                    pauseStartedAtEpochSec as Number)
            as Array<Number> {
        return [1, code, state, startedAtEpochSec,
                pausedTotalMs, pauseStartedAtEpochSec];
    }

    static function decodeRecording(value as Object?)
            as StoredRecording? {
        if (!(value instanceof Array)) {
            return null;
        }
        var array = value as Array;
        if (array.size() != 6) {
            return null;
        }
        var fields = new Array<Number>[6];
        for (var i = 0; i < 6; i += 1) {
            if (!(array[i] instanceof Number)) {
                return null;
            }
            fields[i] = (array[i] as Number).toNumber();
        }
        // Only an actually-active session is stored: code is a
        // real activity (1-7) and state recording (1) or
        // paused (2), never idle/confirming.
        if (fields[0] != 1
                || fields[1] < 1 || fields[1] > 7
                || (fields[2] != 1 && fields[2] != 2)
                || fields[3] <= 0 || fields[4] < 0
                || fields[5] < 0) {
            return null;
        }
        return new StoredRecording(fields[1], fields[2],
                                   fields[3], fields[4],
                                   fields[5]);
    }

    private static function chunkKey(slot as Number,
                                     chunkIndex as Number)
            as String {
        return "route" + slot.toString() + "_"
            + chunkIndex.toString();
    }

    // Persists the route (or surrounding map) into the
    // inactive slot and flips the meta last. Returns false on
    // any storage failure; the previously stored route, if
    // any, is still the one loadRoute returns then.
    static function saveRoute(data as RouteData,
                              receivedAtEpochSec as Number,
                              reversed as Boolean) as Boolean {
        try {
            var current = RouteStore.decodeMeta(
                Application.Storage.getValue("routeMeta"));
            var slot = current == null
                ? 0 : 1 - (current as Array<Number>)[1];
            var stream = data.stream;
            var chunkCount = RouteStore.chunkCountFor(
                stream.size());
            for (var c = 0; c < chunkCount; c += 1) {
                Application.Storage.setValue(
                    RouteStore.chunkKey(slot, c),
                    RouteStore.splitChunk(stream, c)
                        as Array<Application.PropertyValueType>);
            }
            Application.Storage.setValue(
                "routeMeta",
                RouteStore.encodeMeta(
                    slot, stream.size(), data.version,
                    data.activityCode, receivedAtEpochSec,
                    reversed, data.sentAtEpochSec,
                    data.transferId,
                    RouteStore.checksum(stream))
                    as Array<Application.PropertyValueType>);
            return true;
        } catch (e) {
            System.println("Route persist failed: " + e);
            return false;
        }
    }

    static function loadRoute() as StoredRoute? {
        try {
            var meta = RouteStore.decodeMeta(
                Application.Storage.getValue("routeMeta"));
            if (meta == null) {
                return null;
            }
            var fields = meta as Array<Number>;
            var chunks = new Array<Array<Number> >[fields[3]];
            for (var c = 0; c < fields[3]; c += 1) {
                var value = Application.Storage.getValue(
                    RouteStore.chunkKey(fields[1], c));
                if (!(value instanceof Array)) {
                    return null;
                }
                var array = value as Array;
                var chunk = new Array<Number>[array.size()];
                for (var i = 0; i < array.size(); i += 1) {
                    if (!(array[i] instanceof Number)) {
                        return null;
                    }
                    chunk[i] = (array[i] as Number).toNumber();
                }
                chunks[c] = chunk;
            }
            var stream = RouteStore.joinChunks(chunks, fields[2]);
            if (stream == null
                    || RouteStore.checksum(
                           stream as Array<Number>) != fields[10]) {
                System.println("Stored route corrupt; ignoring");
                return null;
            }
            var data = RouteData.fromStreamVersioned(
                stream as Array<Number>, fields[4]);
            if (data == null) {
                return null;
            }
            var route = data as RouteData;
            route.activityCode = route.hasRoute() ? fields[5] : 0;
            route.sentAtEpochSec = fields[8];
            route.transferId = fields[9];
            return new StoredRoute(route, fields[6],
                                   fields[7] == 1);
        } catch (e) {
            System.println("Route restore failed: " + e);
            return null;
        }
    }

    static function clearRoute() as Void {
        try {
            Application.Storage.deleteValue("routeMeta");
            for (var slot = 0; slot < 2; slot += 1) {
                for (var c = 0; c < 6; c += 1) {
                    Application.Storage.deleteValue(
                        RouteStore.chunkKey(slot, c));
                }
            }
        } catch (e) {
            System.println("Route clear failed: " + e);
        }
    }

    static function saveRecording(code as Number,
                                  state as Number,
                                  startedAtEpochSec as Number,
                                  pausedTotalMs as Number,
                                  pauseStartedAtEpochSec as Number)
            as Boolean {
        try {
            Application.Storage.setValue(
                "recording",
                RouteStore.encodeRecording(
                    code, state, startedAtEpochSec,
                    pausedTotalMs, pauseStartedAtEpochSec)
                    as Array<Application.PropertyValueType>);
            return true;
        } catch (e) {
            System.println("Recording persist failed: " + e);
            return false;
        }
    }

    static function loadRecording() as StoredRecording? {
        try {
            return RouteStore.decodeRecording(
                Application.Storage.getValue("recording"));
        } catch (e) {
            System.println("Recording restore failed: " + e);
            return null;
        }
    }

    static function clearRecording() as Void {
        try {
            Application.Storage.deleteValue("recording");
        } catch (e) {
            System.println("Recording clear failed: " + e);
        }
    }

    // Test isolation only: production never clears both.
    static function clearAll() as Void {
        RouteStore.clearRoute();
        RouteStore.clearRecording();
    }
}
