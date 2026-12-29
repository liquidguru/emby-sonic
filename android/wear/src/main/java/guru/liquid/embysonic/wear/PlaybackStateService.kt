package guru.liquid.embysonic.wear

import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.WearableListenerService

/**
 * Keeps the ongoing activity true while the watch app is closed. The phone writes
 * what it is playing to [PATH_STATE], and repeats it every few minutes.
 */
class PlaybackStateService : WearableListenerService() {

    override fun onDataChanged(events: DataEventBuffer) {
        events.filter { it.dataItem.uri.path == PATH_STATE }.forEach { event ->
            if (event.type == DataEvent.TYPE_DELETED) {
                PlayingActivity.hide(this)
                return@forEach
            }
            val data = DataMapItem.fromDataItem(event.dataItem).dataMap
            val state = PhoneState(
                title = data.getString("title").orEmpty(),
                artist = data.getString("artist").orEmpty(),
                playing = data.getBoolean("playing"),
                start = data.getLong("start"),
            )
            PlayingActivity.update(this, state, ageMs = System.currentTimeMillis() - data.getLong("at"))
            // Our own thread, not the main one: stay alive until a start is up.
            if (state.playing) Thread.sleep(PlayingActivity.START_WAIT_MS + 200)
        }
    }

    private companion object {
        const val PATH_STATE = "/lw/state"
    }
}
