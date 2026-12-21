import Toybox.Lang;

// Reassembles a route payload sent in chunks from the phone
// (protocol version 1, see RoutePayload.kt on the Android side).
//
// Chunk message:  [version, transferId, chunkIndex, totalChunks,
//                  totalInts, ints...]
// Acknowledgement: [version, transferId, chunkIndex,
//                   nextExpectedIndex, complete]
//
// The phone sends chunks strictly in order with pacing and does
// not wait for acknowledgements (Garmin Connect Mobile may never
// deliver them to the phone, issue #24); acknowledgements are a
// bonus signal for confirmation / missing-chunk rewind. Re-sends
// still happen after send failures, so duplicates are normal and
// simply re-acknowledged. An acknowledgement with
// nextExpectedIndex = -1 tells the phone the assembled stream
// failed validation. If the watch app restarted mid-transfer, the
// next chunk arrives out of sequence and the acknowledgement asks
// the phone to restart from chunk 0.
class RouteReceiver {
    const VERSION = 1;
    const CHUNK_INTS = 240;
    const MAX_TOTAL_INTS = 4800;
    const MAX_TOTAL_CHUNKS = 32;

    private var _ackMethod as Method(ack as Array<Number>) as Void;
    private var _routeMethod as Method(data as RouteData) as Void;

    private var _transferId as Number = 0;
    private var _totalChunks as Number = 0;
    private var _totalInts as Number = 0;
    private var _expectedIndex as Number = 0;
    private var _stream as Array<Number>?;
    private var _completedTransferId as Number = 0;
    private var _completedTotalChunks as Number = 0;
    private var _failedTransferId as Number = 0;

    function initialize(ackMethod as Method(ack as Array<Number>) as Void,
                        routeMethod as Method(data as RouteData) as Void) {
        _ackMethod = ackMethod;
        _routeMethod = routeMethod;
    }

    function handleMessage(data as Object?) as Void {
        if (!(data instanceof Array) || data.size() < 5) {
            return;
        }
        var message = data as Array;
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
        if (version != VERSION || transferId <= 0
                || chunkIndex < 0 || totalChunks < 1
                || totalChunks > MAX_TOTAL_CHUNKS
                || chunkIndex >= totalChunks
                || totalInts < 1 || totalInts > MAX_TOTAL_INTS
                || totalChunks != (totalInts + CHUNK_INTS - 1) / CHUNK_INTS) {
            return;
        }

        if (transferId == _completedTransferId) {
            // Duplicate after completion (lost final acknowledgement).
            acknowledge(transferId, chunkIndex, _completedTotalChunks, 1);
            return;
        }
        if (transferId == _failedTransferId) {
            acknowledge(transferId, chunkIndex, -1, 0);
            return;
        }

        if (transferId != _transferId) {
            if (chunkIndex != 0) {
                // Unknown transfer mid-stream: ask for a restart.
                acknowledge(transferId, chunkIndex, 0, 0);
                return;
            }
            startTransfer(transferId, totalChunks, totalInts);
        } else if (totalChunks != _totalChunks || totalInts != _totalInts) {
            if (chunkIndex != 0) {
                acknowledge(transferId, chunkIndex, -1, 0);
                return;
            }
            // Same id but a different shape: treat as a fresh start.
            startTransfer(transferId, totalChunks, totalInts);
        }

        if (chunkIndex != _expectedIndex) {
            // Duplicate or out-of-order chunk: tell the phone where
            // this receiver actually is.
            acknowledge(transferId, chunkIndex, _expectedIndex, 0);
            return;
        }

        var payloadCount = message.size() - 5;
        var expectedCount = totalInts - chunkIndex * CHUNK_INTS;
        if (expectedCount > CHUNK_INTS) {
            expectedCount = CHUNK_INTS;
        }
        if (payloadCount != expectedCount) {
            failTransfer(transferId, chunkIndex);
            return;
        }
        var stream = _stream as Array<Number>;
        var offset = chunkIndex * CHUNK_INTS;
        for (var j = 0; j < payloadCount; j += 1) {
            var value = message[5 + j];
            if (!(value instanceof Number)) {
                failTransfer(transferId, chunkIndex);
                return;
            }
            stream[offset + j] = (value as Number).toNumber();
        }
        _expectedIndex += 1;

        if (_expectedIndex < _totalChunks) {
            acknowledge(transferId, chunkIndex, _expectedIndex, 0);
            return;
        }

        var routeData = RouteData.fromStream(stream);
        _stream = null;
        _transferId = 0;
        _expectedIndex = 0;
        if (routeData == null) {
            _failedTransferId = transferId;
            acknowledge(transferId, chunkIndex, -1, 0);
            return;
        }
        _completedTransferId = transferId;
        _completedTotalChunks = totalChunks;
        _routeMethod.invoke(routeData);
        acknowledge(transferId, chunkIndex, totalChunks, 1);
    }

    private function startTransfer(transferId as Number, totalChunks as Number,
                                   totalInts as Number) as Void {
        _transferId = transferId;
        _totalChunks = totalChunks;
        _totalInts = totalInts;
        _expectedIndex = 0;
        _stream = new Array<Number>[totalInts];
    }

    private function failTransfer(transferId as Number, chunkIndex as Number) as Void {
        _stream = null;
        _transferId = 0;
        _expectedIndex = 0;
        _failedTransferId = transferId;
        acknowledge(transferId, chunkIndex, -1, 0);
    }

    private function acknowledge(transferId as Number, chunkIndex as Number,
                                 nextExpectedIndex as Number,
                                 complete as Number) as Void {
        _ackMethod.invoke([VERSION, transferId, chunkIndex,
                           nextExpectedIndex, complete]);
    }
}
