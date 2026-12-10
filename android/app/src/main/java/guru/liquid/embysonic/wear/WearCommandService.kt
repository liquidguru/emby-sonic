package guru.liquid.embysonic.wear

import android.content.ComponentName
import androidx.media3.common.MediaItem
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionToken
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import dagger.hilt.android.AndroidEntryPoint
import guru.liquid.embysonic.BuildConfig
import guru.liquid.embysonic.playback.PlaybackController
import guru.liquid.embysonic.playback.SonicPlaybackService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Takes commands from the watch app. The watch never talks to Emby: it asks, and
 * the phone does the work and answers.
 *
 * Lists and playing go through a [MediaBrowser] on our own playback service, the
 * same door Android Auto uses, so the watch and the car always offer the same
 * things and behave the same way.
 *
 * Play services starts this even when the app isn't running. Messages arrive on a
 * background thread, which is held until the reply is sent so the process isn't
 * dropped halfway.
 */
@AndroidEntryPoint
class WearCommandService : WearableListenerService() {

    @Inject lateinit var playback: PlaybackController

    override fun onMessageReceived(event: MessageEvent) {
        val argument = String(event.data)
        when (event.path) {
            PATH_PING -> reply(event, PATH_PONG, BuildConfig.VERSION_NAME)
            PATH_BROWSE -> reply(event, PATH_ITEMS, browse(argument))
            PATH_PLAY -> reply(event, PATH_RESULT, play(argument))
            PATH_NOW -> reply(event, PATH_PLAYING, nowPlaying())
        }
    }

    /** {"parent": id, "items": [...]} or {"parent": id, "error": text}. */
    private fun browse(parentId: String): String {
        val out = JSONObject().put("parent", parentId)
        runCatching {
            withBrowser { browser ->
                val result = browser.getChildren(parentId, 0, MAX_ITEMS, null).await()
                check(result.resultCode == LibraryResult.RESULT_SUCCESS) { "code ${result.resultCode}" }
                val items = JSONArray()
                result.value.orEmpty().forEach { item ->
                    items.put(
                        JSONObject()
                            .put("id", item.mediaId)
                            .put("title", item.mediaMetadata.title?.toString().orEmpty())
                            .put("subtitle", item.mediaMetadata.subtitle?.toString().orEmpty())
                            .put("folder", item.mediaMetadata.isBrowsable == true),
                    )
                }
                out.put("items", items)
            }
        }.onFailure { out.put("error", "Phone couldn't load this list") }
        return out.toString()
    }

    /** {"title", "artist", "playing"} for whatever is loaded, or {} if nothing is. */
    private fun nowPlaying(): String {
        val state = playback.state.value
        val track = state.currentTrack ?: return "{}"
        return JSONObject()
            .put("title", track.title)
            .put("artist", track.artist.orEmpty())
            .put("playing", state.isPlaying)
            .toString()
    }

    /** "ok:<title>" once music is playing, otherwise a message to show. */
    private fun play(mediaId: String): String = runCatching {
        withBrowser { browser ->
            browser.setMediaItem(MediaItem.Builder().setMediaId(mediaId).build())
            browser.prepare()
            browser.play()
            // Report what actually happened, not just that we asked.
            repeat(START_CHECKS) {
                delay(START_CHECK_MS)
                val state = playback.state.value
                if (state.isPlaying) return@withBrowser "ok:${state.currentTrack?.title.orEmpty()}"
            }
            "Phone did not start playing"
        }
    }.getOrElse { "Phone error: ${it.javaClass.simpleName}" }

    private fun <T> withBrowser(block: suspend (MediaBrowser) -> T): T = runBlocking {
        withContext(Dispatchers.Main) {
            withTimeout(BROWSER_TIMEOUT_MS) {
                val token = SessionToken(
                    applicationContext,
                    ComponentName(applicationContext, SonicPlaybackService::class.java),
                )
                val browser = MediaBrowser.Builder(applicationContext, token).buildAsync().await()
                try {
                    block(browser)
                } finally {
                    browser.release()
                }
            }
        }
    }

    private suspend fun <T> ListenableFuture<T>.await(): T = suspendCancellableCoroutine { continuation ->
        addListener(
            {
                runCatching { get() }.fold(continuation::resume, continuation::resumeWithException)
            },
            MoreExecutors.directExecutor(),
        )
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
        const val PATH_BROWSE = "/lw/browse"
        const val PATH_ITEMS = "/lw/items"
        const val PATH_PLAY = "/lw/play"
        const val PATH_RESULT = "/lw/result"
        const val PATH_NOW = "/lw/now"
        const val PATH_PLAYING = "/lw/playing"
        const val MAX_ITEMS = 200
        const val START_CHECKS = 20
        const val START_CHECK_MS = 500L
        const val BROWSER_TIMEOUT_MS = 30_000L
        const val REPLY_TIMEOUT_S = 10L
    }
}
