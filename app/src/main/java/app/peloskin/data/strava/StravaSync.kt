package app.peloskin.data.strava

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import androidx.core.util.AtomicFile
import app.peloskin.data.store.FinishedRide
import app.peloskin.data.store.SettingsStore
import app.peloskin.domain.QueuedUpload
import app.peloskin.domain.RideDetail
import app.peloskin.domain.RideSummary
import app.peloskin.domain.StravaRules
import app.peloskin.domain.UploadDecision
import app.peloskin.domain.UploadQueue
import app.peloskin.domain.UploadResult
import app.peloskin.domain.UploadStatus
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

object UploadQueueJson {
    fun encode(items: List<QueuedUpload>): String = JSONArray(items.map { q ->
        JSONObject().apply {
            put("profileId", q.profileId)
            put("startedAt", q.startedAt)
            put("attempts", q.attempts)
            q.uploadId?.let { put("uploadId", it) }
            put("nextTryAt", q.nextTryAt)
        }
    }).toString()

    fun decode(text: String): List<QueuedUpload> = try {
        val a = JSONArray(text)
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            QueuedUpload(
                o.getString("profileId"), o.getLong("startedAt"), o.optInt("attempts"),
                if (o.has("uploadId")) o.getLong("uploadId") else null, o.optLong("nextTryAt"),
            )
        }
    } catch (e: Exception) {
        emptyList()
    }
}

/**
 * Sends finished rides to Strava in the background. Rides wait in a queue saved in app
 * storage, so a ride finished offline, or while Strava is down, goes up later; the queue is
 * tried again when the network comes back and whenever the skin starts.
 */
object StravaSync {
    private const val Tag = "PeloSkin"
    private const val PollMs = 2_000L
    private const val Polls = 30

    private lateinit var file: File
    private lateinit var client: StravaClient
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val lock = Any()
    private var queue: List<QueuedUpload> = emptyList()

    // Rides finished since the app started, so the first try doesn't wait for files to be written.
    private val recent = ConcurrentHashMap<Long, FinishedRide>()

    private val _status = MutableStateFlow<Map<Long, UploadStatus>>(emptyMap())

    /** Upload status by the ride's start time, for rides finished since the app started. */
    val status: StateFlow<Map<Long, UploadStatus>> = _status

    @Synchronized
    fun init(context: Context) {
        if (::file.isInitialized) return
        val app = context.applicationContext
        file = File(app.filesDir, "strava-queue.json")
        queue = if (file.exists()) {
            UploadQueueJson.decode(runCatching { AtomicFile(file).readFully().decodeToString() }.getOrDefault(""))
        } else {
            emptyList()
        }
        client = StravaClient(UrlHttp, { StravaStore.app.value }, { System.currentTimeMillis() / 1000 }, StravaStore, StravaHosts.forApp(app))
        runCatching {
            app.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = kick()
            })
        }.onFailure { Log.w(Tag, "Can't watch the network", it) }
        scope.launch { work() }
    }

    /** The client, for signing in and out from settings. */
    fun client(): StravaClient = client

    /** Queues a just-saved ride if its rider sends rides to Strava. */
    fun rideSaved(f: FinishedRide) {
        if (!::file.isInitialized) return
        val prefs = SettingsStore.settings.value.profiles.firstOrNull { it.id == f.profileId }?.strava ?: return
        when (val d = StravaRules.decide(f.profileId, prefs, StravaStore.link(f.profileId) != null, f.ride, f.detail)) {
            is UploadDecision.Skip -> if (d.shortRide) setStatus(f.ride.startedAt, UploadStatus.Skipped(d.reason))
            UploadDecision.Upload -> {
                recent[f.ride.startedAt] = f
                setStatus(f.ride.startedAt, UploadStatus.Uploading)
                synchronized(lock) { queue = UploadQueue.add(queue, QueuedUpload(f.profileId, f.ride.startedAt)) }
                scope.launch { save() }
                kick()
            }
        }
    }

    /** Tries the queue now, rather than waiting for the next retry. */
    fun kick() {
        synchronized(lock) { queue = queue.map { it.copy(nextTryAt = 0) } }
        wake.trySend(Unit)
    }

    private suspend fun work() {
        while (true) {
            val now = System.currentTimeMillis()
            var pruned = false
            val item = synchronized(lock) {
                val kept = UploadQueue.prune(queue, StravaStore.links.value.keys)
                pruned = kept.size != queue.size
                queue = kept
                UploadQueue.next(queue, now)
            }
            if (pruned) save()
            if (item == null) {
                val soonest = synchronized(lock) { queue.minOfOrNull { it.nextTryAt } }
                if (soonest == null) wake.receive() else withTimeoutOrNull((soonest - now).coerceAtLeast(1_000)) { wake.receive() }
                continue
            }
            runCatching { send(item) }.onFailure {
                Log.w(Tag, "Strava upload", it)
                finish(item, UploadResult.Failed("Something went wrong", retry = true))
            }
        }
    }

    private suspend fun send(item: QueuedUpload) {
        setStatus(item.startedAt, UploadStatus.Uploading)
        var result = if (item.uploadId != null) {
            client.check(item.profileId, item.uploadId)
        } else {
            val (ride, detail) = rideOf(item) ?: return finish(item, null)
            val prefs = SettingsStore.settings.value.profiles.firstOrNull { it.id == item.profileId }?.strava
                ?: return finish(item, null)
            val externalId = "peloskin-${item.profileId}-${item.startedAt}.fit"
            client.upload(item.profileId, FitWriter.activity(ride, detail), externalId, prefs.visibility)
        }
        var current = item
        var polls = 0
        while (result is UploadResult.Processing && polls++ < Polls) {
            // Remember the upload, so a restart checks on it instead of sending it again.
            current = current.copy(uploadId = result.uploadId)
            replace(current)
            delay(PollMs)
            result = client.check(item.profileId, result.uploadId)
        }
        finish(current, result)
    }

    /** The ride and its per-second data, from memory or from what was saved. */
    private fun rideOf(item: QueuedUpload): Pair<RideSummary, RideDetail>? {
        recent[item.startedAt]?.let { f -> f.detail?.let { return f.ride to it } }
        val ride = SettingsStore.settings.value.profiles.firstOrNull { it.id == item.profileId }
            ?.rides?.firstOrNull { it.startedAt == item.startedAt } ?: return null
        val detail = SettingsStore.loadDetail(item.profileId, item.startedAt)?.takeIf { it.hasStreams } ?: return null
        return ride to detail
    }

    /** Records how a try went. A null [result] means the ride itself is gone. */
    private fun finish(item: QueuedUpload, result: UploadResult?) {
        val now = System.currentTimeMillis()
        val next = result?.let { UploadQueue.after(item, it, now) }
        synchronized(lock) {
            queue = queue.filterNot { it.profileId == item.profileId && it.startedAt == item.startedAt } + listOfNotNull(next)
        }
        save()
        setStatus(item.startedAt, when (result) {
            null -> UploadStatus.Failed("Ride data is gone")
            is UploadResult.Done -> UploadStatus.Done(result.activityId)
            is UploadResult.Processing -> UploadStatus.Uploading
            is UploadResult.Failed -> if (result.retry) UploadStatus.Waiting(result.message) else UploadStatus.Failed(result.message)
            UploadResult.Unauthorized -> UploadStatus.Failed("Reconnect Strava")
        })
        if (next == null) recent.remove(item.startedAt)
    }

    private fun replace(new: QueuedUpload) {
        synchronized(lock) { queue = queue.map { if (it.profileId == new.profileId && it.startedAt == new.startedAt) new else it } }
        save()
    }

    private fun setStatus(startedAt: Long, s: UploadStatus) {
        _status.value = _status.value + (startedAt to s)
    }

    /** Writes the queue as it is now. One write at a time, so an older copy can't land last. */
    @Synchronized
    private fun save() {
        val text = synchronized(lock) { UploadQueueJson.encode(queue) }
        val atomic = AtomicFile(file)
        val out = atomic.startWrite()
        try {
            out.write(text.toByteArray())
            atomic.finishWrite(out)
        } catch (e: Exception) {
            atomic.failWrite(out)
            Log.w(Tag, "Could not save the Strava queue", e)
        }
    }
}
