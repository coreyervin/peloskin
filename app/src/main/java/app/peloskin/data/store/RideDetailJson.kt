package app.peloskin.data.store

import app.peloskin.domain.RideDetail
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/** JSON form of a ride's output graph and heart rate, one small file per ride. */
object RideDetailJson {
    fun encode(d: RideDetail): String = JSONObject().apply {
        put("startedAt", d.startedAt)
        put("stepSec", RideDetail.StepSec)
        put("power", JSONArray(d.powerEvery5s))
        if (d.heartRate.isNotEmpty()) put("heartRate", JSONArray(d.heartRate))
        if (d.hasStreams) {
            put("watts", JSONArray(d.watts))
            put("cadence", JSONArray(d.cadence))
            put("speed", JSONArray(d.speedMph.map { (it * 100).roundToInt() / 100.0 }))
        }
    }.toString()

    fun decode(text: String): RideDetail? = try {
        val o = JSONObject(text)
        val a = o.getJSONArray("power")
        val hr = o.optJSONArray("heartRate")?.let { h -> (0 until h.length()).map { h.getInt(it) } } ?: emptyList()
        fun ints(key: String) = o.optJSONArray(key)?.let { x -> (0 until x.length()).map { x.getInt(it) } } ?: emptyList()
        val speed = o.optJSONArray("speed")?.let { x -> (0 until x.length()).map { x.getDouble(it).toFloat() } } ?: emptyList()
        RideDetail(o.getLong("startedAt"), (0 until a.length()).map { a.getInt(it) }, hr, ints("watts"), ints("cadence"), speed)
    } catch (e: Exception) {
        null
    }
}
