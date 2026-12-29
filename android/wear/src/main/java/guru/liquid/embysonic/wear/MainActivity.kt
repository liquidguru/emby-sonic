package guru.liquid.embysonic.wear

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.ScalingLazyListState
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import org.json.JSONObject

/** One row: a folder to open, or something the phone can play. */
data class Entry(val id: String, val title: String, val subtitle: String, val folder: Boolean)

/** A list on screen. [entries] is null while the phone is being asked. */
data class Screen(
    val id: String,
    val title: String,
    val entries: List<Entry>? = null,
    val message: String? = null,
)

/** What the phone has loaded, however it was started. */
data class NowPlaying(val title: String, val artist: String, val playing: Boolean)

/**
 * A remote for liquidWave on the phone: pick something here, it plays there, and
 * the watch's own media controls take over. The lists are the ones the phone
 * builds for Android Auto; only the first screen is fixed here.
 */
class MainActivity : ComponentActivity(), MessageClient.OnMessageReceivedListener {

    private val screens = mutableStateListOf(home())
    private var phoneId: String? = null

    /** Shown over the list while something is being started, or after it failed. */
    private var status by mutableStateOf<String?>(null)
    private var starting by mutableStateOf(false)
    private var nowPlaying by mutableStateOf<NowPlaying?>(null)
    private var continueWhenReady = false

    /** Scroll position of each open list, so going back lands where you were. */
    private val listStates = mutableMapOf<String, ScalingLazyListState>()

    private val handler = Handler(Looper.getMainLooper())
    private val noAnswer = Runnable { fail("No answer from phone") }

    /** Keeps the Now playing row current while the app is on screen. */
    private val askNowPlaying = object : Runnable {
        override fun run() {
            phoneId?.let {
                Wearable.getMessageClient(this@MainActivity).sendMessage(it, NOW, ByteArray(0))
            }
            handler.postDelayed(this, NOW_REFRESH_MS)
        }
    }

    private val askForNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            startedTitle?.let { showStarted(it) }
        }

    /** What was just started, while the permission question is in front of it. */
    private var startedTitle: String? = null
    private var askedForNotifications = false

    /** Answers from the phone can arrive after the app has left the screen. */
    private var onScreen = false

    /** "Not playing" answers in a row: a single one may just be a rebuffer. */
    private var quietAnswers = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            takeWatchFaceTap(intent)
            takeTileRequest(intent)
        }
        setContent {
            MaterialTheme {
                AppScaffold {
                    BackHandler(enabled = screens.size > 1 || status != null) { back() }
                    val screen = screens.last()
                    val message = status
                    if (message != null) {
                        Notice(message, busy = starting)
                    } else {
                        val place = "${screens.size}:${screen.id}"
                        key(place) {
                            ScreenList(screen, listStates.getOrPut(place) { ScalingLazyListState() })
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeWatchFaceTap(intent)
        takeTileRequest(intent)
    }

    /**
     * The icon on the watch face: straight to pause and skip, with our own first
     * screen, and its Now playing row, left behind them.
     */
    private fun takeWatchFaceTap(intent: Intent?) {
        if (intent?.action != ACTION_NOW_PLAYING) return
        while (screens.size > 1) screens.removeAt(screens.lastIndex)
        openMediaControls()
    }

    /**
     * Without this permission the watch hides the icon that leads back here. Asked
     * once music is playing, however it was started. True if the question is up.
     */
    private fun askToShowPlaying(): Boolean {
        if (askedForNotifications || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) return false
        askedForNotifications = true
        askForNotifications.launch(permission)
        return true
    }

    private fun showStarted(title: String) {
        startedTitle = null
        PlayingActivity.update(this, PhoneState(title, "", playing = true))
        openMediaControls()
    }

    /** The tile's Continue button opens the app and asks for this straight away. */
    private fun takeTileRequest(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_CONTINUE, false) != true) return
        intent.removeExtra(EXTRA_CONTINUE)
        while (screens.size > 1) screens.removeAt(screens.lastIndex)
        continueWhenReady = true
        starting = true
        status = "Continue listening"
    }

    @androidx.compose.runtime.Composable
    private fun ScreenList(screen: Screen, listState: ScalingLazyListState) {
        ScreenScaffold(scrollState = listState) { padding ->
            ScalingLazyColumn(
                modifier = Modifier.fillMaxSize(),
                state = listState,
                contentPadding = padding,
            ) {
                item { ListHeader { Text(screen.title) } }
                val current = nowPlaying.takeIf { screen.id == HOME }
                if (current != null) item { NowPlayingButton(current) }
                val entries = screen.entries
                when {
                    screen.message != null -> item {
                        Text(screen.message, Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                    }
                    entries == null -> item { CircularProgressIndicator() }
                    entries.isEmpty() -> item {
                        Text("Nothing here yet", Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                    }
                    else -> items(entries.size) { index ->
                        val entry = entries[index]
                        Button(
                            onClick = { choose(entry) },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.filledTonalButtonColors(),
                            secondaryLabel = entry.subtitle.takeIf { it.isNotBlank() }?.let { text ->
                                { Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            },
                        ) { Text(entry.title, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    }
                }
            }
        }
    }

    @androidx.compose.runtime.Composable
    private fun NowPlayingButton(current: NowPlaying) {
        Button(
            onClick = { openMediaControls() },
            modifier = Modifier.fillMaxWidth(),
            secondaryLabel = {
                val detail = listOf(current.title, current.artist).filter { it.isNotBlank() }
                Text(detail.joinToString(" · "), maxLines = 2, overflow = TextOverflow.Ellipsis)
            },
        ) { Text(if (current.playing) "Now playing" else "Paused") }
    }

    @androidx.compose.runtime.Composable
    private fun Notice(message: String, busy: Boolean) {
        val listState = rememberScalingLazyListState()
        ScreenScaffold(scrollState = listState) { padding ->
            ScalingLazyColumn(
                modifier = Modifier.fillMaxSize(),
                state = listState,
                contentPadding = padding,
            ) {
                if (busy) item { CircularProgressIndicator() }
                item { Text(message, Modifier.fillMaxWidth(), textAlign = TextAlign.Center) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        onScreen = true
        Wearable.getMessageClient(this).addListener(this)
        findPhone()
    }

    override fun onPause() {
        onScreen = false
        Wearable.getMessageClient(this).removeListener(this)
        handler.removeCallbacks(noAnswer)
        handler.removeCallbacks(askNowPlaying)
        starting = false
        status = null
        super.onPause()
    }

    private fun findPhone() {
        Wearable.getCapabilityClient(this)
            .getCapability("liquidwave_phone", CapabilityClient.FILTER_REACHABLE)
            .addOnSuccessListener { info ->
                if (!onScreen) return@addOnSuccessListener
                val node = info.nodes.firstOrNull { it.isNearby } ?: info.nodes.firstOrNull()
                phoneId = node?.id
                if (node == null) {
                    nowPlaying = null
                    status = "Phone not reachable, or it needs the latest liquidWave"
                } else {
                    handler.removeCallbacks(askNowPlaying)
                    askNowPlaying.run()
                    if (continueWhenReady) {
                        continueWhenReady = false
                        choose(Entry("auto:continue", "Continue listening", "", folder = false))
                    }
                    // A reply may have been missed while the screen was off.
                    val current = screens.last()
                    if (current.id != HOME && current.entries == null) load(current.id)
                }
            }
            .addOnFailureListener { status = "Watch link unavailable" }
    }

    private fun choose(entry: Entry) {
        if (entry.folder) {
            listStates.remove("${screens.size + 1}:${entry.id}")   // a newly opened list starts at the top
            screens.add(Screen(entry.id, entry.title))
            load(entry.id)
        } else {
            starting = true
            status = "Starting ${entry.title}"
            send(PLAY, entry.id)
        }
    }

    private fun back() {
        handler.removeCallbacks(noAnswer)
        if (status != null) {
            starting = false
            status = null
        } else if (screens.size > 1) {
            screens.removeAt(screens.lastIndex)
        }
    }

    private fun load(id: String) = send(BROWSE, id)

    private fun send(path: String, argument: String) {
        val node = phoneId ?: return fail("Phone not reachable")
        handler.removeCallbacks(noAnswer)
        handler.postDelayed(noAnswer, ANSWER_TIMEOUT_MS)
        Wearable.getMessageClient(this)
            .sendMessage(node, path, argument.toByteArray())
            .addOnFailureListener { fail("Could not reach phone") }
    }

    private fun fail(message: String) {
        handler.removeCallbacks(noAnswer)
        starting = false
        status = message
        // Don't leave a list spinning behind the message.
        val current = screens.last()
        if (current.id != HOME && current.entries == null) screens.removeAt(screens.lastIndex)
    }

    override fun onMessageReceived(event: MessageEvent) {
        val text = String(event.data)
        when (event.path) {
            "/lw/items" -> showItems(text)
            "/lw/playing" -> showNowPlaying(text)
            "/lw/result" -> {
                handler.removeCallbacks(noAnswer)
                if (!starting) return
                starting = false
                if (text.startsWith("ok:")) {
                    status = null
                    startedTitle = text.removePrefix("ok:")
                    if (!askToShowPlaying()) showStarted(text.removePrefix("ok:"))
                } else {
                    status = text
                }
            }
        }
    }

    private fun showNowPlaying(json: String) {
        val reply = runCatching { JSONObject(json) }.getOrNull() ?: return
        val title = reply.optString("title")
        nowPlaying = if (title.isBlank()) {
            null
        } else {
            NowPlaying(title, reply.optString("artist"), reply.optBoolean("playing"))
        }
        if (reply.optBoolean("playing")) {
            quietAnswers = 0
            askToShowPlaying()
            PlayingActivity.update(this, PhoneState(title, reply.optString("artist"), playing = true))
        } else if (++quietAnswers >= 2) {
            PlayingActivity.update(this, PhoneState(title, reply.optString("artist"), playing = false))
        }
    }

    private fun showItems(json: String) {
        val reply = runCatching { JSONObject(json) }.getOrNull() ?: return
        val index = screens.indexOfLast { it.id == reply.optString("parent") }
        if (index < 0) return
        handler.removeCallbacks(noAnswer)
        val items = reply.optJSONArray("items")
        screens[index] = screens[index].copy(
            entries = (0 until (items?.length() ?: 0)).map { i ->
                val item = items!!.getJSONObject(i)
                Entry(
                    id = item.getString("id"),
                    title = item.optString("title"),
                    subtitle = item.optString("subtitle"),
                    folder = item.optBoolean("folder"),
                )
            },
            message = reply.optString("error").takeIf { it.isNotBlank() },
        )
    }

    /** The watch's built-in player: play, skip, volume, Stop and Up next. */
    private fun openMediaControls() {
        runCatching {
            startActivity(
                Intent("com.google.android.wearable.action.MEDIA_CONTROLS")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { status = "Playing on your phone" }
    }

    private fun home() = Screen(
        id = HOME,
        title = "liquidWave",
        entries = listOf(
            Entry("auto:continue", "Continue listening", "", folder = false),
            Entry("auto:recent", "Recent plays", "", folder = true),
            Entry("auto:playlists", "Playlists", "", folder = true),
            Entry("auto:mixes", "Sonic Mixes", "", folder = true),
            Entry("auto:stations", "Stations", "", folder = true),
            Entry("auto:audiobooks", "Audiobooks", "", folder = true),
        ),
    )

    companion object {
        const val EXTRA_CONTINUE = "continue"
        const val ACTION_NOW_PLAYING = "guru.liquid.embysonic.wear.NOW_PLAYING"
        private const val HOME = "home"
        private const val BROWSE = "/lw/browse"
        private const val PLAY = "/lw/play"
        private const val NOW = "/lw/now"
        private const val NOW_REFRESH_MS = 5_000L
        private const val ANSWER_TIMEOUT_MS = 25_000L
    }
}
