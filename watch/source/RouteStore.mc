import Toybox.Application;
import Toybox.Lang;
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
// is split into 100-int chunks under separate keys. Two slots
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
    // Ints per Storage value. 100 ints keep each setValue
    // serialization allocation small: with a 400-int chunk
    // the injected off-route scenario OOM-crashed in
    // saveRoute on the ~94 KB heap (issue #155), because the
    // slice copy plus Storage serialization landed on top of
    // an already-full heap. 48 chunks cover the 4800-int
    // receiver cap and stay well under the documented 8 KB
    // per-value limit.
    const CHUNK_INTS = 100;
    const MAX_CHUNKS = 48;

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
        return (totalInts + 99) / 100;
    }

    static function splitChunk(stream as Array<Number>,
                               chunkIndex as Number)
            as Array<Number> {
        var from = chunkIndex * 100;
        var to = from + 100;
        if (to > stream.size()) {
            to = stream.size();
        }
        return stream.slice(from, to);
    }

    // Reassembles chunk arrays into one stream, or null when
    // the chunks do not add up to totalInts exactly.
    static function joinChunks(
            chunks as Array<Array<Number> >,
            totalInts as Number) as Array<Number>? {
        if (chunks.size() != RouteStore.chunkCountFor(totalInts)) {
            return null;
        }
        var stream = [] as Array<Number>;
        var offset = 0;
        for (var c = 0; c < chunks.size(); c += 1) {
            var chunk = chunks[c];
            var expected = totalInts - offset;
            if (expected > 100) {
                expected = 100;
            }
            if (chunk.size() != expected) {
                return null;
            }
            stream.addAll(chunk);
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
    // Validates a stored meta value, returning it as ints or
    // null. Anything unexpected (older/newer format, torn
    // write, hand-corrupted storage) is rejected whole.
    private static function decodeInts(value as Object?,
                                       size as Number)
            as Array<Number>? {
        if (!(value instanceof Array)) {
            return null;
        }
        var array = value as Array;
        if (array.size() != size) {
            return null;
        }
        var ints = new Array<Number>[size];
        for (var i = 0; i < size; i += 1) {
            if (!(array[i] instanceof Number)) {
                return null;
            }
            ints[i] = (array[i] as Number).toNumber();
        }
        return ints;
    }

    static function decodeMeta(value as Object?)
            as Array<Number>? {
        var meta = RouteStore.decodeInts(value, 11);
        if (meta == null) {
            return null;
        }
        meta = meta as Array<Number>;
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
    static function decodeRecording(value as Object?)
            as StoredRecording? {
        var decoded = RouteStore.decodeInts(value, 6);
        if (decoded == null) {
            return null;
        }
        var fields = decoded as Array<Number>;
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
            var current = Application.Storage.getValue(
                "routeMeta");
            var slot = 0;
            if (current instanceof Array
                    && (current as Array).size() == 11
                    && (current as Array)[1] instanceof Number) {
                var currentSlot =
                    ((current as Array)[1] as Number).toNumber();
                slot = currentSlot == 0 ? 1 : 0;
            }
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
                [1, slot, stream.size(), chunkCount,
                 data.version, data.activityCode,
                 receivedAtEpochSec, reversed ? 1 : 0,
                 data.sentAtEpochSec, data.transferId,
                 RouteStore.checksum(stream)]
                    as Array<Application.PropertyValueType>);
            return true;
        } catch (e) {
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
            // Fill the stream chunk by chunk instead of holding
            // every chunk plus a joined copy: on the ~94 KB
            // heap that duplication is the same OOM risk as
            // saveRoute had (issue #155).
            var stream = new Array<Number>[fields[2]];
            var offset = 0;
            for (var c = 0; c < fields[3]; c += 1) {
                var value = Application.Storage.getValue(
                    RouteStore.chunkKey(fields[1], c));
                if (!(value instanceof Array)) {
                    return null;
                }
                var array = value as Array;
                var expected = fields[2] - offset;
                if (expected > 100) {
                    expected = 100;
                }
                if (array.size() != expected) {
                    return null;
                }
                for (var i = 0; i < array.size(); i += 1) {
                    if (!(array[i] instanceof Number)) {
                        return null;
                    }
                    stream[offset + i] =
                        (array[i] as Number).toNumber();
                }
                offset += array.size();
            }
            if (offset != fields[2]
                    || RouteStore.checksum(stream) != fields[10]) {
                return null;
            }
            var data = RouteData.fromStreamVersioned(
                stream, fields[4]);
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
            return null;
        }
    }

    static function clearRoute() as Void {
        try {
            Application.Storage.deleteValue("routeMeta");
            for (var slot = 0; slot < 2; slot += 1) {
                for (var c = 0; c < 48; c += 1) {
                    Application.Storage.deleteValue(
                        RouteStore.chunkKey(slot, c));
                }
            }
        } catch (e) {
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
                [1, code, state, startedAtEpochSec,
                 pausedTotalMs, pauseStartedAtEpochSec]
                    as Array<Application.PropertyValueType>);
            return true;
        } catch (e) {
            return false;
        }
    }

    static function loadRecording() as StoredRecording? {
        try {
            return RouteStore.decodeRecording(
                Application.Storage.getValue("recording"));
        } catch (e) {
            return null;
        }
    }

    static function clearRecording() as Void {
        try {
            Application.Storage.deleteValue("recording");
        } catch (e) {
        }
    }

    // Test isolation only: production never clears both.
    static function clearAll() as Void {
        RouteStore.clearRoute();
        RouteStore.clearRecording();
    }
}
