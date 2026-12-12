package app.peloskin.domain

/** A ride waiting to go to Strava. [uploadId] is set once Strava has the file and is processing it. */
data class QueuedUpload(
    val profileId: String,
    val startedAt: Long,
    val attempts: Int = 0,
    val uploadId: Long? = null,
    val nextTryAt: Long = 0,
)

/** What the post-ride screen says about a ride's upload. */
sealed interface UploadStatus {
    object Uploading : UploadStatus
    data class Done(val activityId: Long) : UploadStatus
    data class Waiting(val why: String) : UploadStatus
    data class Skipped(val reason: String) : UploadStatus
    data class Failed(val message: String) : UploadStatus
}

/** The rules for the Strava upload queue: what's due, and what happens after each try. */
object UploadQueue {
    /** Waits after each failed try; the last one repeats. */
    val Backoff = listOf(60_000L, 300_000L, 1_800_000L, 7_200_000L)

    /** Most rides kept waiting; the oldest go first. */
    const val Max = 50

    /** How long to wait before checking again on an upload Strava is still processing. */
    private const val ProcessingWaitMs = 60_000L

    /** The item that's been due longest, or null if none are due. */
    fun next(items: List<QueuedUpload>, now: Long): QueuedUpload? =
        items.filter { it.nextTryAt <= now }.minByOrNull { it.nextTryAt }

    /** The item after a try, or null when it's finished with, for better or worse. */
    fun after(item: QueuedUpload, result: UploadResult, now: Long): QueuedUpload? = when (result) {
        is UploadResult.Done, UploadResult.Unauthorized -> null
        is UploadResult.Failed -> if (!result.retry) null else item.copy(
            attempts = item.attempts + 1,
            nextTryAt = now + Backoff[minOf(item.attempts, Backoff.lastIndex)],
        )
        is UploadResult.Processing -> item.copy(uploadId = result.uploadId, nextTryAt = now + ProcessingWaitMs)
    }

    /** Drops rides of riders who aren't connected to Strava any more. */
    fun prune(items: List<QueuedUpload>, linked: Set<String>): List<QueuedUpload> = items.filter { it.profileId in linked }

    /** Adds a ride once, keeping the newest [Max]. */
    fun add(items: List<QueuedUpload>, item: QueuedUpload): List<QueuedUpload> =
        (items.filterNot { it.profileId == item.profileId && it.startedAt == item.startedAt } + item)
            .sortedBy { it.startedAt }
            .takeLast(Max)
}
