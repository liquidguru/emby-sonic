package guru.liquid.embysonic.wear

import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import dagger.hilt.android.AndroidEntryPoint
import guru.liquid.embysonic.BuildConfig
import guru.liquid.embysonic.playback.PlaybackController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * Takes commands from the watch app. The watch never talks to Emby: it asks, and
 * the phone does the work and answers.
 *
 * Play services starts this even when the app isn't running. Messages arrive on a
 * background thread, which is held until the reply is sent so the process isn't
 * dropped halfway.
 */
@AndroidEntryPoint
class WearCommandService : WearableListenerService() {

    @Inject lateinit var playback: PlaybackController

    override fun onMessageReceived(event: MessageEvent) {
        when (event.path) {
            PATH_PING -> reply(event, PATH_PONG, BuildConfig.VERSION_NAME)
            PATH_CONTINUE -> reply(event, PATH_RESULT, continueListening())
        }
    }

    private fun continueListening(): String = runBlocking {
        runCatching {
            withContext(Dispatchers.Main) {
                if (!playback.continueListening()) return@withContext "Nothing to resume"
                // Report what actually happened, not just that we asked.
                repeat(START_CHECKS) {
                    delay(START_CHECK_MS)
                    val state = playback.state.value
                    if (state.isPlaying) {
                        return@withContext "Playing: ${state.currentTrack?.title.orEmpty()}"
                    }
                }
                "Phone did not start playing"
            }
        }.getOrElse { "Phone error: ${it.javaClass.simpleName}" }
    }

    private fun reply(event: MessageEvent, path: String, text: String) {
        runCatching {
            Tasks.await(
                Wearable.getMessageClient(this).sendMessage(event.sourceNodeId, path, text.toByteArray()),
                REPLY_TIMEOUT_S,
                TimeUnit.SECONDS,
            )
        }
    }

    private companion object {
        const val PATH_PING = "/lw/ping"
        const val PATH_PONG = "/lw/pong"
        const val PATH_CONTINUE = "/lw/continue"
        const val PATH_RESULT = "/lw/result"
        const val START_CHECKS = 16
        const val START_CHECK_MS = 500L
        const val REPLY_TIMEOUT_S = 10L
    }
}
