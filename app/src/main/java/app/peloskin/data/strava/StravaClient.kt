package app.peloskin.data.strava

import android.content.Context
import android.content.pm.ApplicationInfo
import app.peloskin.domain.StravaVisibility
import app.peloskin.domain.UploadResult
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Base64
import java.util.UUID
import org.json.JSONObject

/** Sends one HTTP request. Throws [IOException] when there's no connection. */
fun interface Http {
    fun send(req: HttpRequest): HttpResponse
}

/** [form] goes as a URL-encoded body, or as multipart alongside [file] (file name to bytes). */
data class HttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val form: Map<String, String> = emptyMap(),
    val file: Pair<String, ByteArray>? = null,
)

data class HttpResponse(val code: Int, val body: String)

/** Where riders' sign-ins are kept. [StravaStore] in the app; a map in tests. */
interface StravaLinks {
    fun get(profileId: String): StravaLink?
    fun set(profileId: String, link: StravaLink?)
}

/** Strava's addresses. Debug builds can point them at a fake server for testing. */
data class StravaHosts(val api: String, val authorize: String, val token: String, val revoke: String) {
    companion object {
        val Real = StravaHosts(StravaClient.ApiBase, StravaClient.AuthorizeUrl, StravaClient.TokenUrl, StravaClient.RevokeUrl)

        /** The same paths on another server, for example `http://127.0.0.1:8091`. */
        fun at(base: String): StravaHosts {
            val b = base.trimEnd('/')
            return StravaHosts("$b/api/v3", "$b/oauth/authorize", "$b/oauth/token", "$b/oauth/revoke")
        }

        /**
         * [Real], except in a debug build with `files/strava-base-url.txt`, which points
         * everything at a test server instead.
         */
        fun forApp(context: Context): StravaHosts {
            val debuggable = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
            val override = File(context.filesDir, "strava-base-url.txt")
            if (!debuggable || !override.exists()) return Real
            return runCatching { override.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let(::at) ?: Real
        }
    }
}

/**
 * The few Strava API calls PeloSkin makes: sign-in, upload, checking an upload, and sign-out.
 * Riders' sign-ins are read from [links] on every call and saved there the moment Strava
 * refreshes them, because Strava cancels the old refresh token as soon as it sends a new one.
 */
class StravaClient(
    private val http: Http,
    private val app: () -> StravaApp?,
    private val nowSec: () -> Long,
    private val links: StravaLinks,
    private val hosts: StravaHosts = StravaHosts.Real,
) {
    /** The Strava page a rider approves PeloSkin on. */
    fun authorizeUrl(state: String): String {
        val params = linkedMapOf(
            "client_id" to (app()?.clientId ?: ""),
            "redirect_uri" to Redirect,
            "response_type" to "code",
            "approval_prompt" to "force",
            "scope" to Scope,
            "state" to state,
        )
        return hosts.authorize + "?" + params.entries.joinToString("&") { (k, v) -> "$k=${encode(v)}" }
    }

    /**
     * Swaps the code from the sign-in page for a sign-in. @return null if the rider didn't
     * allow uploads ([grantedScope] is what they ticked) or Strava said no.
     */
    fun exchange(code: String, grantedScope: String): StravaLink? {
        if ("activity:write" !in grantedScope.split(',', ' ')) return null
        val a = app() ?: return null
        val r = try {
            http.send(HttpRequest("POST", hosts.token, form = mapOf(
                "client_id" to a.clientId, "client_secret" to a.clientSecret,
                "code" to code, "grant_type" to "authorization_code",
            )))
        } catch (e: IOException) {
            return null
        }
        if (r.code != 200) return null
        return runCatching {
            val o = JSONObject(r.body)
            val athlete = o.optJSONObject("athlete")
            val name = listOfNotNull(athlete?.optString("firstname"), athlete?.optString("lastname"))
                .filter { it.isNotBlank() }.joinToString(" ").ifEmpty { "Strava athlete" }
            StravaLink(name, o.getString("access_token"), o.getString("refresh_token"), o.getLong("expires_at"))
        }.getOrNull()
    }

    /** Uploads a FIT file for the rider. A duplicate of an earlier upload counts as done. */
    fun upload(profileId: String, fit: ByteArray, externalId: String, visibility: StravaVisibility): UploadResult {
        val form = linkedMapOf(
            "data_type" to "fit",
            "trainer" to "1",
            "sport_type" to "Ride",
            "external_id" to externalId,
            "description" to "Recorded with PeloSkin",
        )
        visibility.formValue?.let { form["visibility"] = it }
        return when (val r = call(profileId) { token ->
            HttpRequest("POST", "${hosts.api}/uploads", bearer(token), form, externalId to fit)
        }) {
            is Reply.Fail -> r.result
            is Reply.Ok -> uploadResult(r.response)
        }
    }

    /** How an upload Strava is processing is getting on. */
    fun check(profileId: String, uploadId: Long): UploadResult =
        when (val r = call(profileId) { token -> HttpRequest("GET", "${hosts.api}/uploads/$uploadId", bearer(token)) }) {
            is Reply.Fail -> r.result
            is Reply.Ok -> uploadResult(r.response)
        }

    /** Signs the rider out of PeloSkin on Strava's side if it can; the sign-in is forgotten either way. */
    fun revoke(profileId: String) {
        val link = links.get(profileId) ?: return
        try {
            val a = app() ?: return
            val basic = Base64.getEncoder().encodeToString("${a.clientId}:${a.clientSecret}".toByteArray())
            // The refresh token doesn't expire, and revoking it revokes the whole grant.
            http.send(HttpRequest("POST", hosts.revoke, mapOf("Authorization" to "Basic $basic"), mapOf("token" to link.refreshToken)))
        } catch (e: IOException) {
            // Offline: Strava keeps the grant until the rider removes it there.
        } finally {
            links.set(profileId, null)
        }
    }

    private sealed interface Reply {
        class Ok(val response: HttpResponse) : Reply
        class Fail(val result: UploadResult) : Reply
    }

    /** Sends an authorized request, refreshing the sign-in first if it's about to expire, or once if Strava turns it down. */
    private fun call(profileId: String, request: (String) -> HttpRequest): Reply {
        var link = when (val a = signIn(profileId, refresh = false)) {
            is SignIn.Ok -> a.link
            is SignIn.Fail -> return Reply.Fail(a.result)
        }
        repeat(2) { attempt ->
            val r = try {
                http.send(request(link.accessToken))
            } catch (e: IOException) {
                return Reply.Fail(NoInternet)
            }
            if (r.code != 401) return Reply.Ok(r)
            if (attempt == 1) {
                links.set(profileId, null)
                return Reply.Fail(UploadResult.Unauthorized)
            }
            link = when (val a = signIn(profileId, refresh = true)) {
                is SignIn.Ok -> a.link
                is SignIn.Fail -> return Reply.Fail(a.result)
            }
        }
        return Reply.Fail(UploadResult.Unauthorized)
    }

    private sealed interface SignIn {
        class Ok(val link: StravaLink) : SignIn
        class Fail(val result: UploadResult) : SignIn
    }

    /** The rider's sign-in, refreshed and saved first when it's close to expiring or [refresh] is set. */
    private fun signIn(profileId: String, refresh: Boolean): SignIn {
        val link = links.get(profileId) ?: return SignIn.Fail(UploadResult.Unauthorized)
        if (!refresh && link.expiresAt - nowSec() >= RefreshMarginSec) return SignIn.Ok(link)
        val a = app() ?: return SignIn.Fail(UploadResult.Failed("Set up your Strava app in settings", retry = false))
        val r = try {
            http.send(HttpRequest("POST", hosts.token, form = mapOf(
                "client_id" to a.clientId, "client_secret" to a.clientSecret,
                "grant_type" to "refresh_token", "refresh_token" to link.refreshToken,
            )))
        } catch (e: IOException) {
            return SignIn.Fail(NoInternet)
        }
        if (r.code == 400 || r.code == 401) {
            links.set(profileId, null)
            return SignIn.Fail(UploadResult.Unauthorized)
        }
        if (r.code != 200) return SignIn.Fail(failure(r))
        val next = runCatching {
            val o = JSONObject(r.body)
            link.copy(accessToken = o.getString("access_token"), refreshToken = o.getString("refresh_token"), expiresAt = o.getLong("expires_at"))
        }.getOrNull() ?: return SignIn.Fail(UploadResult.Failed("Strava sent a sign-in PeloSkin couldn't read", retry = true))
        links.set(profileId, next)
        return SignIn.Ok(next)
    }

    private fun uploadResult(r: HttpResponse): UploadResult {
        if (r.code != 200 && r.code != 201) return failure(r)
        val o = runCatching { JSONObject(r.body) }.getOrNull()
            ?: return UploadResult.Failed("Strava sent something PeloSkin couldn't read", retry = true)
        val error = o.optString("error").takeIf { !o.isNull("error") && it.isNotBlank() }
        if (error != null) {
            Duplicate.find(plain(error))?.let { return UploadResult.Done(it.groupValues[1].toLong()) }
            if ("deleted" in error) return UploadResult.Failed("Deleted on Strava", retry = false)
            return UploadResult.Failed(plain(error), retry = false)
        }
        if (!o.isNull("activity_id")) return UploadResult.Done(o.getLong("activity_id"))
        return UploadResult.Processing(o.getLong("id"))
    }

    private fun failure(r: HttpResponse): UploadResult.Failed = when {
        r.code == 429 -> UploadResult.Failed("Strava is busy", retry = true)
        r.code >= 500 -> UploadResult.Failed("Strava is down", retry = true)
        else -> UploadResult.Failed(
            runCatching { JSONObject(r.body).optString("message") }.getOrNull()?.takeIf { it.isNotBlank() }?.let(::plain)
                ?: "Strava refused the ride (${r.code})",
            retry = false,
        )
    }

    private fun bearer(token: String) = mapOf("Authorization" to "Bearer $token")

    // Strava's error text can carry HTML.
    private fun plain(s: String) = s.replace(Regex("<[^>]*>"), "").trim()

    private fun encode(s: String) = URLEncoder.encode(s, "UTF-8")

    companion object {
        const val ApiBase = "https://www.strava.com/api/v3"
        const val AuthorizeUrl = "https://www.strava.com/oauth/authorize"
        const val TokenUrl = "https://www.strava.com/oauth/token"
        const val RevokeUrl = "https://www.strava.com/oauth/revoke"
        const val Scope = "activity:write,read"
        const val Redirect = "http://localhost/peloskin"

        private const val RefreshMarginSec = 300
        private val NoInternet = UploadResult.Failed("No internet", retry = true)
        // "x.fit duplicate of activity 123", sometimes with the id as a link.
        private val Duplicate = Regex("duplicate of (?:activity )?(\\d+)")
    }
}

/** [Http] over HttpURLConnection. */
object UrlHttp : Http {
    override fun send(req: HttpRequest): HttpResponse {
        val c = URL(req.url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = req.method
            c.connectTimeout = 30_000
            c.readTimeout = 30_000
            req.headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            val body = when {
                req.file != null -> {
                    val boundary = "peloskin-" + UUID.randomUUID()
                    c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                    multipart(boundary, req.form, req.file)
                }
                req.form.isNotEmpty() -> {
                    c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                    req.form.entries.joinToString("&") { (k, v) -> "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}" }
                        .toByteArray()
                }
                else -> null
            }
            if (body != null) {
                c.doOutput = true
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
            }
            val code = c.responseCode
            val text = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes().decodeToString() } ?: ""
            return HttpResponse(code, text)
        } finally {
            c.disconnect()
        }
    }

    private fun multipart(boundary: String, form: Map<String, String>, file: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        fun line(s: String) = out.write((s + "\r\n").toByteArray())
        form.forEach { (k, v) ->
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"$k\"")
            line("")
            line(v)
        }
        line("--$boundary")
        line("Content-Disposition: form-data; name=\"file\"; filename=\"${file.first}\"")
        line("Content-Type: application/octet-stream")
        line("")
        out.write(file.second)
        line("")
        line("--$boundary--")
        return out.toByteArray()
    }
}
