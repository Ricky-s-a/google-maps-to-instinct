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
    // Reroute key callbacks (issue #119); empty entries are
    // clears. Dummy keys only in tests.
    var keys as Array<String> = [];
    var sentAts as Array<Array<Number>> = [];

    function onAck(ack as Array<Number>) as Void {
        acks.add(ack);
    }

    function onRoute(data as RouteData) as Void {
        routes.add(data);
    }

    function onRerouteKey(key as String) as Void {
        keys.add(key);
    }

    function onSentAt(transferId as Number,
                      sentAtEpochSec as Number) as Void {
        sentAts.add([transferId, sentAtEpochSec]);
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
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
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
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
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
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
    var stream = twoChunkStream();
    // Second chunk first (chunk 0 lost or delayed): it is buffered
    // and the acknowledgement reports chunk 0 as missing. Chunk 0
    // arriving later completes the route without a re-send.
    receiver.handleMessage(chunkOf(stream, 9, 1));
    var bufferedOk = ackEquals(collector.lastAck(), 9, 1, 0, 0)
        && collector.routes.size() == 0;
    receiver.handleMessage(chunkOf(stream, 9, 0));
    return bufferedOk && collector.routes.size() == 1
        && ackEquals(collector.lastAck(), 9, 0, 2, 1);
}

(:test)
function testInvalidStreamRejected(logger as Test.Logger) as Boolean {
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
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
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
    receiver.handleMessage(null);
    receiver.handleMessage("hello");
    // Version 6 does not exist yet (v5 = underlay follow-up,
    // issue #65; sent-time messages are [5, 1, id, epoch]).
    receiver.handleMessage([6, 1, 0, 1, 10, 1, 1, 2, 3, 4, 5]);
    receiver.handleMessage([1, 1, 0]);
    return collector.acks.size() == 0 && collector.routes.size() == 0;
}

(:test)
function testNewTransferReplacesUnfinished(logger as Test.Logger) as Boolean {
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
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
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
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
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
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
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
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
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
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

// Golden fixture (issue #40): the exact chunk ints the Android
// encoder is pinned to by RoutePayloadGoldenTest.kt, embedded via
// the generated PayloadGoldenFixture.mc because Monkey C tests
// cannot read protocol/payload-v3-golden.txt in the simulator.
// 120 route points, 5 roads (40/37/42/35/46 points), 5432 m,
// activity code 3 (trail run), 651 stream ints in 2 chunks.
(:test)
function testPayloadV3GoldenFixtureReassembles(
        logger as Test.Logger) as Boolean {
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
    var chunks = PayloadGoldenFixture.chunks();
    for (var i = 0; i < chunks.size(); i += 1) {
        receiver.handleMessage(chunks[i]);
    }
    var acksOk = collector.acks.size() == 2
        && ackEqualsVersion(collector.acks[0], 3, 40, 0, 1, 0)
        && ackEqualsVersion(collector.acks[1], 3, 40, 1, 2, 1);
    if (collector.routes.size() != 1) {
        logger.debug("golden routes=" + collector.routes.size());
        return false;
    }
    var data = collector.routes[0];
    // Header fields and activity type (3 = trail run).
    var headerOk = data.routePointCount == 120
        && data.roadCount == 5
        && data.roadPointCount == 200
        && data.distanceMeters == 5432
        && data.originLatMicrodegrees == 35763800
        && data.originLonMicrodegrees == 139869800
        && data.activityCode == 3;
    // Road lengths in order.
    var lengthsOk = data.roadLength(0) == 40
        && data.roadLength(1) == 37
        && data.roadLength(2) == 42
        && data.roadLength(3) == 35
        && data.roadLength(4) == 46;
    // Route points: origin, middle and goal, in meters.
    var routeOk = data.routeX(0) == 0 && data.routeY(0) == 0
        && data.routeX(60) == 650 && data.routeY(60) == 668
        && data.routeX(119) == 1291 && data.routeY(119) == 1328;
    // Road points: first road starts south-west of the origin
    // (negative meters), last road ends at the stream tail.
    var firstRoadLast = data.roadsOffset + (40 - 1) * 2;
    var roadsOk = data.stream[data.roadsOffset] == -135
        && data.stream[data.roadsOffset + 1] == -223
        && data.stream[firstRoadLast] == 38
        && data.stream[firstRoadLast + 1] == 298
        && data.stream[data.stream.size() - 2] == 320
        && data.stream[data.stream.size() - 1] == 824;
    logger.debug("golden acks=" + collector.acks.size()
                 + " streamMatch=" + PayloadGoldenFixture.streamMatches(data));
    return acksOk && headerOk && lengthsOk && routeOk && roadsOk
        && PayloadGoldenFixture.streamMatches(data);
}

(:test)
function testPayloadV3GoldenFixtureDuplicateChunks(
        logger as Test.Logger) as Boolean {
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
    var chunks = PayloadGoldenFixture.chunks();
    // Re-sends are normal (issue #24): a duplicated first chunk
    // and a duplicated final chunk must not corrupt or repeat
    // the route.
    receiver.handleMessage(chunks[0]);
    receiver.handleMessage(chunks[0]);
    receiver.handleMessage(chunks[1]);
    receiver.handleMessage(chunks[1]);
    var acksOk = collector.acks.size() == 4
        && ackEqualsVersion(collector.acks[0], 3, 40, 0, 1, 0)
        && ackEqualsVersion(collector.acks[1], 3, 40, 0, 1, 0)
        && ackEqualsVersion(collector.acks[2], 3, 40, 1, 2, 1)
        && ackEqualsVersion(collector.acks[3], 3, 40, 1, 2, 1);
    logger.debug("golden duplicate routes="
                 + collector.routes.size());
    return acksOk && collector.routes.size() == 1
        && collector.routes[0].activityCode == 3
        && collector.routes[0].routePointCount == 120
        && PayloadGoldenFixture.streamMatches(collector.routes[0]);
}


(:test)
function testDelayedOldTransferDoesNotReplaceNew(
        logger as Test.Logger) as Boolean {
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
    var stream = twoChunkStream();
    receiver.handleMessage(chunkOf(stream, 60, 0));
    // A newer share replaces the unfinished old transfer.
    receiver.handleMessage(chunkOf(stream, 61, 1));
    // The old transfer's delayed chunk must not destroy the new one.
    receiver.handleMessage(chunkOf(stream, 60, 1));
    var rejectedOk = ackEquals(collector.lastAck(), 60, 1, -1, 0)
        && collector.routes.size() == 0;
    receiver.handleMessage(chunkOf(stream, 61, 0));
    logger.debug("delayed old routes=" + collector.routes.size());
    return rejectedOk && collector.routes.size() == 1
        && ackEquals(collector.lastAck(), 61, 0, 2, 1);
}

(:test)
function testInvalidChunkDoesNotDestroyTransfer(
        logger as Test.Logger) as Boolean {
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
    var stream = twoChunkStream();
    receiver.handleMessage(chunkOf(stream, 62, 0));
    // Truncated chunk from another transfer: ignored, current
    // transfer survives and can still complete.
    var truncated = chunkOf(stream, 63, 0);
    truncated = truncated.slice(0, truncated.size() - 1);
    receiver.handleMessage(truncated);
    var survivedOk = collector.routes.size() == 0;
    receiver.handleMessage(chunkOf(stream, 62, 1));
    logger.debug("invalid chunk routes=" + collector.routes.size());
    return survivedOk && collector.routes.size() == 1
        && ackEquals(collector.lastAck(), 62, 1, 2, 1);
}

(:test)
function testSurroundingMapReceived(logger as Test.Logger) as Boolean {
    // Route-less stream (issue #107): 0 route points, 2 roads,
    // distance field = 400 m coverage radius. Even with an
    // activity code in the header, no recording may start.
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
    var stream = [0, 2, 4, 400, 35763800, 139869800,
                  2, 2,
                  -100, -100, 100, -100,
                  -100, 100, 100, 100];
    receiver.handleMessage(chunkOfV2(stream, 77, 0, 1));
    logger.debug("map routes=" + collector.routes.size());
    if (collector.routes.size() != 1) {
        return false;
    }
    var data = collector.routes[0];
    return !data.hasRoute()
        && data.mapRadiusMeters() == 400
        && data.roadCount == 2
        && data.activityCode == 0
        && ackEqualsVersion(collector.lastAck(), 2, 77, 0, 1, 1);
}

(:test)
function testEmptySurroundingMapAndInvalidRouteCounts(
        logger as Test.Logger) as Boolean {
    // Empty map (fetch-failure clear) is valid; 1 route point
    // and a truncated stream are not.
    var empty = RouteData.fromStream(
        [0, 0, 0, 400, 35763800, 139869800]);
    var onePoint = RouteData.fromStream(
        [1, 0, 0, 0, 35763800, 139869800, 0, 0]);
    var truncated = RouteData.fromStream([0, 1, 2, 400, 35763800]);
    logger.debug("empty map ok = " + (empty != null));
    return empty != null && !(empty as RouteData).hasRoute()
        && onePoint == null && truncated == null;
}
(:test)
function testReceiverRerouteKeyBeforeRoute(
        logger as Test.Logger) as Boolean {
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
    var stream = RouteData.sample().stream;
    // Key before its route: applied when the route completes,
    // not before.
    receiver.handleArrayMessage(
        rerouteKeyMessage(42, "DUMMY-REROUTE-KEY-0123456789"));
    var beforeRoute = collector.keys.size();
    receiver.handleArrayMessage(chunkOf(stream, 42, 0));
    logger.debug("beforeRoute=" + beforeRoute
                 + " keys=" + collector.keys.size());
    return beforeRoute == 0
        && collector.keys.size() == 1
        && collector.keys[0]
            .equals("DUMMY-REROUTE-KEY-0123456789")
        && collector.routes.size() == 1;
}

(:test)
function testReceiverRerouteKeyClearAndLate(
        logger as Test.Logger) as Boolean {
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
    var stream = RouteData.sample().stream;
    receiver.handleArrayMessage(
        rerouteKeyMessage(42, "DUMMY-REROUTE-KEY-0123456789"));
    receiver.handleArrayMessage(chunkOf(stream, 42, 0));
    // Next route without a key clears the held key (empty
    // string in the collector).
    receiver.handleArrayMessage(chunkOf(stream, 43, 0));
    var cleared = collector.keys.size() == 2
        && collector.keys[1].length() == 0;
    // Key arriving after its route completed applies at once.
    receiver.handleArrayMessage(
        rerouteKeyMessage(43, "DUMMY-REROUTE-KEY-9876543210"));
    logger.debug("cleared=" + cleared
                 + " keys=" + collector.keys.size());
    return cleared && collector.keys.size() == 3
        && collector.keys[2]
            .equals("DUMMY-REROUTE-KEY-9876543210");
}

(:test)
function testReceiverRerouteKeyMismatchClears(
        logger as Test.Logger) as Boolean {
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
    var stream = RouteData.sample().stream;
    // A key bound to a different transfer does not apply to
    // the next route; that route clears instead.
    receiver.handleArrayMessage(
        rerouteKeyMessage(99, "DUMMY-REROUTE-KEY-0123456789"));
    receiver.handleArrayMessage(chunkOf(stream, 44, 0));
    logger.debug("keys=" + collector.keys.size());
    return collector.keys.size() == 1
        && collector.keys[0].length() == 0
        && collector.routes.size() == 1;
}


(:test)
function testLayerTransferV4(logger as Test.Logger) as Boolean {
    // Detailed-map layers (issue #112): version 4 stream with a
    // contour line, a road and a 1-point peak marker.
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
    // 2 route points, 3 lines, 2+2+1 line points.
    var stream = [2, 3, 5, 500, 35763800, 139869800,
                  2, 2, 1,
                  1, 0, 7,
                  0, 0, 300, 400,
                  -100, 50, 100, 50,
                  -100, -50, 100, -50,
                  150, 200];
    var chunk = [4, 112, 0, 1, stream.size(), 0];
    for (var i = 0; i < stream.size(); i += 1) {
        chunk.add(stream[i]);
    }
    receiver.handleMessage(chunk);
    logger.debug("layer routes=" + collector.routes.size());
    if (collector.routes.size() != 1) {
        return false;
    }
    var data = collector.routes[0];
    var reversed = data.reversed();
    return data.hasLayers()
        && data.roadKind(0) == 1
        && data.roadKind(1) == 0
        && data.roadKind(2) == 7
        && data.routeX(1) == 300
        && reversed.roadKind(0) == 1
        && reversed.roadKind(2) == 7
        && ackEqualsVersion(collector.lastAck(), 4, 112, 0, 1, 1);
}

(:test)
function testLayerStreamValidation(logger as Test.Logger) as Boolean {
    // Unknown kind and a 1-point non-marker line are rejected;
    // the same stream without kinds (v3) keeps roadKind 0.
    var badKind = RouteData.fromStreamVersioned(
        [0, 1, 2, 400, 35763800, 139869800, 2, 42, -100, 0, 100, 0], 4);
    var badLength = RouteData.fromStreamVersioned(
        [0, 1, 1, 400, 35763800, 139869800, 1, 1, 0, 0], 4);
    var v3 = RouteData.fromStream(
        [0, 1, 2, 400, 35763800, 139869800, 2, -100, 0, 100, 0]);
    logger.debug("layer validation");
    return badKind == null && badLength == null
        && v3 != null && !(v3 as RouteData).hasLayers()
        && (v3 as RouteData).roadKind(0) == 0;
}

(:test)
function testUnderlayUpdateV5KeepsKey(logger as Test.Logger) as Boolean {
    // Issue #65: route first, then a version 5 underlay
    // follow-up. It completes through the route callback with
    // no recording code, is acknowledged as version 5, and
    // neither applies nor clears the reroute key.
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
    var routeStream = [3, 0, 0, 1000, 35763800, 139869800,
                       0, 0, 100, 0, 200, 50];
    receiver.handleArrayMessage(
        rerouteKeyMessage(42, "DUMMY-REROUTE-KEY-0123456789"));
    var routeChunk = [3, 42, 0, 1, routeStream.size(), 1];
    for (var i = 0; i < routeStream.size(); i += 1) {
        routeChunk.add(routeStream[i]);
    }
    receiver.handleMessage(routeChunk);
    var keysAfterRoute = collector.keys.size();
    // Same route, one road line, kinds present (kind 0).
    var underlayStream = [3, 1, 2, 1000, 35763800, 139869800,
                          2,
                          0,
                          0, 0, 100, 0, 200, 50,
                          0, 10, 200, 60];
    var underlayChunk = [5, 43, 0, 1, underlayStream.size(), 0];
    for (var j = 0; j < underlayStream.size(); j += 1) {
        underlayChunk.add(underlayStream[j]);
    }
    receiver.handleMessage(underlayChunk);
    logger.debug("underlay routes=" + collector.routes.size()
                 + " keys=" + collector.keys.size());
    if (collector.routes.size() != 2) {
        return false;
    }
    var update = collector.routes[1];
    return keysAfterRoute == 1
        // No key callback at all for the follow-up.
        && collector.keys.size() == 1
        && update.version == 5
        && update.activityCode == 0
        && update.roadCount == 1
        && update.roadKind(0) == 0
        && update.sameRouteAs(collector.routes[0])
        && ackEqualsVersion(collector.lastAck(), 5, 43, 0, 1, 1);
}

(:test)
function testSentAtBeforeChunksAppliesToRoute(
        logger as Test.Logger) as Boolean {
    // Issue #64: the sent time bound to the transfer rides
    // on the completed route; no callback fires.
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
    receiver.setSentAtMethod(collector.method(:onSentAt));
    receiver.handleMessage([5, 1, 42, 1700000000]);
    receiver.handleMessage(
        chunkOfV2(RouteData.sample().stream, 42, 0, 1));
    var ok = collector.routes.size() == 1
        && collector.routes[0].transferId == 42
        && collector.routes[0].sentAtEpochSec == 1700000000
        && collector.sentAts.size() == 0;
    logger.debug("sentAt before chunks ok = " + ok);
    return ok;
}

(:test)
function testSentAtAfterCompletionForwards(
        logger as Test.Logger) as Boolean {
    // Issue #64: a sent time arriving after its route
    // completed is forwarded to the view, which re-judges
    // freshness; the route itself arrived unknown-age.
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
    receiver.setSentAtMethod(collector.method(:onSentAt));
    receiver.handleMessage(
        chunkOfV2(RouteData.sample().stream, 43, 0, 1));
    receiver.handleMessage([5, 1, 43, 1700000000]);
    var ok = collector.routes.size() == 1
        && collector.routes[0].sentAtEpochSec == 0
        && collector.sentAts.size() == 1
        && collector.sentAts[0][0] == 43
        && collector.sentAts[0][1] == 1700000000;
    logger.debug("sentAt after completion ok = " + ok);
    return ok;
}

(:test)
function testSentAtMismatchDoesNotApply(
        logger as Test.Logger) as Boolean {
    // A sent time bound to another transfer must not make
    // this route look fresh, and malformed sent-time
    // messages are ignored whole.
    var collector = new RouteReceiverCollector();
    var receiver = new RouteReceiver(collector.method(:onAck),
                                     collector.method(:onRoute),
                                     collector.method(:onRerouteKey));
    receiver.setSentAtMethod(collector.method(:onSentAt));
    receiver.handleMessage([5, 1, 99, 1700000000]);
    receiver.handleMessage([5, 1, 44, 0]);
    receiver.handleMessage([5, 2, 44, 1700000000]);
    receiver.handleMessage([5, 1, 44]);
    receiver.handleMessage(
        chunkOfV2(RouteData.sample().stream, 44, 0, 1));
    var ok = collector.routes.size() == 1
        && collector.routes[0].transferId == 44
        && collector.routes[0].sentAtEpochSec == 0
        && collector.sentAts.size() == 0;
    logger.debug("sentAt mismatch ok = " + ok);
    return ok;
}
