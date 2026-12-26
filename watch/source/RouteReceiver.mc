import Toybox.Lang;

// Reassembles a route payload sent in chunks from the phone
// (protocol version 5, see RoutePayload.kt on the Android side;
// version 4 adds detailed-map layer kinds, issue #112, and
// road-only transfers still arrive as version 3. Version 5,
// issue #65, is a road-underlay follow-up for the route already
// shown: it completes through the same route callback, and the
// view merges it only into the identical route. It never starts
// a recording and never applies or clears the reroute key, so
// the route, its recording and its key survive the follow-up.)
//
// Chunk message:  [version, transferId, chunkIndex, totalChunks,
//                  totalInts, activityCode, ints...]
// Acknowledgement: [version, transferId, chunkIndex,
//                   nextExpectedIndex, complete]
//
// Version 1 chunks (5-int header, no activityCode, 240-int
// chunks) and version 2 chunks (activityCode, 240-int chunks) are
// still accepted, version 1 meaning no recording, so an old phone
// app keeps working with this watch app; acknowledgements echo
// the version received. Version 3 doubles the chunk size to
// CHUNK_INTS ints (issue #47). An older watch app rejects version
// 3 chunks, so the watch must be updated before the phone app.
// activityCode
// is validated against the known ActivityRecorder codes; an
// unknown code (newer phone app) degrades to no recording rather
// than losing the route.
//
// The phone pipelines chunks with pacing and does not wait for
// acknowledgements (Garmin Connect Mobile may never deliver them
// to the phone, issue #24) or for per-chunk delivery callbacks
// (issue #47: ~3.6 s each on a real watch); acknowledgements are
// a bonus signal for confirmation / missing-chunk re-send. This
// receiver therefore buffers out-of-order chunks in the stream
// array and tracks which chunk indexes have arrived; duplicates
// are normal and simply re-acknowledged. An acknowledgement with
// nextExpectedIndex = -1 tells the phone the assembled stream
// failed validation. A transfer may start from any chunk: if chunk
// 0 is lost or delayed, later chunks are buffered and chunk 0 can
// still complete the route when it arrives (issue #61). Replaced
// transfer ids are remembered briefly so a delayed chunk from an
// older share cannot destroy a newer transfer.
//
// A separate key-provisioning message (type 4, issue #119,
// see Rerouter.parseKeyMessage) carries the dedicated
// auto-reroute API key bound to a transfer id. It may arrive
// before, between or after the chunks of its transfer; the
// key is applied only when that transfer completes (or
// immediately when it arrives after completion), and any
// completed transfer without a matching key clears the held
// key, so a stale key never outlives the route it came with.
// The key is handed to the view through the key callback and
// kept in memory only; it is never acknowledged, logged or
// stored here beyond the pending slot.
//
// A sent-time message (type 5, issue #64) works the same
// way: [5, 1, transferId, sentAtEpochSec], exactly four
// ints (chunks are versions 1-4 and always longer, the key
// message is type 4, so neither can be confused with it;
// an older watch rejects type 5 in its version check and
// route reception is unaffected). Bound to a transfer id,
// applied to the route when that transfer completes, or
// forwarded through the sent-time callback when it arrives
// after completion. A transfer completing without one
// leaves sentAtEpochSec 0 (unknown), which the view treats
// as old for the recording auto-start decision.
class RouteReceiver {
    const VERSION = 5;
    const UNDERLAY_VERSION = 5;
    const MIN_VERSION = 1;

    // Payload ints per chunk in protocol version 3 (issue #47).
    const CHUNK_INTS = 480;

    // Payload ints per chunk in protocol versions 1-2.
    const LEGACY_CHUNK_INTS = 240;
    const MAX_TOTAL_INTS = 4800;
    const MAX_TOTAL_CHUNKS = 32;

    private var _ackMethod as Method(ack as Array<Number>) as Void;
    private var _routeMethod as Method(data as RouteData) as Void;
    // Key callback: the provisioned reroute key, or an
    // empty string to clear it (issue #119).
    private var _keyMethod as Method(key as String) as Void;
    // Key waiting for its transfer to complete.
    private var _pendingKeyTransferId as Number = 0;
    private var _pendingKey as String?;
    // Sent time waiting for its transfer to complete, and
    // the callback for one arriving after completion.
    private var _pendingSentAtTransferId as Number = 0;
    private var _pendingSentAtEpochSec as Number = 0;
    private var _sentAtMethod as
        Method(transferId as Number,
               sentAtEpochSec as Number) as Void?;

    private var _transferId as Number = 0;
    private var _totalChunks as Number = 0;
    private var _totalInts as Number = 0;
    // First chunk index not yet received; reported to the phone
    // as nextExpectedIndex in acknowledgements.
    private var _expectedIndex as Number = 0;
    private var _stream as Array<Number>?;
    private var _received as Array<Boolean>?;
    private var _receivedCount as Number = 0;
    private var _chunkInts as Number = CHUNK_INTS;
    private var _activityCode as Number = 0;
    private var _version as Number = VERSION;
    private var _completedTransferId as Number = 0;
    private var _completedTotalChunks as Number = 0;
    private var _completedVersion as Number = VERSION;
    private var _failedTransferId as Number = 0;
    private var _failedVersion as Number = VERSION;
    // Bounded tombstones for transfers replaced before completion.
    private var _abandonedTransferIds as Array<Number> = [];

    function initialize(ackMethod as Method(ack as Array<Number>) as Void,
                        routeMethod as Method(data as RouteData) as Void,
                        keyMethod as Method(key as String) as Void) {
        _ackMethod = ackMethod;
        _routeMethod = routeMethod;
        _keyMethod = keyMethod;
    }

    // Optional: sent times arriving after their transfer
    // completed are forwarded here (issue #64). Set by the
    // app; unit tests that do not care leave it unset.
    function setSentAtMethod(
            method as Method(transferId as Number,
                             sentAtEpochSec as Number) as Void)
            as Void {
        _sentAtMethod = method;
    }

    function handleMessage(data as Object?) as Void {
        if (data instanceof Array) {
            handleArrayMessage(data as Array<Number>);
        }
    }

    // Typed entry point for array messages (route chunks and
    // key provisioning). Separate from handleMessage because
    // the Object? signature made the monkeyc type checker
    // run out of heap once key-message tests called it with
    // Array<Number> values.
    function handleArrayMessage(message as Array<Number>)
            as Void {
        // Key-provisioning message (type 4) first: it is
        // shorter than a chunk header and must not fall into
        // the chunk version check below.
        var keyMessage = Rerouter.parseKeyMessage(message);
        if (keyMessage != null) {
            handleKeyMessage(keyMessage.transferId,
                             keyMessage.key);
            return;
        }
        var sentAtMessage = parseSentAtMessage(message);
        if (sentAtMessage != null) {
            var fields = sentAtMessage as Array<Number>;
            handleSentAtMessage(fields[0], fields[1]);
            return;
        }
        if (message.size() < 5) {
            return;
        }
        var header = new Array<Number>[5];
        for (var i = 0; i < 5; i += 1) {
            if (!(message[i] instanceof Number)) {
                return;
            }
            header[i] = (message[i] as Number).toNumber();
        }
        var version = header[0];
        var transferId = header[1];
        var chunkIndex = header[2];
        var totalChunks = header[3];
        var totalInts = header[4];
        var chunkInts = version >= 3 ? CHUNK_INTS : LEGACY_CHUNK_INTS;
        if (version < MIN_VERSION || version > VERSION || transferId <= 0
                || chunkIndex < 0 || totalChunks < 1
                || totalChunks > MAX_TOTAL_CHUNKS
                || chunkIndex >= totalChunks
                || totalInts < 1 || totalInts > MAX_TOTAL_INTS
                || totalChunks != (totalInts + chunkInts - 1) / chunkInts) {
            return;
        }
        // Version 2+ adds activityCode as the 6th header int;
        // version 1 chunks carry the stream right after totalInts.
        var headerInts = version >= 2 ? 6 : 5;
        var activityCode = 0;
        if (version >= 2) {
            if (message.size() < 6
                    || !(message[5] instanceof Number)) {
                return;
            }
            activityCode = (message[5] as Number).toNumber();
            if (!ActivityRecorder.isValidCode(activityCode)) {
                // Newer phone app than this watch app: keep the
                // route, skip the unknown recording type.
                activityCode = 0;
            }
        }

        if (transferId == _completedTransferId) {
            // Duplicate after completion (lost final acknowledgement).
            acknowledge(_completedVersion, transferId, chunkIndex,
                        _completedTotalChunks, 1);
            return;
        }
        if (transferId == _failedTransferId) {
            acknowledge(_failedVersion, transferId, chunkIndex, -1, 0);
            return;
        }
        if (isAbandoned(transferId)) {
            // Delayed chunk from a replaced share: never let it
            // destroy the newer transfer.
            acknowledge(version, transferId, chunkIndex, -1, 0);
            return;
        }

        // Validate the payload before touching receiver state, so a
        // malformed chunk cannot destroy an in-progress transfer.
        var payloadCount = message.size() - headerInts;
        var expectedCount = totalInts - chunkIndex * chunkInts;
        if (expectedCount > chunkInts) {
            expectedCount = chunkInts;
        }
        if (payloadCount != expectedCount) {
            acknowledge(version, transferId, chunkIndex,
                        transferId == _transferId ? _expectedIndex : -1,
                        0);
            return;
        }
        for (var j = 0; j < payloadCount; j += 1) {
            if (!(message[headerInts + j] instanceof Number)) {
                acknowledge(version, transferId, chunkIndex,
                            transferId == _transferId
                                ? _expectedIndex : -1,
                            0);
                return;
            }
        }

        if (transferId != _transferId) {
            // Any chunk may start a transfer (chunk 0 may be lost
            // or delayed); remember the replaced transfer id.
            if (_transferId != 0) {
                rememberAbandoned(_transferId);
            }
            startTransfer(transferId, totalChunks, totalInts, activityCode,
                          chunkInts, version);
        } else if (totalChunks != _totalChunks || totalInts != _totalInts
                || activityCode != _activityCode
                || version != _version) {
            if (chunkIndex != 0) {
                acknowledge(version, transferId, chunkIndex, -1, 0);
                return;
            }
            // Same id but a different shape: treat as a fresh start.
            startTransfer(transferId, totalChunks, totalInts, activityCode,
                          chunkInts, version);
        }

        var received = _received as Array<Boolean>;
        if (received[chunkIndex]) {
            // Duplicate (re-send after a lost acknowledgement):
            // tell the phone where this receiver actually is.
            acknowledge(version, transferId, chunkIndex, _expectedIndex, 0);
            return;
        }

        var stream = _stream as Array<Number>;
        var offset = chunkIndex * _chunkInts;
        for (var j = 0; j < payloadCount; j += 1) {
            stream[offset + j] =
                (message[headerInts + j] as Number).toNumber();
        }
        received[chunkIndex] = true;
        _receivedCount += 1;
        while (_expectedIndex < _totalChunks && received[_expectedIndex]) {
            _expectedIndex += 1;
        }

        if (_receivedCount < _totalChunks) {
            acknowledge(version, transferId, chunkIndex, _expectedIndex, 0);
            return;
        }

        var routeData = RouteData.fromStreamVersioned(stream, _version);
        var receivedActivityCode = _activityCode;
        _stream = null;
        _received = null;
        _receivedCount = 0;
        _transferId = 0;
        _expectedIndex = 0;
        _activityCode = 0;
        if (routeData == null) {
            _failedTransferId = transferId;
            _failedVersion = version;
            acknowledge(version, transferId, chunkIndex, -1, 0);
            return;
        }
        _completedTransferId = transferId;
        _completedTotalChunks = totalChunks;
        _completedVersion = version;
        // A surrounding map (issue #107) never starts a
        // recording, whatever the header carried. Neither does
        // an underlay follow-up (issue #65): recording was
        // decided by the route transfer itself.
        routeData.activityCode = routeData.hasRoute()
                && version != UNDERLAY_VERSION
            ? receivedActivityCode : 0;
        routeData.transferId = transferId;
        routeData.sentAtEpochSec =
            _pendingSentAtTransferId == transferId
                ? _pendingSentAtEpochSec : 0;
        _pendingSentAtTransferId = 0;
        _pendingSentAtEpochSec = 0;
        _routeMethod.invoke(routeData);
        if (version == UNDERLAY_VERSION) {
            // The reroute key stays exactly as the route
            // transfer left it: neither applied nor cleared
            // here, and a key still pending for its route is
            // kept for that route's completion.
            acknowledge(version, transferId, chunkIndex, totalChunks, 1);
            return;
        }
        // Apply the key provisioned for this transfer, or
        // clear any key held from an earlier route when this
        // transfer carried none (issue #119). A surrounding
        // map has no rerouting, so it always clears.
        if (routeData.hasRoute()
                && _pendingKeyTransferId == transferId
                && _pendingKey != null
                && (_pendingKey as String).length() > 0) {
            _keyMethod.invoke(_pendingKey as String);
        } else {
            _keyMethod.invoke("");
        }
        _pendingKeyTransferId = 0;
        _pendingKey = null;
        acknowledge(version, transferId, chunkIndex, totalChunks, 1);
    }

    // Key message for a transfer: stash it until that
    // transfer completes, apply it at once when the transfer
    // already completed, or clear on an explicit clear
    // message (empty key). A key for a superseded transfer
    // simply replaces the pending slot and is dropped when a
    // different transfer completes without a matching key.
    private function handleKeyMessage(transferId as Number,
                                      key as String) as Void {
        if (key.length() == 0) {
            _pendingKeyTransferId = 0;
            _pendingKey = null;
            _keyMethod.invoke("");
            return;
        }
        if (transferId == _completedTransferId) {
            _keyMethod.invoke(key);
            return;
        }
        _pendingKeyTransferId = transferId;
        _pendingKey = key;
    }

    // Sent time for a transfer: stash it until that
    // transfer completes, or forward it at once when the
    // transfer already completed (the view then re-judges
    // freshness and may still auto-start a fresh route).
    // A sent time for a superseded transfer simply replaces
    // the pending slot and is dropped when a different
    // transfer completes without a matching one.
    // Parses a sent-time message into [transferId,
    // sentAtEpochSec], or null. Rejected whole rather than
    // partially trusted: a bogus time must not make a stale
    // route look fresh. Kept in this file (no separate
    // class) for heap size.
    private static function parseSentAtMessage(
            message as Array<Number>) as Array<Number>? {
        if (message.size() != 4) {
            return null;
        }
        for (var i = 0; i < 4; i += 1) {
            if (!(message[i] instanceof Number)) {
                return null;
            }
        }
        if ((message[0] as Number).toNumber() != 5
                || (message[1] as Number).toNumber() != 1
                || (message[2] as Number).toNumber() <= 0
                || (message[3] as Number).toNumber() <= 0) {
            return null;
        }
        return [(message[2] as Number).toNumber(),
                (message[3] as Number).toNumber()];
    }

    private function handleSentAtMessage(
            transferId as Number,
            sentAtEpochSec as Number) as Void {
        if (transferId == _completedTransferId) {
            var method = _sentAtMethod;
            if (method != null) {
                method.invoke(transferId, sentAtEpochSec);
            }
            return;
        }
        _pendingSentAtTransferId = transferId;
        _pendingSentAtEpochSec = sentAtEpochSec;
    }

    private function isAbandoned(transferId as Number) as Boolean {
        for (var i = 0; i < _abandonedTransferIds.size(); i += 1) {
            if (_abandonedTransferIds[i] == transferId) {
                return true;
            }
        }
        return false;
    }

    private function rememberAbandoned(transferId as Number) as Void {
        if (isAbandoned(transferId)) {
            return;
        }
        _abandonedTransferIds.add(transferId);
        while (_abandonedTransferIds.size() > 8) {
            _abandonedTransferIds =
                _abandonedTransferIds.slice(1, null);
        }
    }

    private function startTransfer(transferId as Number, totalChunks as Number,
                                   totalInts as Number,
                                   activityCode as Number,
                                   chunkInts as Number,
                                   version as Number) as Void {
        _transferId = transferId;
        _totalChunks = totalChunks;
        _totalInts = totalInts;
        _activityCode = activityCode;
        _chunkInts = chunkInts;
        _version = version;
        _expectedIndex = 0;
        _stream = new Array<Number>[totalInts];
        _received = new Array<Boolean>[totalChunks];
        for (var i = 0; i < totalChunks; i += 1) {
            (_received as Array<Boolean>)[i] = false;
        }
        _receivedCount = 0;
    }


    private function acknowledge(version as Number, transferId as Number,
                                 chunkIndex as Number,
                                 nextExpectedIndex as Number,
                                 complete as Number) as Void {
        _ackMethod.invoke([version, transferId, chunkIndex,
                           nextExpectedIndex, complete]);
    }
}
