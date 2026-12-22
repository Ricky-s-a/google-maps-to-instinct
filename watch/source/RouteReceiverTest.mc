import Toybox.Lang;
import Toybox.Test;

// Run No Evil tests for RouteReceiver / RouteData. Build with
// monkeyc -t and run with monkeydo <prg> instinct2x -t in the
// simulator. Test functions are excluded from normal builds; the
// small collector class below is only used by these tests.

// Collects acknowledgements and received routes for assertions.
class RouteReceiverCollector {
    var acks as Array<Array<Number>> = [];
    var routes as Array<RouteData> = [];

    function onAck(ack as Array<Number>) as Void {
        acks.add(ack);
    }

    function onRoute(data as RouteData) as Void {
        routes.add(data);
    }

    function lastAck() as Array<Number> {
        return acks[acks.size() - 1];
    }
}

function ackEquals(ack as Array<Number>, transferId as Number,
                   chunkIndex as Number, nextExpected as Number,
                   complete as Number) as Boolean {
    return ackEqualsVersion(ack, 1, transferId, chunkIndex,
                            nextExpected, complete);
}

function ackEqualsVersion(ack as Array<Number>, version as Number,
                          transferId as Number,
                          chunkIndex as Number,
                          nextExpected as Number,
                          complete as Number) as Boolean {
    return ack.size() == 5 && ack[0] == version
        && ack[1] == transferId
        && ack[2] == chunkIndex && ack[3] == nextExpected
        && ack[4] == complete;
}

// A stream longer than one chunk: 200 route points, no roads.
// Header 6 ints + 400 coordinate ints = 406 ints, 2 chunks.
function twoChunkStream() as Array<Number> {
    var stream = new Array<Number>[406];
    stream[0] = 200;
    stream[1] = 0;
    stream[2] = 0;
    stream[3] = 1990;
    stream[4] = 35763800;
    stream[5] = 139869800;
    for (var i = 0; i < 200; i += 1) {
        stream[6 + i * 2] = i * 10;
        stream[6 + i * 2 + 1] = i * 5;
    }
    return stream;
}

function chunkOf(stream as Array<Number>, transferId as Number,
                 chunkIndex as Number) as Array<Number> {
    var totalChunks = (stream.size() + 239) / 240;
    var from = chunkIndex * 240;
    var to = from + 240;
    if (to > stream.size()) {
        to = stream.size();
    }
    var chunk = [1, transferId, chunkIndex, totalChunks, stream.size()];
    for (var i = from; i < to; i += 1) {
        chunk.add(stream[i]);
    }
    return chunk;
}

// Protocol version 2 chunk: 6-int header with the activity code
// (issue #23) before the stream ints.
function chunkOfV2(stream as Array<Number>, transferId as Number,
                   chunkIndex as Number, activityCode as Number)
        as Array<Number> {
    var totalChunks = (stream.size() + 239) / 240;
    var from = chunkIndex * 240;
    var to = from + 240;
    if (to > stream.size()) {
        to = stream.size();
    }
    var chunk = [2, transferId, chunkIndex, totalChunks,
                 stream.size(), activityCode];
    for (var i = from; i < to; i += 1) {
        chunk.add(stream[i]);
    }
    return chunk;
}

(:test)
function testSingleChunkRouteReceived(logger as Test.Logger) as Boolean {
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute));
    var stream = RouteData.sample().stream;
    receiver.handleMessage(chunkOf(stream, 42, 0));
    logger.debug("acks=" + collector.acks.size()
                 + " routes=" + collector.routes.size());
    return collector.routes.size() == 1
        && collector.routes[0].routePointCount == 7
        && collector.routes[0].roadCount == 10
        // Version 1 chunk: no activity code, no recording.
        && collector.routes[0].activityCode == 0
        && ackEquals(collector.lastAck(), 42, 0, 1, 1);
}

(:test)
function testTwoChunkRouteWithDuplicate(logger as Test.Logger) as Boolean {
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute));
    var stream = twoChunkStream();
    receiver.handleMessage(chunkOf(stream, 7, 0));
    var firstAckOk = ackEquals(collector.lastAck(), 7, 0, 1, 0);
    // Duplicate first chunk (lost acknowledgement) re-acknowledges.
    receiver.handleMessage(chunkOf(stream, 7, 0));
    var duplicateAckOk = ackEquals(collector.lastAck(), 7, 0, 1, 0);
    receiver.handleMessage(chunkOf(stream, 7, 1));
    var doneOk = ackEquals(collector.lastAck(), 7, 1, 2, 1)
        && collector.routes.size() == 1
        && collector.routes[0].routePointCount == 200
        && collector.routes[0].routeX(199) == 1990;
    // Duplicate after completion re-acknowledges as complete.
    receiver.handleMessage(chunkOf(stream, 7, 1));
    var afterDoneOk = ackEquals(collector.lastAck(), 7, 1, 2, 1)
        && collector.routes.size() == 1;
    return firstAckOk && duplicateAckOk && doneOk && afterDoneOk;
}

(:test)
function testOutOfOrderChunkAsksForExpected(logger as Test.Logger) as Boolean {
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute));
    var stream = twoChunkStream();
    // Second chunk first (e.g. watch restarted mid-transfer):
    // acknowledgement asks the phone to restart from chunk 0.
    receiver.handleMessage(chunkOf(stream, 9, 1));
    var restartOk = ackEquals(collector.lastAck(), 9, 1, 0, 0)
        && collector.routes.size() == 0;
    receiver.handleMessage(chunkOf(stream, 9, 0));
    receiver.handleMessage(chunkOf(stream, 9, 1));
    return restartOk && collector.routes.size() == 1
        && ackEquals(collector.lastAck(), 9, 1, 2, 1);
}

(:test)
function testInvalidStreamRejected(logger as Test.Logger) as Boolean {
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute));
    // Route point count above the cap.
    var stream = [9999, 0, 0, 100, 35763800, 139869800, 0, 0, 10, 10];
    receiver.handleMessage(chunkOf(stream, 11, 0));
    return collector.routes.size() == 0
        && ackEquals(collector.lastAck(), 11, 0, -1, 0);
}

(:test)
function testGarbageMessagesIgnored(logger as Test.Logger) as Boolean {
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute));
    receiver.handleMessage(null);
    receiver.handleMessage("hello");
    receiver.handleMessage([4, 1, 0, 1, 10, 1, 1, 2, 3, 4, 5]);
    receiver.handleMessage([1, 1, 0]);
    return collector.acks.size() == 0 && collector.routes.size() == 0;
}

(:test)
function testNewTransferReplacesUnfinished(logger as Test.Logger) as Boolean {
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute));
    var stream = twoChunkStream();
    receiver.handleMessage(chunkOf(stream, 20, 0));
    // A newer share starts before the old transfer finished.
    var sample = RouteData.sample().stream;
    receiver.handleMessage(chunkOf(sample, 21, 0));
    return collector.routes.size() == 1
        && collector.routes[0].routePointCount == 7
        && ackEquals(collector.lastAck(), 21, 0, 1, 1);
}

(:test)
function testVersion2ChunkCarriesActivityCode(
        logger as Test.Logger) as Boolean {
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute));
    var stream = twoChunkStream();
    // Activity code 4 = hike, present in both chunk headers.
    receiver.handleMessage(chunkOfV2(stream, 31, 0, 4));
    var firstAckOk = ackEqualsVersion(collector.lastAck(), 2, 31,
                                      0, 1, 0);
    receiver.handleMessage(chunkOfV2(stream, 31, 1, 4));
    var doneOk = collector.routes.size() == 1
        && collector.routes[0].activityCode == 4
        && ackEqualsVersion(collector.lastAck(), 2, 31, 1, 2, 1);
    // Duplicate after completion still acknowledges as version 2.
    receiver.handleMessage(chunkOfV2(stream, 31, 1, 4));
    logger.debug("v2 activity code routes="
                 + collector.routes.size());
    return firstAckOk && doneOk
        && ackEqualsVersion(collector.lastAck(), 2, 31, 1, 2, 1)
        && collector.routes.size() == 1;
}

(:test)
function testVersion2UnknownActivityCodeDegradesToNone(
        logger as Test.Logger) as Boolean {
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute));
    // A newer phone app may send codes this watch does not know:
    // keep the route, record nothing.
    var stream = RouteData.sample().stream;
    receiver.handleMessage(chunkOfV2(stream, 32, 0, 99));
    logger.debug("unknown code routes=" + collector.routes.size());
    return collector.routes.size() == 1
        && collector.routes[0].activityCode == 0
        && ackEqualsVersion(collector.lastAck(), 2, 32, 0, 1, 1);
}

(:test)
function testVersion2NoRecordingCode(logger as Test.Logger)
        as Boolean {
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute));
    var stream = RouteData.sample().stream;
    receiver.handleMessage(chunkOfV2(stream, 33, 0, 0));
    return collector.routes.size() == 1
        && collector.routes[0].activityCode == 0
        && ackEqualsVersion(collector.lastAck(), 2, 33, 0, 1, 1);
}

// Protocol version 3 chunk: 480-int chunks (issue #47).
function chunkOfV3(stream as Array<Number>, transferId as Number,
                   chunkIndex as Number, activityCode as Number)
        as Array<Number> {
    var totalChunks = (stream.size() + 479) / 480;
    var from = chunkIndex * 480;
    var to = from + 480;
    if (to > stream.size()) {
        to = stream.size();
    }
    var chunk = [3, transferId, chunkIndex, totalChunks,
                 stream.size(), activityCode];
    for (var i = from; i < to; i += 1) {
        chunk.add(stream[i]);
    }
    return chunk;
}

// 500 route points, no roads: 1006 ints, 3 version-3 chunks.
function threeChunkStreamV3() as Array<Number> {
    var stream = new Array<Number>[1006];
    stream[0] = 500;
    stream[1] = 0;
    stream[2] = 0;
    stream[3] = 4990;
    stream[4] = 35763800;
    stream[5] = 139869800;
    for (var i = 0; i < 500; i += 1) {
        stream[6 + i * 2] = i * 10;
        stream[6 + i * 2 + 1] = i * 5;
    }
    return stream;
}

(:test)
function testVersion3OutOfOrderChunksBuffered(
        logger as Test.Logger) as Boolean {
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute));
    var stream = threeChunkStreamV3();
    // Pipelined delivery (issue #47): chunk 2 arrives before
    // chunk 1 and is buffered, not rejected; the acknowledgement
    // still reports chunk 1 as the first missing index.
    receiver.handleMessage(chunkOfV3(stream, 51, 0, 1));
    var firstAckOk = ackEqualsVersion(collector.lastAck(), 3, 51,
                                      0, 1, 0);
    receiver.handleMessage(chunkOfV3(stream, 51, 2, 1));
    var bufferedAckOk = ackEqualsVersion(collector.lastAck(), 3, 51,
                                         2, 1, 0)
        && collector.routes.size() == 0;
    // Duplicate of the buffered chunk re-acknowledges.
    receiver.handleMessage(chunkOfV3(stream, 51, 2, 1));
    var duplicateAckOk = ackEqualsVersion(collector.lastAck(), 3, 51,
                                          2, 1, 0);
    receiver.handleMessage(chunkOfV3(stream, 51, 1, 1));
    logger.debug("v3 buffered routes=" + collector.routes.size());
    return firstAckOk && bufferedAckOk && duplicateAckOk
        && collector.routes.size() == 1
        && collector.routes[0].routePointCount == 500
        && collector.routes[0].routeX(499) == 4990
        && collector.routes[0].activityCode == 1
        && ackEqualsVersion(collector.lastAck(), 3, 51, 1, 3, 1);
}
