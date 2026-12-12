package app.peloskin

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.peloskin.data.store.SettingsStore
import app.peloskin.domain.BikeSample
import app.peloskin.domain.RideTracker

/**
 * Debug builds only: saves a made-up ride for the active rider, as if it had just ended, so
 * Strava uploads can be tested without a bike (demo rides are never saved, so they can't).
 *
 *     adb shell am broadcast -a app.peloskin.debug.TEST_RIDE -n app.peloskin/.DebugRideReceiver \
 *         --ei minutes 6 --ez hr true
 */
class DebugRideReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        SettingsStore.init(context)
        val minutes = intent.getIntExtra("minutes", 6).coerceIn(1, 120)
        val hr = intent.getBooleanExtra("hr", false)
        val rider = SettingsStore.settings.value.active
        val seconds = minutes * 60
        val tracker = RideTracker(
            wallClock = { System.currentTimeMillis() - seconds * 1000L },
            ftp = { rider.ftp },
            maxHr = { rider.maxHr },
            onRideFinished = { ride, detail -> SettingsStore.recordRide(ride, detail) },
        )
        for (s in 0..seconds) {
            // One-minute intervals between 150 and 250 W.
            val watts = if ((s / 60) % 2 == 0) 150f else 250f
            if (hr) tracker.onHeartRate(120 + s * 45 / seconds)
            tracker.onSample(s * 1000L, BikeSample(watts, 85f, 40f, 18f))
        }
        tracker.finish()
    }
}
