package app.peloskin.domain

/** Who sees a rider's uploaded rides. Everyone leaves it to the rider's Strava privacy settings. */
enum class StravaVisibility(val label: String, val formValue: String?) {
    Everyone("Everyone", null),
    Followers("Followers", "followers_only"),
    OnlyMe("Only me", "only_me"),
}

/** A rider's Strava upload settings. Their sign-in lives elsewhere, out of the backup. */
data class StravaPrefs(
    /** Don't upload rides shorter than [minMinutes]. */
    val skipShort: Boolean = true,
    val minMinutes: Int = 5,
    val visibility: StravaVisibility = StravaVisibility.Everyone,
)

sealed interface UploadDecision {
    object Upload : UploadDecision

    /** [shortRide] is true when the rider's own short-ride setting skipped it, which is worth telling them. */
    data class Skip(val reason: String, val shortRide: Boolean = false) : UploadDecision
}

/** How an upload, or a check on one, went. */
sealed interface UploadResult {
    data class Done(val activityId: Long) : UploadResult
    data class Processing(val uploadId: Long) : UploadResult
    data class Failed(val message: String, val retry: Boolean) : UploadResult

    /** Strava no longer accepts the rider's sign-in; they need to connect again. */
    object Unauthorized : UploadResult
}

object StravaRules {
    val MinMinutesRange = 1..30

    /** Whether a finished ride goes to Strava. */
    fun decide(profileId: String, prefs: StravaPrefs, linked: Boolean, ride: RideSummary, detail: RideDetail?): UploadDecision = when {
        profileId == DemoProfileId -> UploadDecision.Skip("Demo ride")
        !linked -> UploadDecision.Skip("Strava isn't connected")
        detail == null || !detail.hasStreams -> UploadDecision.Skip("No ride data to send")
        prefs.skipShort && ride.durationSec < prefs.minMinutes * 60 -> UploadDecision.Skip("Under ${prefs.minMinutes} min", shortRide = true)
        else -> UploadDecision.Upload
    }

    /** The profile id demo rides are shown under. */
    const val DemoProfileId = "demo"
}
