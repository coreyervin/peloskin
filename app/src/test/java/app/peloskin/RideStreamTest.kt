package app.peloskin

import app.peloskin.data.store.CheckpointJson
import app.peloskin.data.store.RideDetailJson
import app.peloskin.domain.BikeSample
import app.peloskin.domain.RideDetail
import app.peloskin.domain.RideTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RideStreamTest {
    private val Boot = 7

    private fun rideFor(seconds: Int): RideDetail {
        var detail: RideDetail? = null
        val t = RideTracker(onRideFinished = { _, d -> detail = d })
        for (s in 0..seconds) t.onSample(s * 1000L, BikeSample(200f, 80f, 40f, 18f))
        for (s in seconds + 1..seconds + 61) t.onSample(s * 1000L, BikeSample(0f, 0f, 40f, 0f))
        return detail!!
    }

    @Test fun perSecondStreamsCoverTheRide() {
        val d = rideFor(90)
        assertEquals(90, d.watts.size)
        assertEquals(90, d.cadence.size)
        assertEquals(90, d.speedMph.size)
        assertTrue(d.cadence.all { it == 80 })
        assertTrue(d.speedMph.all { it == 18f })
        assertTrue(d.hasStreams)
    }

    @Test fun streamsSurviveCheckpoint() {
        val a = RideTracker()
        for (s in 0..70) a.onSample(s * 1000L, BikeSample(200f, 80f, 40f, 18f))
        val saved = CheckpointJson.decode(CheckpointJson.encode(a.checkpoint(70_000L, Boot)!!))!!
        assertEquals(70, saved.cadence.size)
        assertEquals(70, saved.speedMph.size)

        var detail: RideDetail? = null
        val b = RideTracker(onRideFinished = { _, d -> detail = d })
        assertTrue(b.resume(saved, 71_000L, Boot))
        for (s in 71..101) b.onSample(s * 1000L, BikeSample(200f, 80f, 40f, 18f))
        for (s in 102..170) b.onSample(s * 1000L, BikeSample(0f, 0f, 40f, 0f))
        val d = detail!!
        assertEquals(d.watts.size, d.cadence.size)
        assertEquals(d.watts.size, d.speedMph.size)
        assertTrue(d.cadence.size in 99..100)
        assertTrue(d.cadence.all { it == 80 })
    }

    @Test fun recoveredRideKeepsStreams() {
        val a = RideTracker()
        for (s in 0..70) a.onSample(s * 1000L, BikeSample(200f, 80f, 40f, 18f))
        val (_, d) = RideTracker.summaryOf(a.checkpoint(70_000L, Boot)!!, ftp = null)!!
        assertEquals(70, d.cadence.size)
        assertEquals(70, d.speedMph.size)
    }

    @Test fun detailJsonKeepsStreams() {
        val d = rideFor(90)
        val back = RideDetailJson.decode(RideDetailJson.encode(d))!!
        assertEquals(d.watts, back.watts)
        assertEquals(d.cadence, back.cadence)
        assertEquals(d.speedMph, back.speedMph)
    }

    @Test fun oldDetailJsonStillReads() {
        assertFalse(RideDetailJson.decode("""{"startedAt":1,"stepSec":5,"power":[100]}""")!!.hasStreams)
    }

    @Test fun checkpointKeepsDemoFlag() {
        val a = RideTracker()
        for (s in 0..70) a.onSample(s * 1000L, BikeSample(200f, 80f, 40f, 18f))
        assertTrue(CheckpointJson.decode(CheckpointJson.encode(a.checkpoint(70_000L, Boot, demo = true)!!))!!.demo)
        assertFalse(CheckpointJson.decode(CheckpointJson.encode(a.checkpoint(70_000L, Boot)!!))!!.demo)
    }
}
