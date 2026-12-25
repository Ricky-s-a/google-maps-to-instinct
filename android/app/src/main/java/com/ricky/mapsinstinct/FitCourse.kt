package com.ricky.mapsinstinct

import java.io.ByteArrayOutputStream
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Minimal FIT course encoder (issue #53, plan B).
 *
 * The watch downloads this file through
 * Communications.makeWebRequest with responseType FIT, which
 * imports it as PersistedContent; System.exitTo(course.toIntent())
 * then starts a native activity. Writing the encoder by hand
 * avoids a FIT SDK dependency for the handful of messages a
 * course needs: file_id, course, lap, event, course_point and
 * one record per route point.
 *
 * FIT basics used here: 14-byte header (".FIT" signature, header
 * CRC), definition messages (0x40 | local type) followed by data
 * messages, little-endian fields, and a trailing CRC-16 (FIT
 * variant, nibble table) over the data records. Timestamps are
 * seconds since the FIT epoch 1989-12-31T00:00:00Z; positions
 * are semicircles (degrees * 2^31 / 180).
 *
 * Whether Instinct 2X accepts this exact message set is a
 * real-device check (issue #53); gimporter/gexporter convert
 * GPX to FIT courses for Instinct 2/2X, so FIT is the format
 * with a precedent on this device.
 */
object FitCourse {

    /** FIT epoch offset: 1989-12-31T00:00:00Z in Unix seconds. */
    const val FIT_EPOCH_OFFSET_SECONDS = 631_065_600L

    // Global message numbers.
    private const val MESG_FILE_ID = 0
    private const val MESG_LAP = 19
    private const val MESG_RECORD = 20
    private const val MESG_EVENT = 21
    private const val MESG_COURSE = 31
    private const val MESG_COURSE_POINT = 32

    // Base types.
    private const val TYPE_ENUM = 0x00
    private const val TYPE_UINT8 = 0x02
    private const val TYPE_UINT16 = 0x84
    private const val TYPE_UINT32 = 0x86
    private const val TYPE_SINT32 = 0x85
    private const val TYPE_STRING = 0x07

    private const val FILE_TYPE_COURSE = 6
    private const val MANUFACTURER_DEVELOPMENT = 255
    private const val SPORT_GENERIC = 0
    private const val EVENT_TIMER = 0
    private const val EVENT_TYPE_START = 0
    private const val EVENT_TYPE_STOP_DISABLE_ALL = 8
    private const val COURSE_POINT_GENERIC = 0

    /** Assumed pace for record timestamps: 12 min/km walk. */
    private const val SECONDS_PER_METER = 0.72

    private data class Field(val number: Int, val size: Int, val baseType: Int)

    /**
     * Builds a course FIT file. [createdAtEpochSeconds] is Unix
     * time; record timestamps advance from it at walking pace so
     * the native course has a sane duration. [name] is truncated
     * to 31 UTF-8 bytes (devices distinguish courses by the
     * first 15 characters, so callers lead with a timestamp).
     */
    fun buildFitCourse(
        name: String,
        points: List<GeoPoint>,
        createdAtEpochSeconds: Long,
        serialNumber: Long = createdAtEpochSeconds,
    ): ByteArray {
        require(points.size >= 2) {
            "A course needs at least 2 points, got ${points.size}"
        }
        require(points.all {
            it.lat.isFinite() && it.lon.isFinite() &&
                it.lat in -90.0..90.0 && it.lon in -180.0..180.0
        }) { "Course points must be finite WGS84 coordinates" }
        val startFitTime = (createdAtEpochSeconds - FIT_EPOCH_OFFSET_SECONDS)
            .coerceAtLeast(0L)
        val distances = cumulativeDistances(points)
        val totalDistance = distances.last()
        val totalSeconds = (totalDistance * SECONDS_PER_METER).roundToLong()
            .coerceAtLeast(1L)
        val nameBytes = truncateUtf8(name, 31)

        val body = ByteArrayOutputStream()
        // file_id: type, manufacturer, product, serial, time_created
        writeDefinition(
            body, 0, MESG_FILE_ID,
            listOf(
                Field(0, 1, TYPE_ENUM),
                Field(1, 2, TYPE_UINT16),
                Field(2, 2, TYPE_UINT16),
                Field(3, 4, TYPE_UINT32),
                Field(4, 4, TYPE_UINT32),
                Field(5, 2, TYPE_UINT16),
            ),
        )
        writeDataHeader(body, 0)
        body.write(FILE_TYPE_COURSE)
        writeUint16(body, MANUFACTURER_DEVELOPMENT)
        writeUint16(body, 1)
        // The type/manufacturer/product/serial combination must
        // be unique per course file (FIT SDK course file type
        // doc); a fixed serial can make the device treat a new
        // course as an already-imported one.
        writeUint32(body, serialNumber)
        writeUint32(body, startFitTime)
        writeUint16(body, (serialNumber and 0xFFFF).toInt())

        // course: sport, name
        writeDefinition(
            body, 1, MESG_COURSE,
            listOf(
                Field(4, 1, TYPE_ENUM),
                Field(5, nameBytes.size + 1, TYPE_STRING),
            ),
        )
        writeDataHeader(body, 1)
        body.write(SPORT_GENERIC)
        body.write(nameBytes)
        body.write(0)

        // lap: timestamp, start_time, start/end position,
        // total_elapsed_time (ms), total_timer_time (ms),
        // total_distance (cm)
        writeDefinition(
            body, 2, MESG_LAP,
            listOf(
                Field(253, 4, TYPE_UINT32),
                Field(2, 4, TYPE_UINT32),
                Field(3, 4, TYPE_SINT32),
                Field(4, 4, TYPE_SINT32),
                Field(5, 4, TYPE_SINT32),
                Field(6, 4, TYPE_SINT32),
                Field(7, 4, TYPE_UINT32),
                Field(8, 4, TYPE_UINT32),
                Field(9, 4, TYPE_UINT32),
                Field(13, 2, TYPE_UINT16),
                Field(27, 4, TYPE_SINT32),
                Field(28, 4, TYPE_SINT32),
                Field(29, 4, TYPE_SINT32),
                Field(30, 4, TYPE_SINT32),
            ),
        )
        writeDataHeader(body, 2)
        // gexporter (the Instinct precedent) stamps the lap with
        // the start time, not the end time.
        writeUint32(body, startFitTime)
        writeUint32(body, startFitTime)
        writeSint32(body, semicircles(points.first().lat))
        writeSint32(body, semicircles(points.first().lon))
        writeSint32(body, semicircles(points.last().lat))
        writeSint32(body, semicircles(points.last().lon))
        writeUint32(body, totalSeconds * 1000L)
        writeUint32(body, totalSeconds * 1000L)
        writeUint32(body, (totalDistance * 100.0).roundToLong())
        // avg_speed (mm/s) and the bounding box fields 27-30
        // that gexporter adds for device course previews.
        writeUint16(
            body,
            if (totalSeconds > 0) {
                (totalDistance * 1000.0 / totalSeconds).roundToInt()
                    .coerceAtMost(0xFFFF)
            } else {
                0
            },
        )
        writeSint32(body, semicircles(points.maxOf { it.lat }))
        writeSint32(body, semicircles(points.maxOf { it.lon }))
        writeSint32(body, semicircles(points.minOf { it.lat }))
        writeSint32(body, semicircles(points.minOf { it.lon }))

        // event: timestamp, event, event_type, event_group
        writeDefinition(
            body, 3, MESG_EVENT,
            listOf(
                Field(253, 4, TYPE_UINT32),
                Field(0, 1, TYPE_ENUM),
                Field(1, 1, TYPE_ENUM),
                Field(4, 1, TYPE_UINT8),
            ),
        )
        writeDataHeader(body, 3)
        writeUint32(body, startFitTime)
        body.write(EVENT_TIMER)
        body.write(EVENT_TYPE_START)
        body.write(0)

        // record: timestamp, position_lat, position_long,
        // distance (cm), speed (mm/s)
        writeDefinition(
            body, 5, MESG_RECORD,
            listOf(
                Field(253, 4, TYPE_UINT32),
                Field(0, 4, TYPE_SINT32),
                Field(1, 4, TYPE_SINT32),
                Field(5, 4, TYPE_UINT32),
                Field(6, 2, TYPE_UINT16),
            ),
        )
        for ((index, point) in points.withIndex()) {
            val elapsed = (distances[index] * SECONDS_PER_METER).roundToLong()
            writeDataHeader(body, 5)
            writeUint32(body, startFitTime + elapsed)
            writeSint32(body, semicircles(point.lat))
            writeSint32(body, semicircles(point.lon))
            writeUint32(body, (distances[index] * 100.0).roundToLong())
            writeUint16(body, (1000.0 / SECONDS_PER_METER).roundToInt())
        }

        // course_point Start/End after the records, per the
        // official course message sequence (File Id, Course,
        // Lap, Event Start, Record, Course Point, Event Stop).
        val pointNames = listOf("Start", "End")
        val pointNameSize = pointNames.maxOf { it.length } + 1
        writeDefinition(
            body, 4, MESG_COURSE_POINT,
            listOf(
                Field(254, 2, TYPE_UINT16),
                Field(1, 4, TYPE_UINT32),
                Field(2, 4, TYPE_SINT32),
                Field(3, 4, TYPE_SINT32),
                Field(4, 4, TYPE_UINT32),
                Field(5, 1, TYPE_ENUM),
                Field(6, pointNameSize, TYPE_STRING),
            ),
        )
        for ((index, point) in listOf(points.first(), points.last())
            .withIndex()) {
            val pointDistance = if (index == 0) 0.0 else totalDistance
            val pointTime = if (index == 0) {
                startFitTime
            } else {
                startFitTime + totalSeconds
            }
            writeDataHeader(body, 4)
            writeUint16(body, index)
            writeUint32(body, pointTime)
            writeSint32(body, semicircles(point.lat))
            writeSint32(body, semicircles(point.lon))
            writeUint32(body, (pointDistance * 100.0).roundToLong())
            body.write(COURSE_POINT_GENERIC)
            val nameBytes = pointNames[index].toByteArray(Charsets.UTF_8)
            body.write(nameBytes)
            repeat(pointNameSize - nameBytes.size) { body.write(0) }
        }

        // Stop event reuses the event definition (local type 3).
        writeDataHeader(body, 3)
        writeUint32(body, startFitTime + totalSeconds)
        body.write(EVENT_TIMER)
        // Official course sequence ends with StopDisableAll.
        body.write(EVENT_TYPE_STOP_DISABLE_ALL)
        body.write(0)

        val bodyBytes = body.toByteArray()
        val header = ByteArrayOutputStream()
        header.write(14) // header size
        header.write(0x20) // protocol version 2.0
        writeUint16(header, 2132) // profile version 21.32
        writeUint32(header, bodyBytes.size.toLong())
        header.write(".FIT".toByteArray(Charsets.US_ASCII))
        val headerBytes = header.toByteArray()
        val out = ByteArrayOutputStream()
        out.write(headerBytes)
        writeUint16(out, crc16(headerBytes, 0, headerBytes.size))
        out.write(bodyBytes)
        writeUint16(out, crc16(bodyBytes, 0, bodyBytes.size))
        return out.toByteArray()
    }

    internal fun semicircles(degrees: Double): Int =
        (degrees * (2147483648.0 / 180.0)).roundToLong()
            .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
            .toInt()

    internal fun cumulativeDistances(points: List<GeoPoint>): List<Double> {
        val distances = ArrayList<Double>(points.size)
        var total = 0.0
        distances.add(0.0)
        for (i in 1 until points.size) {
            total += haversineMeters(points[i - 1], points[i])
            distances.add(total)
        }
        return distances
    }

    private fun haversineMeters(a: GeoPoint, b: GeoPoint): Double {
        val earthRadius = 6_371_000.0
        val dLat = Math.toRadians(b.lat - a.lat)
        val dLon = Math.toRadians(b.lon - a.lon)
        val lat1 = Math.toRadians(a.lat)
        val lat2 = Math.toRadians(b.lat)
        val h = sin(dLat / 2) * sin(dLat / 2) +
            cos(lat1) * cos(lat2) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * earthRadius * atan2(sqrt(h), sqrt(1 - h))
    }

    private fun truncateUtf8(text: String, maxBytes: Int): ByteArray {
        var bytes = text.toByteArray(Charsets.UTF_8)
        while (bytes.size > maxBytes) {
            // Drop the last character rather than splitting a
            // multi-byte sequence.
            bytes = String(bytes, Charsets.UTF_8)
                .dropLast(1)
                .toByteArray(Charsets.UTF_8)
        }
        return bytes
    }

    private fun writeDefinition(
        out: ByteArrayOutputStream,
        localType: Int,
        globalMessage: Int,
        fields: List<Field>,
    ) {
        out.write(0x40 or localType)
        out.write(0) // reserved
        out.write(0) // architecture: little-endian
        writeUint16(out, globalMessage)
        out.write(fields.size)
        for (field in fields) {
            out.write(field.number)
            out.write(field.size)
            out.write(field.baseType)
        }
    }

    private fun writeDataHeader(out: ByteArrayOutputStream, localType: Int) {
        out.write(localType)
    }

    private fun writeUint16(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value shr 8) and 0xFF)
    }

    private fun writeUint32(out: ByteArrayOutputStream, value: Long) {
        for (shift in 0..24 step 8) {
            out.write(((value shr shift) and 0xFF).toInt())
        }
    }

    private fun writeSint32(out: ByteArrayOutputStream, value: Int) {
        writeUint32(out, value.toLong() and 0xFFFFFFFFL)
    }

    /** FIT CRC-16 (nibble table from the FIT protocol). */
    internal fun crc16(bytes: ByteArray, offset: Int, length: Int): Int {
        var crc = 0
        for (i in offset until offset + length) {
            val byte = bytes[i].toInt() and 0xFF
            var tmp = CRC_TABLE[crc and 0xF]
            crc = (crc shr 4) and 0x0FFF
            crc = crc xor tmp xor CRC_TABLE[byte and 0xF]
            tmp = CRC_TABLE[crc and 0xF]
            crc = (crc shr 4) and 0x0FFF
            crc = crc xor tmp xor CRC_TABLE[(byte shr 4) and 0xF]
        }
        return crc
    }

    private val CRC_TABLE = intArrayOf(
        0x0000, 0xCC01, 0xD801, 0x1400,
        0xF001, 0x3C00, 0x2800, 0xE401,
        0xA001, 0x6C00, 0x7800, 0xB401,
        0x5000, 0x9C01, 0x8801, 0x4400,
    )

    // Kept for tests that assert the pace assumption.
    internal fun totalSecondsFor(distanceMeters: Double): Long =
        (distanceMeters * SECONDS_PER_METER).roundToInt().toLong()
}
