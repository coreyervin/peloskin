package app.peloskin

import app.peloskin.data.strava.FitWriter
import app.peloskin.domain.RideDetail
import app.peloskin.domain.RideSummary
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class FitWriterTest {
    /** A made-up ride of [seconds], with heart rate if [hr]. */
    private fun ride(seconds: Int, hr: Boolean): Pair<RideSummary, RideDetail> {
        val watts = List(seconds) { if ((it / 60) % 2 == 0) 150 else 250 }
        val cadence = List(seconds) { 85 }
        val speed = List(seconds) { 18f }
        val beats = if (hr) List(seconds) { 120 + (it * 45 / seconds) } else emptyList()
        val summary = RideSummary(
            startedAt = 1_765_000_000_000L, durationSec = seconds, avgPower = watts.average().toInt(),
            totalKj = watts.sum() / 1000, best20Watts = null, avgCadence = 85,
            distanceMi = 18f * seconds / 3600f, calories = (watts.sum() / 4184.0 / 0.22).toInt(),
            avgHeartRate = beats.takeIf { it.isNotEmpty() }?.average()?.toInt(), maxHeartRate = beats.maxOrNull(),
        )
        val graph = (0 until seconds / 5).map { b -> watts.subList(b * 5, b * 5 + 5).sum() / 5 }
        return summary to RideDetail(summary.startedAt, graph, beats, watts, cadence, speed)
    }

    private fun u16(b: ByteArray, i: Int) = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
    private fun u32(b: ByteArray, i: Int) = u16(b, i) or (u16(b, i + 2) shl 16)

    /** Global message numbers of every data message, in order, by walking the file. */
    private fun dataMessages(b: ByteArray): List<Int> {
        val defs = HashMap<Int, Pair<Int, Int>>() // local type -> (global number, data size)
        val out = ArrayList<Int>()
        var i = b[0].toInt()
        val end = i + u32(b, 4)
        while (i < end) {
            val h = b[i++].toInt() and 0xFF
            val local = h and 0x0F
            if (h and 0x40 != 0) {
                val global = u16(b, i + 2)
                val count = b[i + 4].toInt() and 0xFF
                var size = 0
                for (f in 0 until count) size += b[i + 5 + f * 3 + 1].toInt() and 0xFF
                defs[local] = global to size
                i += 5 + count * 3
            } else {
                val (global, size) = defs.getValue(local)
                out += global
                i += size
            }
        }
        return out
    }

    @Test fun fitCrcMatchesKnownValue() {
        assertEquals(0xBB3D, FitWriter.crc("123456789".toByteArray()))
    }

    @Test fun fitHeaderAndTrailer() {
        val (s, d) = ride(120, hr = true)
        val b = FitWriter.activity(s, d)
        assertEquals(14, b[0].toInt())
        assertEquals(".FIT", String(b, 8, 4))
        assertEquals(b.size - 16, u32(b, 4))
        assertEquals(FitWriter.crc(b, 0, 12), u16(b, 12))
        assertEquals(FitWriter.crc(b, 0, b.size - 2), u16(b, b.size - 2))
    }

    @Test fun fitHasOneRecordPerSecond() {
        val (s, d) = ride(120, hr = false)
        val messages = dataMessages(FitWriter.activity(s, d))
        assertEquals(120, messages.count { it == 20 })
        assertEquals(0, messages.first())
        assertEquals(1, messages.count { it == 18 })
        assertEquals(34, messages.last())
    }

    @Test fun writesSampleFit() {
        val (s, d) = ride(1200, hr = true)
        val f = File("build/fit/sample.fit")
        f.parentFile!!.mkdirs()
        f.writeBytes(FitWriter.activity(s, d))
    }
}
