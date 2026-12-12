package app.peloskin.data.strava

import app.peloskin.domain.RideDetail
import app.peloskin.domain.RideSummary
import java.io.ByteArrayOutputStream
import java.util.TimeZone
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Writes a ride as a FIT activity file (Garmin's format, which Strava reads best): one record
 * per second with power, cadence, heart rate, speed and distance, then a lap, a session and
 * the activity. Only the handful of messages and fields Strava uses are written.
 */
object FitWriter {
    // Seconds between the Unix epoch and FIT's (1989-12-31 00:00 UTC).
    private const val FitEpochOffset = 631_065_600L
    private const val MetresPerMile = 1609.344

    // Base types: enum, uint8, uint16, uint32.
    private const val Enum = 0x00
    private const val U8 = 0x02
    private const val U16 = 0x84
    private const val U32 = 0x86

    private const val Cycling = 2
    private const val IndoorCycling = 6

    private class Field(val num: Int, val size: Int, val type: Int)

    private class Message(val local: Int, val global: Int, vararg val fields: Field)

    private val FileId = Message(0, 0, Field(0, 1, Enum), Field(1, 2, U16), Field(2, 2, U16), Field(4, 4, U32))
    private val Event = Message(1, 21, Field(253, 4, U32), Field(0, 1, Enum), Field(1, 1, Enum))
    private val Record = Message(
        2, 20, Field(253, 4, U32), Field(7, 2, U16), Field(4, 1, U8), Field(3, 1, U8), Field(6, 2, U16), Field(5, 4, U32),
    )
    // Lap and session share a shape: timestamp, event, event type, start, sport, sub sport,
    // elapsed, timer, distance, calories, avg/max heart rate, avg cadence, avg/max power, work.
    private val Lap = Message(
        3, 19, Field(253, 4, U32), Field(0, 1, Enum), Field(1, 1, Enum), Field(2, 4, U32), Field(25, 1, Enum),
        Field(39, 1, Enum), Field(7, 4, U32), Field(8, 4, U32), Field(9, 4, U32), Field(11, 2, U16), Field(15, 1, U8),
        Field(16, 1, U8), Field(17, 1, U8), Field(19, 2, U16), Field(20, 2, U16), Field(41, 4, U32),
    )
    private val Session = Message(
        4, 18, Field(253, 4, U32), Field(0, 1, Enum), Field(1, 1, Enum), Field(2, 4, U32), Field(5, 1, Enum),
        Field(6, 1, Enum), Field(7, 4, U32), Field(8, 4, U32), Field(9, 4, U32), Field(11, 2, U16), Field(16, 1, U8),
        Field(17, 1, U8), Field(18, 1, U8), Field(20, 2, U16), Field(21, 2, U16), Field(48, 4, U32),
    )
    private val Activity = Message(
        5, 34, Field(253, 4, U32), Field(0, 4, U32), Field(1, 2, U16), Field(2, 1, Enum), Field(3, 1, Enum),
        Field(4, 1, Enum), Field(5, 4, U32),
    )

    /** The ride as a FIT activity file. [detail] must have per-second streams. */
    fun activity(ride: RideSummary, detail: RideDetail): ByteArray {
        val n = detail.watts.size
        val start = ride.startedAt / 1000 - FitEpochOffset
        val end = start + n
        val body = Body()

        body.define(FileId)
        body.data(FileId, 4, 255, 1, start)

        body.define(Event)
        body.data(Event, start, 0, 0) // timer start

        // Distance comes from the speed stream, scaled so it ends on the ride's own total.
        val totalMetres = ride.distanceMi * MetresPerMile
        val raw = detail.speedMph.map { it * MetresPerMile / 3600.0 }
        val rawTotal = raw.sum()
        val scale = if (rawTotal > 0) totalMetres / rawTotal else 0.0
        var metres = 0.0
        body.define(Record)
        for (i in 0 until n) {
            metres += raw.getOrElse(i) { 0.0 } * scale
            val bpm = detail.heartRate.getOrElse(i) { 0 }
            body.data(
                Record, start + i + 1, detail.watts[i].coerceIn(0, 0xFFFE), detail.cadence.getOrElse(i) { 0 }.coerceIn(0, 0xFE),
                if (bpm in 1..0xFE) bpm else 0xFF,
                ((detail.speedMph.getOrElse(i) { 0f } * MetresPerMile / 3600.0) * 1000).roundToInt().coerceIn(0, 0xFFFE),
                (metres * 100).roundToLong(),
            )
        }

        body.data(Event, end, 0, 4) // timer stop all

        val millis = ride.durationSec * 1000L
        val distance = (totalMetres * 100).roundToLong()
        val calories = ride.calories.coerceIn(0, 0xFFFE)
        val avgHr = ride.avgHeartRate?.takeIf { it in 1..0xFE } ?: 0xFF
        val maxHr = ride.maxHeartRate?.takeIf { it in 1..0xFE } ?: 0xFF
        val avgCadence = ride.avgCadence.coerceIn(0, 0xFE)
        val avgPower = ride.avgPower.coerceIn(0, 0xFFFE)
        val maxPower = (detail.watts.maxOrNull() ?: 0).coerceIn(0, 0xFFFE)
        val work = ride.totalKj * 1000L

        body.define(Lap)
        body.data(
            Lap, end, 9, 1, start, Cycling, IndoorCycling, millis, millis, distance, calories,
            avgHr, maxHr, avgCadence, avgPower, maxPower, work,
        )
        body.define(Session)
        body.data(
            Session, end, 8, 1, start, Cycling, IndoorCycling, millis, millis, distance, calories,
            avgHr, maxHr, avgCadence, avgPower, maxPower, work,
        )
        val offset = TimeZone.getDefault().getOffset(ride.startedAt) / 1000
        body.define(Activity)
        body.data(Activity, end, millis, 1, 0, 26, 1, end + offset)

        val data = body.bytes()
        val out = ByteArrayOutputStream()
        val header = ByteArray(14)
        header[0] = 14
        header[1] = 0x20 // protocol 2.0
        le(header, 2, 2, 2132) // profile 21.32
        le(header, 4, 4, data.size.toLong())
        ".FIT".toByteArray().copyInto(header, 8)
        le(header, 12, 2, crc(header, 0, 12).toLong())
        out.write(header)
        out.write(data)
        val file = out.toByteArray()
        val crc = crc(file)
        return file + byteArrayOf((crc and 0xFF).toByte(), (crc shr 8).toByte())
    }

    private class Body {
        private val out = ByteArrayOutputStream()

        fun define(m: Message) {
            out.write(0x40 or m.local)
            out.write(0) // reserved
            out.write(0) // little-endian
            out.write(m.global and 0xFF)
            out.write(m.global shr 8)
            out.write(m.fields.size)
            for (f in m.fields) {
                out.write(f.num)
                out.write(f.size)
                out.write(f.type)
            }
        }

        fun data(m: Message, vararg values: Number) {
            require(values.size == m.fields.size)
            out.write(m.local)
            m.fields.forEachIndexed { i, f ->
                val v = values[i].toLong()
                for (b in 0 until f.size) out.write(((v shr (8 * b)) and 0xFF).toInt())
            }
        }

        fun bytes(): ByteArray = out.toByteArray()
    }

    private fun le(b: ByteArray, at: Int, size: Int, v: Long) {
        for (i in 0 until size) b[at + i] = ((v shr (8 * i)) and 0xFF).toByte()
    }

    /** FIT's CRC-16 (CRC-16/ARC) over [from] until [to]. */
    internal fun crc(bytes: ByteArray, from: Int = 0, to: Int = bytes.size): Int {
        var crc = 0
        for (i in from until to) {
            crc = crc xor (bytes[i].toInt() and 0xFF)
            repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0xA001 else crc ushr 1 }
        }
        return crc
    }
}
