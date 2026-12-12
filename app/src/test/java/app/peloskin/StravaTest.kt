package app.peloskin

import app.peloskin.data.store.SettingsJson
import app.peloskin.data.strava.StravaApp
import app.peloskin.data.strava.StravaLink
import app.peloskin.data.strava.StravaStoreJson
import app.peloskin.domain.Profile
import app.peloskin.domain.RideDetail
import app.peloskin.domain.RideSummary
import app.peloskin.domain.Settings
import app.peloskin.domain.StravaPrefs
import app.peloskin.domain.StravaRules
import app.peloskin.domain.StravaVisibility
import app.peloskin.domain.UploadDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
