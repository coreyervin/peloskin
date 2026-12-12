package app.peloskin

import app.peloskin.data.store.SettingsJson
import app.peloskin.data.strava.Http
import app.peloskin.data.strava.HttpRequest
import app.peloskin.data.strava.HttpResponse
import app.peloskin.data.strava.StravaApp
import app.peloskin.data.strava.StravaClient
import app.peloskin.data.strava.StravaHosts
import app.peloskin.data.strava.StravaLinks
import app.peloskin.data.strava.StravaLink
import app.peloskin.data.strava.StravaStoreJson
import app.peloskin.data.strava.UploadQueueJson
import app.peloskin.domain.Profile
import app.peloskin.domain.RideDetail
import app.peloskin.domain.RideSummary
import app.peloskin.domain.Settings
import app.peloskin.domain.StravaPrefs
import app.peloskin.domain.StravaRules
import app.peloskin.domain.StravaVisibility
import app.peloskin.domain.QueuedUpload
import app.peloskin.domain.UploadDecision
import app.peloskin.domain.UploadQueue
import app.peloskin.domain.UploadResult
import app.peloskin.domain.UploadStatus
import app.peloskin.ui.summary.stravaStatusText
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StravaTest {
    private fun ride(durationSec: Int) = RideSummary(startedAt = 1_000L, durationSec = durationSec, avgPower = 150, totalKj = 100, best20Watts = null)
    private val streams = RideDetail(1_000L, listOf(150), watts = listOf(150), cadence = listOf(80), speedMph = listOf(18f))

    // ------------------------------------------------------------------ rules

    @Test fun demoNeverUploads() {
        assertTrue(StravaRules.decide("demo", StravaPrefs(), linked = true, ride(1800), streams) is UploadDecision.Skip)
    }

    @Test fun shortRideSkipped() {
        assertEquals(UploadDecision.Skip("Under 5 min", shortRide = true), StravaRules.decide("r", StravaPrefs(), true, ride(299), streams))
        assertEquals(UploadDecision.Upload, StravaRules.decide("r", StravaPrefs(), true, ride(300), streams))
        assertEquals(
            UploadDecision.Skip("Under 10 min", shortRide = true),
            StravaRules.decide("r", StravaPrefs(minMinutes = 10), true, ride(599), streams),
        )
        assertEquals(UploadDecision.Upload, StravaRules.decide("r", StravaPrefs(skipShort = false), true, ride(120), streams))
    }

    @Test fun unlinkedRiderSkipped() {
        val d = StravaRules.decide("r", StravaPrefs(), linked = false, ride(1800), streams)
        assertTrue(d is UploadDecision.Skip && !d.shortRide)
    }

    @Test fun noStreamsSkipped() {
        assertTrue(StravaRules.decide("r", StravaPrefs(), true, ride(1800), null) is UploadDecision.Skip)
        assertTrue(StravaRules.decide("r", StravaPrefs(), true, ride(1800), RideDetail(1, listOf(100), emptyList())) is UploadDecision.Skip)
    }

    // ------------------------------------------------------------- settings

    @Test fun stravaPrefsRoundTrip() {
        val prefs = StravaPrefs(skipShort = false, minMinutes = 12, visibility = StravaVisibility.OnlyMe)
        val s = Settings(profiles = listOf(Profile("rider-1", "Ann", strava = prefs)))
        assertEquals(prefs, SettingsJson.decode(SettingsJson.encode(s))!!.profiles.first().strava)

        for (bad in listOf(0, 99)) {
            val text = SettingsJson.encode(Settings(profiles = listOf(Profile("rider-1", "Ann", strava = StravaPrefs(minMinutes = bad)))))
            assertEquals(5, SettingsJson.decode(text)!!.profiles.first().strava.minMinutes)
        }
        val old = SettingsJson.encode(Settings()).replace(Regex(""","strava":\{[^}]*\}"""), "")
        assertFalse(old.contains("strava"))
        assertEquals(StravaPrefs(), SettingsJson.decode(old)!!.profiles.first().strava)
    }

    @Test fun settingsJsonHasNoTokens() {
        val text = SettingsJson.encode(Settings(profiles = listOf(Profile("rider-1", "Ann", strava = StravaPrefs(visibility = StravaVisibility.Followers)))))
        assertFalse(text.contains("token", ignoreCase = true))
        assertFalse(text.contains("secret", ignoreCase = true))
    }

    @Test fun stravaStoreRoundTrip() {
        val app = StravaApp("12345", "test-secret")
        val links = mapOf(
            "rider-1" to StravaLink("Ann Rider", "access-a", "refresh-a", 1_765_000_000L),
            "rider-2" to StravaLink("Bo Rider", "access-b", "refresh-b", 1_765_000_100L),
        )
        assertEquals(app to links, StravaStoreJson.decode(StravaStoreJson.encode(app, links)))
        assertEquals(null to emptyMap<String, StravaLink>(), StravaStoreJson.decode(""))
        assertNull(StravaStoreJson.decode(StravaStoreJson.encode(null, emptyMap())).first)
    }

    // ---------------------------------------------------------------- client

    /** Replays canned responses in order and remembers every request. */
    private class FakeHttp(vararg replies: Any) : Http {
        val queue = ArrayDeque(replies.toList())
        val sent = mutableListOf<HttpRequest>()
        override fun send(req: HttpRequest): HttpResponse {
            sent += req
            return when (val r = queue.removeFirst()) {
                is IOException -> throw r
                is HttpResponse -> r
                else -> error("bad reply")
            }
        }
    }

    private class FakeLinks(initial: StravaLink?) : StravaLinks {
        val map = mutableMapOf<String, StravaLink>().apply { initial?.let { put("rider-1", it) } }
        val saves = mutableListOf<StravaLink?>()
        override fun get(profileId: String) = map[profileId]
        override fun set(profileId: String, link: StravaLink?) {
            saves += link
            if (link == null) map.remove(profileId) else map[profileId] = link
        }
    }

    private val now = 1_765_000_000L
    private val fresh = StravaLink("Ann Rider", "access-1", "refresh-1", now + 6 * 3600)
    private fun client(http: Http, links: StravaLinks) =
        StravaClient(http, { StravaApp("12345", "test-secret") }, { now }, links, StravaHosts.Real)

    private fun tokens(access: String, refresh: String, athlete: Boolean = false) = HttpResponse(
        200,
        """{"token_type":"Bearer","access_token":"$access","refresh_token":"$refresh","expires_at":${now + 21600},"expires_in":21600""" +
            (if (athlete) ""","athlete":{"id":1,"firstname":"Ann","lastname":"Rider"}""" else "") + "}",
    )

    private fun upload(id: Long, error: String? = null, activity: Long? = null) = HttpResponse(
        201,
        """{"id":$id,"id_str":"$id","external_id":"x.fit","error":${error?.let { "\"$it\"" } ?: "null"},""" +
            """"status":"Your activity is still being processed.","activity_id":${activity ?: "null"}}""",
    )

    private val fit = byteArrayOf(14, 0x20)

    @Test fun exchangeSendsSecretAndReadsAthlete() {
        val http = FakeHttp(tokens("a", "r", athlete = true))
        val link = client(http, FakeLinks(null)).exchange("the-code", "read,activity:write")
        assertEquals(StravaLink("Ann Rider", "a", "r", now + 21600), link)
        val req = http.sent.single()
        assertEquals("POST", req.method)
        assertEquals("https://www.strava.com/oauth/token", req.url)
        assertEquals("12345", req.form["client_id"])
        assertEquals("test-secret", req.form["client_secret"])
        assertEquals("the-code", req.form["code"])
        assertEquals("authorization_code", req.form["grant_type"])
    }

    @Test fun missingWriteScopeRejected() {
        val http = FakeHttp()
        assertNull(client(http, FakeLinks(null)).exchange("c", grantedScope = "read"))
        assertTrue(http.sent.isEmpty())
    }

    @Test fun authorizeUrlAsksForUploadPermission() {
        val url = client(FakeHttp(), FakeLinks(null)).authorizeUrl("s123")
        assertTrue(url.startsWith("https://www.strava.com/oauth/authorize?"))
        for (part in listOf("client_id=12345", "response_type=code", "approval_prompt=force", "state=s123",
            "scope=activity%3Awrite%2Cread", "redirect_uri=http%3A%2F%2Flocalhost%2Fpeloskin")) {
            assertTrue(part, url.contains(part))
        }
    }

    @Test fun refreshSavesBeforeUse() {
        val links = FakeLinks(fresh.copy(expiresAt = now + 60))
        val replies = FakeHttp(tokens("access-2", "refresh-2"), upload(77))
        var savedBeforeUpload = false
        val http = Http { req ->
            if (req.url.endsWith("/uploads")) savedBeforeUpload = links.map["rider-1"]?.refreshToken == "refresh-2"
            replies.send(req)
        }
        assertEquals(UploadResult.Processing(77), client(http, links).upload("rider-1", fit, "x.fit", StravaVisibility.Everyone))
        assertTrue(savedBeforeUpload)
        assertEquals("refresh_token", replies.sent[0].form["grant_type"])
        assertEquals("refresh-1", replies.sent[0].form["refresh_token"])
        assertEquals("Bearer access-2", replies.sent[1].headers["Authorization"])
        assertEquals("Ann Rider", links.map["rider-1"]!!.athleteName)
    }

    @Test fun secondCallUsesRotatedToken() {
        val links = FakeLinks(fresh.copy(expiresAt = now + 60))
        val http = FakeHttp(tokens("access-2", "refresh-2"), upload(77), upload(77, activity = 900))
        val c = client(http, links)
        c.upload("rider-1", fit, "x.fit", StravaVisibility.Everyone)
        assertEquals(UploadResult.Done(900), c.check("rider-1", 77))
        assertEquals(3, http.sent.size)
        assertEquals("Bearer access-2", http.sent[2].headers["Authorization"])
        assertEquals("https://www.strava.com/api/v3/uploads/77", http.sent[2].url)
    }

    @Test fun uploadSendsFitAsTrainerRide() {
        val http = FakeHttp(upload(5), upload(6))
        val c = client(http, FakeLinks(fresh))
        c.upload("rider-1", fit, "peloskin-rider-1-1000.fit", StravaVisibility.OnlyMe)
        val req = http.sent[0]
        assertEquals("https://www.strava.com/api/v3/uploads", req.url)
        assertEquals("Bearer access-1", req.headers["Authorization"])
        assertEquals("fit", req.form["data_type"])
        assertEquals("1", req.form["trainer"])
        assertEquals("Ride", req.form["sport_type"])
        assertEquals("peloskin-rider-1-1000.fit", req.form["external_id"])
        assertEquals("Recorded with PeloSkin", req.form["description"])
        assertEquals("only_me", req.form["visibility"])
        assertNull(req.form["name"])
        assertEquals("peloskin-rider-1-1000.fit", req.file!!.first)
        assertTrue(req.file!!.second.contentEquals(fit))

        c.upload("rider-1", fit, "y.fit", StravaVisibility.Everyone)
        assertNull(http.sent[1].form["visibility"])
        assertTrue(http.sent.none { it.url.contains("access-1") })
    }

    @Test fun duplicateCountsAsDone() {
        val c = client(FakeHttp(upload(5, error = "peloskin-x.fit duplicate of activity 123")), FakeLinks(fresh))
        assertEquals(UploadResult.Done(123), c.upload("rider-1", fit, "x.fit", StravaVisibility.Everyone))
        val c2 = client(FakeHttp(HttpResponse(200, upload(5, error = "x.fit duplicate of activity 456").body)), FakeLinks(fresh))
        assertEquals(UploadResult.Done(456), c2.check("rider-1", 5))
    }

    @Test fun duplicateWithActivityLinkCountsAsDone() {
        val c = client(FakeHttp(upload(5, error = "x.fit duplicate of <a href='/activities/789'>789</a>")), FakeLinks(fresh))
        assertEquals(UploadResult.Done(789), c.upload("rider-1", fit, "x.fit", StravaVisibility.Everyone))
    }

    @Test fun processingReturnsUploadId() {
        val c = client(FakeHttp(upload(77)), FakeLinks(fresh))
        assertEquals(UploadResult.Processing(77), c.upload("rider-1", fit, "x.fit", StravaVisibility.Everyone))
    }

    @Test fun deletedOnStravaIsPermanent() {
        val c = client(FakeHttp(HttpResponse(200, upload(5, error = "The created activity has been deleted.").body)), FakeLinks(fresh))
        assertEquals(UploadResult.Failed("Deleted on Strava", retry = false), c.check("rider-1", 5))
    }

    @Test fun retryableErrors() {
        for (reply in listOf(HttpResponse(429, "{}"), HttpResponse(503, "oops"), IOException("no route"))) {
            val r = client(FakeHttp(reply), FakeLinks(fresh)).upload("rider-1", fit, "x.fit", StravaVisibility.Everyone)
            assertTrue("$reply -> $r", r is UploadResult.Failed && r.retry)
        }
        val r = client(FakeHttp(HttpResponse(400, """{"message":"Bad Request","errors":[{"field":"file"}]}""")), FakeLinks(fresh))
            .upload("rider-1", fit, "x.fit", StravaVisibility.Everyone)
        assertTrue("$r", r is UploadResult.Failed && !r.retry)
    }

    @Test fun revokedTokenIsUnauthorized() {
        val links = FakeLinks(fresh)
        val http = FakeHttp(HttpResponse(401, """{"message":"Authorization Error"}"""), HttpResponse(400, """{"message":"Bad Request"}"""))
        assertEquals(UploadResult.Unauthorized, client(http, links).upload("rider-1", fit, "x.fit", StravaVisibility.Everyone))
        assertNull(links.get("rider-1"))
        assertEquals("refresh_token", http.sent[1].form["grant_type"])
    }

    @Test fun expiredAccessTokenIsRefreshedOnce() {
        val links = FakeLinks(fresh)
        val http = FakeHttp(HttpResponse(401, "{}"), tokens("access-2", "refresh-2"), upload(8))
        assertEquals(UploadResult.Processing(8), client(http, links).upload("rider-1", fit, "x.fit", StravaVisibility.Everyone))
        assertEquals("Bearer access-2", http.sent[2].headers["Authorization"])
    }

    @Test fun revokeAlwaysClearsTheLink() {
        val links = FakeLinks(fresh)
        val http = FakeHttp(IOException("offline"))
        client(http, links).revoke("rider-1")
        assertNull(links.get("rider-1"))
        val req = http.sent.single()
        assertEquals("https://www.strava.com/oauth/revoke", req.url)
        assertNotNull(req.headers["Authorization"]?.takeIf { it.startsWith("Basic ") })
        // The refresh token, which doesn't expire, revokes the whole grant.
        assertEquals("refresh-1", req.form["token"])
    }

    // ----------------------------------------------------------------- queue

    private val item = QueuedUpload("rider-1", 1_000L)

    @Test fun backoffGrows() {
        var q: QueuedUpload = item
        val waits = (1..5).map {
            q = UploadQueue.after(q, UploadResult.Failed("No internet", retry = true), 10_000L)!!
            q.nextTryAt - 10_000L
        }
        assertEquals(listOf(60_000L, 300_000L, 1_800_000L, 7_200_000L, 7_200_000L), waits)
    }

    @Test fun processingKeepsUploadId() {
        val q = UploadQueue.after(item, UploadResult.Processing(77), 10_000L)!!
        assertEquals(77L, q.uploadId)
        assertEquals(70_000L, q.nextTryAt)
    }

    @Test fun doneAndPermanentFailuresRemove() {
        assertNull(UploadQueue.after(item, UploadResult.Done(5), 0))
        assertNull(UploadQueue.after(item, UploadResult.Failed("Bad file", retry = false), 0))
    }

    @Test fun unauthorizedRemoves() {
        assertNull(UploadQueue.after(item, UploadResult.Unauthorized, 0))
    }

    @Test fun unlinkedRiderDropsItem() {
        val items = listOf(item, QueuedUpload("rider-2", 2_000L))
        assertEquals(listOf(item), UploadQueue.prune(items, setOf("rider-1")))
    }

    @Test fun queueDedupesAndCaps() {
        assertEquals(1, UploadQueue.add(listOf(item), item.copy()).size)
        var q = emptyList<QueuedUpload>()
        for (i in 1..51) q = UploadQueue.add(q, QueuedUpload("rider-1", i.toLong()))
        assertEquals(50, q.size)
        assertTrue(q.none { it.startedAt == 1L })
    }

    @Test fun nextPicksEarliestDue() {
        val a = QueuedUpload("rider-1", 1L, nextTryAt = 500L)
        val b = QueuedUpload("rider-1", 2L, nextTryAt = 100L)
        val later = QueuedUpload("rider-1", 3L, nextTryAt = 5_000L)
        assertEquals(b, UploadQueue.next(listOf(a, b, later), now = 1_000L))
        assertNull(UploadQueue.next(listOf(later), now = 1_000L))
    }

    @Test fun queueJsonRoundTrip() {
        val items = listOf(item, QueuedUpload("rider-2", 2_000L, attempts = 3, uploadId = 77L, nextTryAt = 9_000L))
        assertEquals(items, UploadQueueJson.decode(UploadQueueJson.encode(items)))
        assertEquals(emptyList<QueuedUpload>(), UploadQueueJson.decode("not json"))
    }

    @Test fun statusTextReadsNaturally() {
        assertEquals("Sending to Strava…", stravaStatusText(UploadStatus.Uploading))
        assertEquals("On Strava", stravaStatusText(UploadStatus.Done(1)))
        assertEquals("Strava is busy, will retry", stravaStatusText(UploadStatus.Waiting("Strava is busy")))
        assertEquals("Strava: no internet, will retry", stravaStatusText(UploadStatus.Waiting("No internet")))
        assertEquals("Not sent to Strava · Under 5 min", stravaStatusText(UploadStatus.Skipped("Under 5 min")))
        assertEquals("Reconnect Strava", stravaStatusText(UploadStatus.Failed("Reconnect Strava")))
        assertEquals("Strava: ride data is gone", stravaStatusText(UploadStatus.Failed("Ride data is gone")))
    }
}
