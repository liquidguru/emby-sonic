package guru.liquid.embysonic.wear

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import guru.liquid.embysonic.playback.PlaybackController
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Tells the watch app what is playing, so it can show its ongoing activity while
 * it is closed. With no watch paired, these small writes go nowhere.
 *
 * Playing is repeated every [REMINDER_MS]: the watch drops its icon when the
 * reminders stop, which covers this app being killed or the phone going out of range.
 */
class WatchStatePublisher(context: Context, private val playback: PlaybackController) {

    private val data = Wearable.getDataClient(context.applicationContext)

    private data class Now(val playing: Boolean, val title: String, val artist: String)

    /** Tells the watch a resume from a reminder: its own media icon is new each time. */
    private var startedAt = 0L
    private var wasPlaying = false

    /** With a song but not playing means paused; with no song, nothing is loaded. */
    suspend fun run() {
        playback.state
            .map { state ->
                Now(state.isPlaying, state.currentTrack?.title.orEmpty(), state.currentTrack?.artist.orEmpty())
            }
            .distinctUntilChanged()
            .collectLatest { now ->
                if (now.playing && !wasPlaying) startedAt = System.currentTimeMillis()
                wasPlaying = now.playing
                // A song change or a rebuffer is not a pause.
                if (!now.playing) delay(SETTLE_MS)
                publish(now)
                while (now.playing) {
                    delay(REMINDER_MS)
                    publish(now)
                }
            }
    }

    fun stopped() = publish(NOTHING)

    private fun publish(now: Now) {
        runCatching {
            val request = PutDataMapRequest.create(PATH_STATE)
            request.dataMap.putBoolean("playing", now.playing)
            request.dataMap.putString("title", now.title)
            request.dataMap.putString("artist", now.artist)
            request.dataMap.putLong("start", startedAt)
            // An unchanged item isn't delivered, and a reminder has to be.
            request.dataMap.putLong("at", System.currentTimeMillis())
            data.putDataItem(request.asPutDataRequest().setUrgent())
                .addOnFailureListener { Log.d(TAG, "Watch not told: ${it.message}") }
        }.onFailure { Log.d(TAG, "Watch not told: ${it.message}") }
    }

    private companion object {
        const val TAG = "WatchState"
        val NOTHING = Now(false, "", "")
        const val PATH_STATE = "/lw/state"
        const val SETTLE_MS = 3_000L
        const val REMINDER_MS = 5 * 60_000L
    }
}
