package app.peloskin.data.strava

import android.content.Context
import android.util.Log
import androidx.core.util.AtomicFile
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

/** The rider's own Strava API app, which PeloSkin signs in through. */
data class StravaApp(val clientId: String, val clientSecret: String)

/** A rider's Strava sign-in. [expiresAt] is in epoch seconds, as Strava sends it. */
data class StravaLink(val athleteName: String, val accessToken: String, val refreshToken: String, val expiresAt: Long)

object StravaStoreJson {
    fun encode(app: StravaApp?, links: Map<String, StravaLink>): String = JSONObject().apply {
        app?.let { put("app", JSONObject().put("clientId", it.clientId).put("clientSecret", it.clientSecret)) }
        put("links", JSONObject().apply {
            links.forEach { (id, l) ->
                put(id, JSONObject().put("athlete", l.athleteName).put("access", l.accessToken)
                    .put("refresh", l.refreshToken).put("expiresAt", l.expiresAt))
            }
        })
    }.toString()

    /** Reads what [encode] wrote; anything unreadable comes back empty. */
    fun decode(text: String): Pair<StravaApp?, Map<String, StravaLink>> = try {
        val o = JSONObject(text)
        val app = o.optJSONObject("app")?.let { StravaApp(it.getString("clientId"), it.getString("clientSecret")) }
        val links = o.optJSONObject("links")?.let { l ->
            l.keys().asSequence().associateWith { id ->
                val x = l.getJSONObject(id)
                StravaLink(x.getString("athlete"), x.getString("access"), x.getString("refresh"), x.getLong("expiresAt"))
            }
        } ?: emptyMap()
        app to links
    } catch (e: Exception) {
        null to emptyMap()
    }
}

/**
 * The Strava API app and each rider's sign-in, in their own file in app storage. Unlike
 * settings, they're never copied to the backup in shared storage, so a secret or token can't
 * leak from there; after a reinstall each rider connects again.
 */
object StravaStore : StravaLinks {
    private const val Tag = "PeloSkin"

    private lateinit var file: File
    private val _app = MutableStateFlow<StravaApp?>(null)
    val app: StateFlow<StravaApp?> = _app
    private val _links = MutableStateFlow<Map<String, StravaLink>>(emptyMap())
    val links: StateFlow<Map<String, StravaLink>> = _links

    @Synchronized
    fun init(context: Context) {
        if (::file.isInitialized) return
        file = File(context.filesDir, "strava.json")
        if (file.exists()) {
            val (app, links) = StravaStoreJson.decode(runCatching { AtomicFile(file).readFully().decodeToString() }.getOrDefault(""))
            _app.value = app
            _links.value = links
        }
    }

    fun link(profileId: String): StravaLink? = _links.value[profileId]

    override fun get(profileId: String): StravaLink? = link(profileId)
    override fun set(profileId: String, link: StravaLink?) = setLink(profileId, link)

    @Synchronized
    fun setApp(app: StravaApp?) {
        _app.value = app
        save()
    }

    /** Saves straight away: Strava cancels the old refresh token as soon as it sends a new one. */
    @Synchronized
    fun setLink(profileId: String, link: StravaLink?) {
        _links.value = if (link == null) _links.value - profileId else _links.value + (profileId to link)
        save()
    }

    private fun save() {
        if (!::file.isInitialized) return
        val atomic = AtomicFile(file)
        val out = atomic.startWrite()
        try {
            out.write(StravaStoreJson.encode(_app.value, _links.value).toByteArray())
            atomic.finishWrite(out)
        } catch (e: Exception) {
            atomic.failWrite(out)
            Log.w(Tag, "Could not save Strava sign-in", e)
        }
    }
}
