package guru.liquid.embysonic.playback

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaMetadata as PlatformMediaMetadata
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.cast.CastPlayer
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionToken
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.graphics.drawable.toBitmap
import java.io.File
import coil.imageLoader
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.google.common.util.concurrent.ListenableFuture
import dagger.hilt.android.qualifiers.ApplicationContext
import guru.liquid.embysonic.BuildConfig
import guru.liquid.embysonic.MainActivity
import guru.liquid.embysonic.data.coordinator.CoordinatorApi
import guru.liquid.embysonic.data.coordinator.bufferedCoordinatorTrackCount
import guru.liquid.embysonic.data.coordinator.dto.LoudnessRequestDto
import guru.liquid.embysonic.data.coordinator.dto.TrackEdgesDto
import guru.liquid.embysonic.data.coordinator.dto.ArtistMixRequestDto
import guru.liquid.embysonic.data.coordinator.dto.QueueInjectRequestDto
import guru.liquid.embysonic.data.download.DownloadProgressStore
import guru.liquid.embysonic.data.download.DownloadStore
import guru.liquid.embysonic.data.emby.ContentKind
import guru.liquid.embysonic.data.emby.EmbyApi
import guru.liquid.embysonic.data.emby.LibraryItem
import guru.liquid.embysonic.data.emby.LibraryRepository
import guru.liquid.embysonic.data.emby.dto.PlaybackReportDto
import guru.liquid.embysonic.data.emby.dto.UserDataUpdateDto
import guru.liquid.embysonic.data.recent.RecentPlay
import guru.liquid.embysonic.data.recent.RecentPlaysRepository
import guru.liquid.embysonic.data.session.HelperLatencyStore
import guru.liquid.embysonic.data.session.PersistedSession
import guru.liquid.embysonic.data.session.PersistedTrack
import guru.liquid.embysonic.data.session.PlaybackSessionStore
import guru.liquid.embysonic.data.settings.SettingsRepository
import guru.liquid.embysonic.data.settings.ThemeChoice
import guru.liquid.embysonic.widget.NowPlayingWidget
import guru.liquid.embysonic.widget.WidgetPalettes
import guru.liquid.embysonic.widget.WidgetTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random
import javax.inject.Inject
import javax.inject.Singleton

@OptIn(UnstableApi::class)
@Singleton
class PlaybackController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val embyApi: EmbyApi,
    private val settings: SettingsRepository,
    private val audioEffects: AudioEffectsController,
    private val recentPlays: RecentPlaysRepository,
    private val prefetchCache: OfflinePrefetchCache,
    private val coordinator: CoordinatorApi,
    private val library: LibraryRepository,
    private val sessionStore: PlaybackSessionStore,
    private val helperLatencyStore: HelperLatencyStore,
    private val downloadStore: DownloadStore,
    private val downloadProgress: DownloadProgressStore,
    private val errorLog: PlaybackErrorLog,
) {
    private val httpDataSourceFactory = DefaultHttpDataSource.Factory()
        .setUserAgent("liquidWave/${BuildConfig.VERSION_NAME}")
    private val dataSourceFactory = DefaultDataSource.Factory(context, httpDataSourceFactory)

    private val mediaAudioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    // Platform (not Media3) attributes, only used to ask which device media audio
    // is currently routed to — see currentAudioRouteKey.
    private val platformMediaAttributes = android.media.AudioAttributes.Builder()
        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    // The primary player's audio session — what the Equalizer and any external
    // effects app attach to.
    private val sharedAudioSessionId: Int = audioManager.generateAudioSessionId()

    // The crossfade helper gets its OWN session, NOT the primary's.
    //
    // They used to share one, so a single Equalizer covered both. But when the
    // primary jumps to the next track it rebuilds its AudioTrack, and Android
    // reconfigures the whole session's effect chain — interrupting every track
    // in that session, including the helper playing the outgoing song. That was
    // an audible dip at the exact moment of every transition (proved by it
    // vanishing with the EQ switched off). Isolating the sessions removes the
    // interference; AudioEffectsController mirrors the EQ onto this one so the
    // outgoing track still gets EQ through a blend.
    private val helperAudioSessionId: Int = audioManager.generateAudioSessionId()

    // Per-track volume normalisation. Each player gets its own gain processor in
    // its audio sink so the primary (incoming track) and the crossfade helper
    // (outgoing track) can be normalised to their own levels independently.
    private val mainGain = GainAudioProcessor()
    private val fadeGain = GainAudioProcessor()

    /** A renderers factory whose audio sink runs [gain] in its processing chain. */
    private fun audioRenderersFactory(gain: GainAudioProcessor): RenderersFactory =
        object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink =
                DefaultAudioSink.Builder(context)
                    .setAudioProcessors(arrayOf<AudioProcessor>(gain))
                    .build()
        }

    val player: ExoPlayer = ExoPlayer.Builder(context)
        .setRenderersFactory(audioRenderersFactory(mainGain))
        .setMediaSourceFactory(DefaultMediaSourceFactory(context).setDataSourceFactory(dataSourceFactory))
        .setAudioAttributes(mediaAudioAttributes, /* handleAudioFocus= */ true)
        .setHandleAudioBecomingNoisy(true)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .build()
        .also { it.audioSessionId = sharedAudioSessionId }

    // Secondary player used only to play the OUTGOING track's tail during a
    // crossfade, so the primary can advance to the next track early. Created
    // on demand for each crossfade and fully RELEASED when the blend ends, so
    // normal single-track playback never holds a second decoder (which can
    // exhaust codec resources on constrained devices). It must NOT handle audio
    // focus — both players are meant to sound at once during a blend, and a
    // focus-handling helper would silence the primary.
    private var fadePlayer: ExoPlayer? = null

    /** The crossfade helper, created (with its listener) if it doesn't exist yet. */
    private fun fadePlayerInstance(): ExoPlayer =
        fadePlayer ?: ExoPlayer.Builder(context)
            .setRenderersFactory(audioRenderersFactory(fadeGain))
            .setMediaSourceFactory(DefaultMediaSourceFactory(context).setDataSourceFactory(dataSourceFactory))
            .setAudioAttributes(mediaAudioAttributes, /* handleAudioFocus= */ false)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
            .also { it.audioSessionId = helperAudioSessionId }
            .also { secondary ->
                secondary.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        fadePlayerReady = playbackState == Player.STATE_READY
                        Log.d(TAG, "Crossfade helper state=$playbackState ready=$fadePlayerReady")
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        fadePlayerReady = false
                        Log.w(TAG, "Crossfade helper failed", error)
                    }
                })
                fadePlayer = secondary
                // Mirror the EQ onto the helper's own session — the outgoing
                // track would otherwise lose EQ for the length of a blend.
                audioEffects.attachHelper(helperAudioSessionId)
            }

    /** Stop and fully release the crossfade helper so it holds no decoder. */
    private fun releaseFadePlayer() {
        // Drop the mirrored EQ first: releasing an effect after its session's
        // player is gone is pointless, and leaking one would stack up an
        // Equalizer per blend.
        audioEffects.detachHelper()
        fadePlayer?.release()
        fadePlayer = null
        fadePlayerReady = false
    }

    @Volatile
    private var crossfadeInProgress = false
    @Volatile
    private var crossfadeArmed = false
    @Volatile
    private var fadePlayerReady = false
    private var crossfadeArmedIndex = -1
    // The blend end the armed helper was positioned for. Kept until the blend is
    // over or cancelled, so edges arriving meanwhile can't shift the fire time.
    private var crossfadeArmedBlendEndMs = 0L
    private var crossfadeTargetIndex = -1
    // Log a transcode-skip once per queue index, not every poll.
    private var transcodeSkipLoggedIndex = -1
    // Same throttle for the other crossfade-skip reasons, which were previously silent.
    private var crossfadeSkipLoggedIndex = -1
    private var crossfadeSkipLoggedReason: String? = null
    private var crossfadeJob: Job? = null
    // Precisely-timed fire scheduled once the helper's tail is buffered; non-null
    // means a fire is pending (or ran) for the armed index.
    private var crossfadeFireJob: Job? = null

    // How long after play() the helper actually starts producing audio, learned
    // from each blend's measured residual (see learnHelperStartLatency).
    //
    // Keyed by audio output route and persisted, because it's device/codec
    // dependent: Bluetooth in the car and the phone's own speaker settle on very
    // different figures. It used to be a single in-memory value reset to a
    // hardcoded guess on every process start, so the first two or three blends of
    // every drive sounded wrong before converging. Loaded on init, so a new
    // session starts already calibrated for whatever it's playing through.
    private val latencyByRoute = mutableMapOf<String, Long>()

    private var helperStartLatencyMs: Long
        get() = latencyByRoute[currentAudioRouteKey()] ?: HELPER_START_LATENCY_INITIAL_MS
        set(value) {
            latencyByRoute[currentAudioRouteKey()] = value
        }

    // The outgoing track + blend length while a crossfade is firing, published in
    // state so Now Playing can dissolve the artwork in sync with the audio.
    @Volatile
    private var crossfadeFromTrack: PlaybackTrack? = null
    private var crossfadeFromIndex: Int = -1
    @Volatile
    private var crossfadeBlendMs: Long = 0

    // Index whose crossfade is suppressed because the user seeked into its tail.
    private var suppressCrossfadeIndex = -1

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(PlaybackUiState())
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()
    private val _activePlayer = MutableStateFlow<Player>(player)
    val activePlayer: StateFlow<Player> = _activePlayer.asStateFlow()
    private var activePlayerRef: Player = player
    private var castPlayer: CastPlayer? = null

    // Gates the two ticking loops below so they only run while audio is actually
    // playing. Idle, they did 20 main-thread wakeups/second forever (the 50ms
    // crossfade poll) — wasting battery and, because the main looper was never
    // quiet, blocking on-device uiautomator from ever reaching idle. Discrete
    // state changes still publish via the onEvents listener; only the continuous
    // position tick and blend poll pause when not playing. Updated from onEvents.
    private val playbackActive = MutableStateFlow(false)

    private var queue: List<PlaybackTrack> = emptyList()
    private var queueShuffled: Boolean = false
    // Restores the last session (queue + position) after process death so the
    // widget/app can resume. Joined before acting on a cold widget command.
    private var restoreJob: Job? = null
    private var lastSessionPersistMs: Long = 0L
    // The session as last saved, so the widget can show it straight after a Stop
    // without racing the disk write.
    private var lastSavedSession: PersistedSession? = null
    private var lastServiceStartMs: Long = 0L
    private var streamOffsetsByIndex: MutableMap<Int, Long> = mutableMapOf()
    private var playSessionIdsByIndex: MutableMap<Int, String> = mutableMapOf()
    private var lastProgressReportMs: Long = 0
    private var lastReportedState: PlaybackUiState = PlaybackUiState()
    private var lastStartedItemId: String? = null
    private var prefetchJob: Job? = null
    private var prefetchSignature: String? = null
    private var offlinePrefetch = OfflinePrefetchState()

    // Volume normalisation: measured loudness (LUFS) per track id for the current
    // queue, fetched from the coordinator. Missing id = no data = unity gain.
    private val lufsByTrackId = mutableMapOf<String, Float>()
    @Volatile
    private var normalizationEnabled = true
    private var lastNormalizedTrackId: String? = null

    // Crossfade edge trimming (#38): where each track's audible music actually
    // starts/ends, fetched alongside loudness. Missing id = no data = blend
    // against the full duration (previous behaviour).
    private val edgesByTrackId = mutableMapOf<String, TrackEdgesDto>()
    @Volatile
    private var trimEdgesEnabled = true

    // Loudness and edges come from one coordinator call. A queue restored after
    // the process was killed starts with neither (restoreSession stays off the
    // network), and a failed fetch leaves gaps too, so ensurePlaybackData() fills
    // them in while music is playing.
    private val playbackDataAnswered = mutableSetOf<String>()  // the server replied, even if it had no data
    private val playbackDataInFlight = mutableSetOf<String>()
    private var playbackDataCheckedQueue: List<PlaybackTrack>? = null
    private var playbackDataFailures = 0
    private var playbackDataRetryAtMs = 0L
    // A track whose edges arrived too late to plan its blend on; it keeps the full duration.
    private var lateEdgesTrackId: String? = null
    // Loudness arrived during a blend; applied once the blend is over.
    private var normalizationPending = false
    private var normalizationRampJob: Job? = null

    // How many upcoming tracks to pre-cache; driven by the user setting (collected
    // in init). The prefetch cache keeps this many (plus headroom) so a larger
    // value isn't immediately self-evicted.
    private var prefetchAheadCount = PREFETCH_AHEAD_COUNT
    private var sleepTimerJob: Job? = null
    private var sleepTimerMode: SleepTimerMode = SleepTimerMode.OFF
    private var sleepTimerEndsAtMs: Long = 0L
    private var sleepTimerFiring = false
    private var audiobookSpeed: Float = settings.snapshot().audiobookSpeed
    private var skipBackSeconds: Int = settings.snapshot().skipBackSeconds
    private var skipForwardSeconds: Int = settings.snapshot().skipForwardSeconds
    private var guestDjEnabled = false
    private var guestDjLoading = false
    private var guestDjAttemptSignature: String? = null

    // Artists the current queue was built from, when it came from the Artist Mix
    // Creator. A property of the queue, not of Guest DJ being on: it is set when the
    // queue is, and cleared when the queue is replaced by anything else or stopped.
    private var artistMixArtists: List<String> = emptyList()
    private var lastCastIndex: Int = C.INDEX_UNSET
    private var lastCastPositionMs: Long = C.TIME_UNSET
    private var castVolume = CastVolumeState()
    private var castVolumeController: ((Float) -> Unit)? = null
    private var castMuteController: ((Boolean) -> Unit)? = null
    private var castVolumeJob: Job? = null
    private var castVolumePendingTarget: Float? = null
    private var castVolumePendingUntilMs: Long = 0L

    // A MediaController connected to our own MediaSessionService. The UI drives
    // the shared ExoPlayer directly, so without this nothing connects to the
    // session — and Media3 only starts the foreground media notification (and
    // the foreground service that keeps playback alive in the background) once
    // a controller connects. This controller issues no commands; its presence
    // is what activates the notification lifecycle.
    private var notificationControllerFuture: ListenableFuture<MediaController>? = null
    private var notificationController: MediaController? = null

    init {
        // Start from the latencies learned in previous sessions rather than the
        // hardcoded guess, so early blends don't have to converge all over again.
        scope.launch {
            runCatching { helperLatencyStore.load() }
                .getOrNull()
                ?.let { saved -> saved.forEach { (route, ms) -> latencyByRoute.putIfAbsent(route, ms) } }
        }
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                publishFromPlayer(player)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (crossfadeInProgress) {
                    Log.d(TAG, "Crossfade primary state=$playbackState playing=${player.isPlaying}")
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                recoverFromSourceError(error)
            }

            // Pauses can arrive without going through togglePlayPause — media
            // notification, Bluetooth controls, audio-focus loss, becoming-noisy.
            // Any of them must abort a pending or in-flight crossfade, or the
            // helper keeps playing the outgoing tail over a paused primary.
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady) cancelCrossfade()
                if (!playWhenReady && !sleepTimerFiring && sleepTimerMode != SleepTimerMode.OFF) {
                    clearSleepTimer()
                    publishState()
                }
            }

            // Seeks from the notification/MediaSession bypass seekTo()/skipNext().
            // Ignore the seek that fireCrossfade itself issues (it lands on
            // crossfadeTargetIndex); cancel on anything else.
            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                if (reason != Player.DISCONTINUITY_REASON_SEEK) return
                if (crossfadeArmed) {
                    cancelCrossfade()
                } else if (crossfadeInProgress && newPosition.mediaItemIndex != crossfadeTargetIndex) {
                    cancelCrossfade()
                }
            }
        })
        // Push any positions saved while offline up to Emby on startup (best-effort).
        flushPendingProgress()
        scope.launch {
            settings.playbackRepeatMode
                .distinctUntilChanged()
                .collect { repeatMode ->
                    player.repeatMode = repeatMode.toPlayerRepeatMode()
                    castPlayer?.repeatMode = repeatMode.toPlayerRepeatMode()
                    if (repeatMode.uppercase() != PlaybackRepeatMode.OFF.name && guestDjEnabled) {
                        guestDjEnabled = false
                        guestDjLoading = false
                        guestDjAttemptSignature = null
                    }
                    publishState()
                }
        }
        scope.launch {
            settings.audiobookSpeed
                .distinctUntilChanged()
                .collect { speed ->
                    audiobookSpeed = speed
                    applyPlaybackSpeed()
                    publishState()
                }
        }
        scope.launch {
            settings.skipBackSeconds
                .distinctUntilChanged()
                .collect { seconds ->
                    skipBackSeconds = seconds
                    publishState()
                }
        }
        scope.launch {
            settings.skipForwardSeconds
                .distinctUntilChanged()
                .collect { seconds ->
                    skipForwardSeconds = seconds
                    publishState()
                }
        }
        scope.launch {
            settings.crossfadeTrimEdges
                .distinctUntilChanged()
                .collect { enabled ->
                    trimEdgesEnabled = enabled
                    // Any armed blend was planned against the old anchor; drop it
                    // so the next one is planned with the new setting.
                    cancelCrossfade()
                }
        }
        scope.launch {
            settings.volumeNormalizationEnabled
                .distinctUntilChanged()
                .collect { enabled ->
                    normalizationEnabled = enabled
                    // Re-apply for the current track + any armed crossfade tail.
                    lastReportedState.currentTrack?.let { mainGain.gain = normalizationGainFor(it.id) }
                    crossfadeFromTrack?.let { fadeGain.gain = normalizationGainFor(it.id) }
                }
        }
        scope.launch {
            settings.prefetchAheadCount
                .distinctUntilChanged()
                .collect { count ->
                    prefetchAheadCount = count
                    // Keep a little headroom so the just-prefetched set isn't evicted.
                    prefetchCache.maxTracks = count + 2
                    schedulePrefetch(activePlayerRef.currentMediaItemIndex.coerceAtLeast(0))
                }
        }
        // collectLatest cancels the inner loop the moment playback stops and
        // relaunches it when it resumes, so neither loop spins while idle.
        scope.launch {
            playbackActive.collectLatest { active ->
                if (!active) return@collectLatest
                while (isActive) {
                    publishState()
                    reportProgressIfDue()
                    persistSession(throttle = true)
                    maybeFireEndOfTrackSleepTimer()
                    maybeInjectGuestDj()
                    delay(500)
                }
            }
        }
        scope.launch {
            playbackActive.collectLatest { active ->
                if (!active) return@collectLatest
                if (isCasting) return@collectLatest
                while (isActive) {
                    ensurePlaybackData()
                    maybeStartCrossfade()
                    delay(CROSSFADE_POLL_MS)
                }
            }
        }
        // Bind the equalizer to the players' shared session.
        audioEffects.attach(sharedAudioSessionId)
        startWidgetUpdates()
        // Restore the last session on cold start so the widget/app can resume
        // after the process was killed. Paused, no autoplay, no network until the
        // user actually hits play.
        restoreJob = scope.launch { runCatching { restoreSession() } }
    }

    fun attachCastPlayer(player: CastPlayer) {
        if (castPlayer === player) return
        castPlayer = player
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                publishFromPlayer(player)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady && !sleepTimerFiring && sleepTimerMode != SleepTimerMode.OFF) {
                    clearSleepTimer()
                    publishState()
                }
            }
        })
    }

    fun setCastVolumeController(controller: ((Float) -> Unit)?) {
        castVolumeController = controller
    }

    fun setCastMuteController(controller: ((Boolean) -> Unit)?) {
        castMuteController = controller
    }

    /**
     * True when [player] is the Cast player, i.e. audio is leaving the phone. The
     * media session uses this to decide whether to publish a remote volume
     * provider for the hardware volume keys — see [RemoteVolumePlayer].
     */
    fun isRemotePlayer(player: Player): Boolean = castPlayer != null && player === castPlayer

    /**
     * Mute is not debounced the way volume is: it is a single discrete change, so
     * there is nothing to coalesce, and the receiver echoes it back through
     * [onCastVolumeChanged] anyway.
     */
    fun setCastMuted(muted: Boolean) {
        if (!castVolume.available) return
        if (castVolume.muted == muted) return
        castVolume = castVolume.copy(muted = muted)
        publishCastVolumeState()
        castMuteController?.invoke(muted)
    }

    fun setCastVolume(volume: Float) {
        if (!castVolume.available) return
        val normalized = volume.coerceIn(0f, 1f)
        castVolume = castVolume.copy(volume = normalized, pending = true)
        castVolumePendingTarget = normalized
        castVolumePendingUntilMs = SystemClock.elapsedRealtime() + CAST_VOLUME_PENDING_GRACE_MS
        publishCastVolumeState()
        castVolumeJob?.cancel()
        castVolumeJob = scope.launch {
            delay(CAST_VOLUME_DEBOUNCE_MS)
            castVolumeController?.invoke(normalized)
            delay(CAST_VOLUME_PENDING_GRACE_MS)
            if (castVolumePendingTarget == normalized) {
                castVolumePendingTarget = null
                castVolumePendingUntilMs = 0L
                castVolume = castVolume.copy(pending = false)
                publishCastVolumeState()
            }
        }
    }

    fun onCastVolumeChanged(volume: Double?, deviceName: String?, muted: Boolean? = null) {
        val normalized = volume?.toFloat()?.coerceIn(0f, 1f) ?: return
        val isMuted = muted ?: castVolume.muted
        val pendingTarget = castVolumePendingTarget
        if (
            pendingTarget != null &&
            SystemClock.elapsedRealtime() < castVolumePendingUntilMs &&
            abs(normalized - pendingTarget) > CAST_VOLUME_RECONCILE_TOLERANCE
        ) {
            castVolume = castVolume.copy(
                deviceName = deviceName ?: castVolume.deviceName,
                pending = true,
                muted = isMuted,
            )
            publishCastVolumeState()
            return
        }
        castVolumePendingTarget = null
        castVolumePendingUntilMs = 0L
        castVolume = CastVolumeState(
            available = true,
            volume = normalized,
            deviceName = deviceName,
            pending = false,
            muted = isMuted,
        )
        publishCastVolumeState()
    }

    fun onCastVolumeSetFailed() {
        if (!castVolume.available) return
        castVolumePendingTarget = null
        castVolumePendingUntilMs = 0L
        castVolume = castVolume.copy(pending = false)
        publishCastVolumeState()
    }

    fun onCastVolumeUnavailable() {
        castVolumeJob?.cancel()
        castVolumeJob = null
        castVolumePendingTarget = null
        castVolumePendingUntilMs = 0L
        if (!castVolume.available) return
        castVolume = CastVolumeState()
        publishCastVolumeState()
    }

    private fun publishCastVolumeState() {
        _state.value = _state.value.copy(
            isCasting = isCasting,
            castVolume = castVolume.takeIf { isCasting } ?: CastVolumeState(),
        )
    }

    fun activePlayerSnapshot(): Player = activePlayerRef

    fun onCastSessionAvailable() {
        val remote = castPlayer ?: return
        if (activePlayerRef === remote) return
        val startIndex = player.currentMediaItemIndex.takeIf { it in queue.indices } ?: return
        val current = queue.getOrNull(startIndex) ?: return
        if (current.isLongForm) {
            Log.i(TAG, "Audiobook casting is not supported yet; keeping local playback active")
            return
        }
        val handoffPosition = currentSessionPositionMs()?.coerceAtLeast(0L)
            ?: player.currentPosition.coerceAtLeast(0L)
        val wasPlaying = player.isPlaying || player.playWhenReady
        cancelCrossfade()
        prefetchJob?.cancel()
        prefetchSignature = null
        setOfflinePrefetchState(OfflinePrefetchState(OfflinePrefetchStatus.UNAVAILABLE))
        audioEffects.setSuppressedForRemotePlayback(true)
        player.pause()
        remote.repeatMode = player.repeatMode
        setActivePlayer(remote)
        Log.i(
            TAG,
            "Cast handoff local->remote queue=${queue.size} index=$startIndex positionMs=$handoffPosition wasPlaying=$wasPlaying",
        )
        remote.setMediaItems(castMediaItems(), startIndex, handoffPosition)
        remote.prepare()
        if (wasPlaying) playActive() else remote.pause()
        publishState()
    }

    fun onCastSessionUnavailable(resumePlayback: Boolean = true) {
        val remote = castPlayer ?: return
        if (activePlayerRef !== remote) return
        if (queue.isEmpty()) {
            setActivePlayer(player)
            audioEffects.setSuppressedForRemotePlayback(false)
            lastCastIndex = C.INDEX_UNSET
            lastCastPositionMs = C.TIME_UNSET
            publishState()
            return
        }
        val startIndex = remote.currentMediaItemIndex.takeIf { it in queue.indices }
            ?: state.value.currentIndex.takeIf { it in queue.indices }
            ?: lastCastIndex.takeIf { it in queue.indices }
            ?: 0
        val remotePosition = remote.currentPosition.coerceAtLeast(0L)
        val statePosition = state.value
            .takeIf { it.currentIndex == startIndex && it.positionMs > 0L }
            ?.positionMs
        val snapshotPosition = lastCastPositionMs
            .takeIf { lastCastIndex == startIndex && it != C.TIME_UNSET && it > 0L }
        val handoffPosition = maxOf(remotePosition, statePosition ?: 0L, snapshotPosition ?: 0L)
        val wasPlaying = remote.isPlaying || remote.playWhenReady
        val repeatMode = remote.repeatMode
        setActivePlayer(player)
        audioEffects.setSuppressedForRemotePlayback(false)
        player.volume = 1f
        player.repeatMode = repeatMode
        Log.i(
            TAG,
            "Cast handoff remote->local queue=${queue.size} index=$startIndex positionMs=$handoffPosition wasPlaying=$wasPlaying",
        )
        player.setMediaItems(localMediaItems(), startIndex, localPlayerPosition(startIndex, handoffPosition))
        player.prepare()
        // Only auto-resume on the phone for a clean, user-initiated stop. On a
        // network drop the receiver keeps playing autonomously, so auto-playing
        // here would double the audio (phone + receiver). Hand back paused instead.
        if (resumePlayback && wasPlaying && queue.isNotEmpty()) playActive() else player.pause()
        lastCastIndex = C.INDEX_UNSET
        lastCastPositionMs = C.TIME_UNSET
        schedulePrefetch(startIndex)
        publishState()
    }

    private fun publishFromPlayer(eventPlayer: Player) {
        if (eventPlayer !== activePlayerRef) return
        playbackActive.value = eventPlayer.isPlaying
        publishState()
    }

    private fun setActivePlayer(next: Player) {
        if (activePlayerRef === next) return
        activePlayerRef = next
        _activePlayer.value = next
        playbackActive.value = next.isPlaying
    }

    // --- Home-screen widget -------------------------------------------------
    // The widget mirrors the same state flow the in-app UI consumes. We only
    // re-render when the widget-relevant fields change (not on every 500ms
    // position tick) and cache the decoded artwork URI so it isn't reloaded for
    // a mere play/pause or progress update.
    private var lastWidgetArtUrl: String? = null
    private var lastWidgetArtUri: Uri? = null

    private fun startWidgetUpdates() {
        scope.launch {
            combine(
                state.map { NowPlayingWidget.snapshotFrom(it) }.distinctUntilChanged(),
                settings.themeChoice.distinctUntilChanged(),
            ) { snapshot, theme -> snapshot to theme }
                .collect { (snapshot, theme) ->
                    if (snapshot.imageUrl != lastWidgetArtUrl) {
                        lastWidgetArtUrl = snapshot.imageUrl
                        lastWidgetArtUri = snapshot.imageUrl?.let { loadWidgetArt(it) }
                    }
                    val palettes = WidgetTheme.palettesFor(context, theme)
                    // Always send a complete RemoteViews tree with the artwork
                    // URI. Pixel Launcher can lose or ignore art after a fresh
                    // app process when progress-only partial updates become the
                    // latest host state; the URI payload is cheap enough to
                    // reassert on every widget tick.
                    if (snapshot.hasContent) {
                        NowPlayingWidget.render(context, snapshot, lastWidgetArtUri, palettes)
                    } else {
                        renderSavedSession(palettes)
                    }
                }
        }
    }

    /** Repaint the widget immediately from current state (e.g. when one is added). */
    fun refreshWidget() {
        val snapshot = NowPlayingWidget.snapshotFrom(state.value)
        val art = if (snapshot.imageUrl == lastWidgetArtUrl) lastWidgetArtUri else null
        val palettes = WidgetTheme.palettesFor(context, settings.snapshot().themeChoice)
        if (snapshot.hasContent) {
            NowPlayingWidget.render(context, snapshot, art, palettes)
        } else {
            scope.launch { renderSavedSession(palettes) }
        }
    }

    /** Nothing loaded: show the saved session, paused, or the empty widget. */
    private suspend fun renderSavedSession(palettes: WidgetPalettes) {
        val saved = lastSavedSession ?: runCatching { sessionStore.load() }.getOrNull()
        val track = saved?.tracks?.getOrNull(saved.currentIndex)?.toPlaybackTrack()
        val empty = NowPlayingWidget.snapshotFrom(state.value)
        if (empty.hasContent) return   // a queue arrived while we were reading
        val snapshot = if (saved == null || track == null) {
            empty
        } else {
            empty.copy(
                hasContent = true,
                title = track.title,
                artist = track.artist?.takeIf { it.isNotBlank() } ?: track.album.orEmpty(),
                imageUrl = track.imageUrl,
                isPlaying = false,
                hasPrevious = saved.currentIndex > 0,
                hasNext = saved.currentIndex < saved.tracks.lastIndex,
                positionSec = (saved.positionMs / 1000L).coerceAtLeast(0),
                durationSec = ((track.durationMs ?: 0L) / 1000L).coerceAtLeast(0),
            )
        }
        val art = snapshot.imageUrl?.let { url ->
            if (url == lastWidgetArtUrl) lastWidgetArtUri else loadWidgetArt(url)
        }
        lastWidgetArtUrl = snapshot.imageUrl
        lastWidgetArtUri = art
        NowPlayingWidget.render(context, snapshot, art, palettes)
    }

    /**
     * Load the track artwork, cache it as a PNG, and return a FileProvider URI the
     * launcher can read. A URI (not an in-RemoteViews bitmap) is replayable from
     * disk, so the art survives the launcher re-inflating the widget and isn't
     * subject to the RemoteViews bitmap cache that was dropping it.
     */
    private suspend fun loadWidgetArt(url: String): Uri? {
        val authed = widgetArtUrl(url)
        val bitmap = runCatching {
            val request = ImageRequest.Builder(context)
                .data(authed)
                .allowHardware(false)
                .size(512)
                .build()
            when (val result = context.imageLoader.execute(request)) {
                is SuccessResult -> result.drawable.toBitmap()
                is ErrorResult -> {
                    Log.w(TAG, "Widget art failed: $url", result.throwable)
                    null
                }
            }
        }.onFailure { Log.w(TAG, "Widget art error: $url", it) }.getOrNull() ?: return null
        return runCatching {
            val dir = File(context.cacheDir, "widget_art").apply { mkdirs() }
            // Unique filename each load so the URI always changes — the launcher
            // caches images by URI and won't re-read a URI it has seen, so a stable
            // name leaves stale/blank art on screen. Prune older files (but only when
            // writing a new one, so the last art persists on disk while the app is
            // closed and the launcher can still reload it).
            val file = File(dir, "art_${System.currentTimeMillis()}_${url.hashCode().toUInt()}.png")
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            dir.listFiles()?.forEach { if (it.name != file.name) it.delete() }
            FileProvider.getUriForFile(context, "${context.packageName}.widgetart", file)
        }.onFailure { Log.w(TAG, "Widget art cache write failed", it) }.getOrNull()
    }

    /**
     * The widget loads art via Coil's default image loader, which has no Emby
     * auth interceptor — so append the token as `api_key` to be safe if the
     * server requires auth for images.
     */
    private fun widgetArtUrl(url: String): String {
        if (url.contains("api_key=")) return url
        val token = settings.snapshot().accessToken?.takeIf { it.isNotBlank() } ?: return url
        val separator = if (url.contains('?')) '&' else '?'
        return "$url${separator}api_key=$token"
    }

    fun playQueue(items: List<LibraryItem>, startItem: LibraryItem, source: PlaybackSource? = null) {
        setQueue(items = items, startItem = startItem, shuffled = false, playWhenReady = true, source = source)
    }

    fun prepareShuffledQueue(items: List<LibraryItem>, source: PlaybackSource? = null) {
        val tracks = items.shuffled(Random(System.nanoTime()))
        prepareQueue(items = tracks, shuffled = true, source = source)
    }

    fun prepareQueue(items: List<LibraryItem>, shuffled: Boolean, source: PlaybackSource? = null) {
        val startItem = items.firstOrNull() ?: return
        setQueue(
            items = items,
            startItem = startItem,
            shuffled = shuffled,
            playWhenReady = activePlayerRef.isPlaying,
            source = source,
        )
    }

    private fun setQueue(
        items: List<LibraryItem>,
        startItem: LibraryItem,
        shuffled: Boolean,
        playWhenReady: Boolean,
        source: PlaybackSource? = null,
    ) {
        val startIndex = items.indexOfFirst { it.id == startItem.id }.coerceAtLeast(0)
        val tracks = items.map { it.toPlaybackTrack() }
        if (tracks.isEmpty()) return
        recordRecentPlay(source, tracks)
        cancelCrossfade()
        suppressCrossfadeIndex = -1
        clearGuestDjState()
        artistMixArtists = source?.artistMixArtists.orEmpty()
        // Guarantee audible playback for a new queue even if the volume was left
        // low by an interrupted ramp or external glitch (self-heals "silent but
        // advancing").
        player.volume = 1f
        reportStopped(lastReportedState)
        lastReportedState = PlaybackUiState()
        playSessionIdsByIndex = tracks.indices
            .associateWith { UUID.randomUUID().toString() }
            .toMutableMap()
        lastProgressReportMs = 0
        lastStartedItemId = null
        refreshHeaders()
        resetRepeatForNewSession()
        queue = tracks
        fetchLoudness(tracks.map { it.id })
        queueShuffled = shuffled
        streamOffsetsByIndex = tracks
            .mapIndexedNotNull { index, track ->
                track.streamStartOffset().takeIf { it > 0 }?.let { index to it }
            }
            .toMap()
            .toMutableMap()
        val resumePosition = tracks.getOrNull(startIndex)?.playerStartPosition(startIndex) ?: 0
        activePlayerRef.setMediaItems(
            activeMediaItems(),
            startIndex,
            if (isCasting) tracks[startIndex].absolutePosition(startIndex, resumePosition) else resumePosition,
        )
        applyPlaybackSpeed(startIndex)
        schedulePrefetch(startIndex)
        if (playWhenReady) {
            activePlayerRef.prepare()
            playActive()
            reportStarted(
                track = tracks[startIndex],
                positionMs = tracks[startIndex].absolutePosition(startIndex, resumePosition),
                index = startIndex,
            )
        } else {
            activePlayerRef.pause()
        }
        publishState()
        persistSession()
    }

    /** Record this queue in Recent plays, unless it's an audiobook or has no source. */
    private fun recordRecentPlay(source: PlaybackSource?, tracks: List<PlaybackTrack>) {
        if (source == null) return
        if (tracks.firstOrNull()?.isLongForm == true) return
        val trackIds = tracks.map { it.id }
        scope.launch {
            recentPlays.record(
                RecentPlay(
                    key = source.key,
                    title = source.title,
                    subtitle = source.subtitle,
                    coverUrl = source.coverUrl,
                    trackIds = trackIds,
                    timestampMs = System.currentTimeMillis(),
                ),
            )
        }
    }

    // --- Session persistence (resume after process death) ---------------------

    private fun PlaybackTrack.toPersisted(): PersistedTrack = PersistedTrack(
        id = id,
        title = title,
        artist = artist,
        album = album,
        imageUrl = imageUrl,
        durationMs = durationMs,
        playbackPositionMs = playbackPositionMs,
        contentKind = contentKind.name,
        container = container,
    )

    private fun PersistedTrack.toPlaybackTrack(): PlaybackTrack = PlaybackTrack(
        id = id,
        title = title,
        artist = artist,
        album = album,
        imageUrl = imageUrl,
        durationMs = durationMs,
        playbackPositionMs = playbackPositionMs,
        contentKind = runCatching { ContentKind.valueOf(contentKind) }.getOrDefault(ContentKind.UNKNOWN),
        container = container,
    )

    /**
     * Snapshot the current queue + position to disk so the widget/app can resume
     * after the process is killed. [throttle] coalesces the periodic calls from
     * the playing loop; discrete events (pause, skip, new queue) pass false.
     *
     * This DOES persist while casting. It used to bail out on the grounds that
     * "the remote receiver owns playback", which quietly meant nothing at all was
     * saved from the moment a cast began: not queue progress, not Guest DJ
     * additions, not the Guest DJ toggle. If the process was then killed — which
     * is routine, since the phone is idle in a pocket while a speaker plays — the
     * next restore resurrected the pre-cast snapshot and playback jumped back to
     * whatever track was current when casting started, with Guest DJ off.
     *
     * Reading the cast player is correct here: [isCasting] is defined as
     * `activePlayerRef === castPlayer`, and both the index and position below come
     * from `activePlayerRef`, so while casting they are the receiver's own values.
     * Restoring over a live cast isn't a risk either — [restoreSession] bails when
     * `isCasting`.
     */
    private fun persistSession(throttle: Boolean = false) {
        val tracks = queue
        // An empty queue (after Stop) keeps the saved session, so the widget and
        // Android Auto can carry on from it. Only [forgetSession] removes it.
        if (tracks.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        if (throttle && now - lastSessionPersistMs < SESSION_PERSIST_THROTTLE_MS) return
        lastSessionPersistMs = now
        val index = activePlayerRef.currentMediaItemIndex.takeIf { it in tracks.indices } ?: 0
        val position = currentSessionPositionMs() ?: 0L
        val session = PersistedSession(
            tracks = tracks.map { it.toPersisted() },
            currentIndex = index,
            positionMs = position,
            shuffled = queueShuffled,
            guestDjEnabled = guestDjEnabled,
            artistMixArtists = artistMixArtists,
        )
        lastSavedSession = session
        scope.launch { runCatching { sessionStore.save(session) } }
    }

    /**
     * Rebuild the last queue on cold start, paused at the saved position. Does no
     * network and no autoplay — the media items are set but not prepared, so
     * nothing streams until the user presses play. Bails if a live queue already
     * exists (a play beat the restore) or if casting.
     */
    private suspend fun restoreSession() {
        val saved = sessionStore.load() ?: return
        if (queue.isNotEmpty() || isCasting) return
        val restored = saved.tracks.map { it.toPlaybackTrack() }
        if (restored.isEmpty()) return
        val startIndex = saved.currentIndex.coerceIn(0, restored.lastIndex)
        // Resume the current track at the saved absolute position; the existing
        // offset/resume math then drives a local seek (music) or a server-side
        // StartTimeTicks stream (audiobooks).
        val tracks = restored.mapIndexed { i, track ->
            if (i == startIndex) track.copy(playbackPositionMs = saved.positionMs.coerceAtLeast(0L)) else track
        }
        queue = tracks
        queueShuffled = saved.shuffled
        // Restore Guest DJ alongside the queue. The runtime guards still apply: it
        // switches itself off if repeat is on, and injection only happens once an
        // eligible track is actually playing.
        guestDjEnabled = saved.guestDjEnabled
        artistMixArtists = saved.artistMixArtists
        playSessionIdsByIndex = tracks.indices
            .associateWith { UUID.randomUUID().toString() }
            .toMutableMap()
        streamOffsetsByIndex = tracks
            .mapIndexedNotNull { index, track ->
                track.streamStartOffset().takeIf { it > 0 }?.let { index to it }
            }
            .toMap()
            .toMutableMap()
        // Music normally ignores stored positions (see resumePositionForPlayback),
        // because Emby's are often stale. This one is our own, saved where the user
        // stopped, so carry on from it, unless the song was all but over.
        val current = tracks[startIndex]
        val savedMs = saved.positionMs.coerceAtLeast(0L)
        val resumePosition = when {
            current.isLongForm -> current.playerStartPosition(startIndex)
            current.durationMs?.let { savedMs < it - RESUME_END_PADDING_MS } != false -> savedMs
            else -> 0L
        }
        refreshHeaders()
        activePlayerRef.setMediaItems(activeMediaItems(), startIndex, resumePosition)
        applyPlaybackSpeed(startIndex)
        activePlayerRef.pause()
        publishState()
    }

    /** Join any in-flight cold-start restore so a widget command sees the queue. */
    private suspend fun awaitRestore() {
        restoreJob?.join()
    }

    /**
     * The last session, in the form Media3 needs to resume it without the app
     * having been opened. Null when there is nothing worth resuming.
     *
     * Android Auto asks for this when the user gets in the car: if the app isn't
     * already running it calls `onPlaybackResumption`, and whatever comes back is
     * what it offers as "carry on where you left off". We never implemented that
     * callback, so Media3 answered "unsupported" and Auto could only offer *Open
     * liquidWave* — on a car screen, where opening an app is exactly what you don't
     * want to be doing. Reported 2026-08-28.
     *
     * The app's process not running is the NORMAL state here, not an error: it gets
     * killed in the background like anything else, and the whole point of persisting
     * a session is to survive that. The queue was on disk the entire time; nothing
     * was asking for it.
     *
     * Deliberately reuses [restoreSession] rather than reading the store directly,
     * so a resume from the car reconstructs the queue exactly as the app would —
     * including audiobook start offsets and the seek/StartTimeTicks distinction.
     * Two code paths for "put the last session back" would drift.
     */
    suspend fun resumableSession(): MediaSession.MediaItemsWithStartPosition? {
        awaitRestore()
        if (queue.isEmpty()) runCatching { restoreSession() }
        if (queue.isEmpty()) return null
        val player = activePlayerRef
        val index = player.currentMediaItemIndex.coerceAtLeast(0)
        val position = player.currentPosition.coerceAtLeast(0L)
        return MediaSession.MediaItemsWithStartPosition(activeMediaItems(), index, position)
    }

    /**
     * What a "Continue listening" tile should show: the track the last session
     * stopped on, so the tile reads "Uprising — Muse" with its artwork rather
     * than a generic label. Null when there is nothing to carry on from.
     *
     * Prefers the live queue when there is one (the app may simply be paused),
     * otherwise peeks at the persisted session WITHOUT restoring it — building
     * a browse tree must not have the side effect of loading a queue.
     */
    suspend fun continueListeningPreview(): ContinueListening? {
        awaitRestore()
        val live = queue.getOrNull(activePlayerRef.currentMediaItemIndex.coerceAtLeast(0))
        val track = live ?: sessionStore.load()?.let { saved ->
            saved.tracks.getOrNull(saved.currentIndex.coerceAtLeast(0))?.toPlaybackTrack()
        } ?: return null
        return ContinueListening(
            title = track.title,
            subtitle = track.artist ?: track.album,
            artworkUrl = track.imageUrl,
        )
    }

    /**
     * The track ids of the session "Continue listening" would resume — live queue
     * first, else the persisted one. Lets a browse tree recognise which Recent
     * play IS the current session, so it isn't offered twice (once to resume,
     * once to restart). Matching on ids rather than a remembered source key
     * survives process death, which a key held in memory would not.
     */
    suspend fun sessionTrackIds(): List<String> {
        awaitRestore()
        if (queue.isNotEmpty()) return queue.map { it.id }
        return sessionStore.load()?.tracks?.map { it.id }.orEmpty()
    }

    /**
     * Carry on exactly where the last session stopped: same track, same position.
     * This is what "Continue listening" does and what Recent plays does NOT — a
     * recent play restarts its queue from track one.
     */
    suspend fun continueListening(): Boolean {
        awaitRestore()
        if (queue.isEmpty()) runCatching { restoreSession() }
        if (queue.isEmpty()) return false
        // A restored queue is set but not prepared, and play() alone won't start it.
        if (activePlayerRef.playbackState == Player.STATE_IDLE) activePlayerRef.prepare()
        playActive()
        publishState()
        return true
    }

    /** Launch the app when a widget command has nothing to act on (no session). */
    private fun openApp() {
        runCatching {
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
    }

    /** Drop the saved session (sign-out): nothing to resume, widget clears. */
    fun forgetSession() {
        lastSavedSession = null
        scope.launch {
            runCatching { sessionStore.clear() }
            refreshWidget()
        }
    }

    /** Bring the saved session back if there's no queue (after a Stop or a kill). */
    private suspend fun ensureQueue() {
        awaitRestore()
        if (queue.isEmpty()) runCatching { restoreSession() }
    }

    fun togglePlayPause() {
        if (queue.isEmpty()) {
            // Cold widget tap after a process kill: wait for the restore, then
            // resume — or open the app if there's genuinely nothing to resume.
            scope.launch {
                ensureQueue()
                if (queue.isEmpty()) openApp() else doTogglePlayPause()
            }
            return
        }
        doTogglePlayPause()
    }

    private fun doTogglePlayPause() {
        val player = activePlayerRef
        cancelCrossfade()
        if (player.isPlaying) {
            clearSleepTimer()
            player.pause()
        } else {
            if (player.playbackState == Player.STATE_IDLE || player.playerError != null) {
                player.prepare()
            }
            playActive()
        }
        publishState()
        reportProgress(
            state = lastReportedState,
            force = true,
            eventName = if (lastReportedState.isPlaying) "Unpause" else "Pause",
        )
        persistSession()
    }

    /** Pause local playback without tearing the session down (e.g. handing off to Cast). */
    fun pause() {
        if (!player.isPlaying) return
        cancelCrossfade()
        player.pause()
        publishState()
    }

    fun stopPlayback() {
        cancelCrossfade()
        // Save where we are before tearing down: Stop (and swiping the mini player
        // away) keeps the session so it can be resumed.
        persistSession()
        // Stopping (closing Now Playing / mini-bar) forgets a music track's
        // position so it starts fresh next time — reportStopped never persists
        // a music position. Audiobooks keep their resume point.
        reportStopped(lastReportedState)
        lastReportedState = PlaybackUiState()
        // Emptied before the players are stopped, so nothing their callbacks do can
        // overwrite the saved position with that of a cleared player.
        queue = emptyList()
        activePlayerRef.stop()
        activePlayerRef.clearMediaItems()
        if (activePlayerRef !== player) {
            player.stop()
            player.clearMediaItems()
        }
        queueShuffled = false
        streamOffsetsByIndex.clear()
        prefetchJob?.cancel()
        prefetchSignature = null
        offlinePrefetch = OfflinePrefetchState()
        clearGuestDjState()
        artistMixArtists = emptyList()
        clearSleepTimer()
        lastStartedItemId = null
        // Release the controller first; a live binding would keep the service
        // alive past stopService and leave a stale notification behind.
        releaseNotificationController()
        context.stopService(Intent(context, SonicPlaybackService::class.java))
        publishState()
    }

    fun seekTo(positionMs: Long) {
        val player = activePlayerRef
        cancelCrossfade()
        val index = player.currentMediaItemIndex.coerceAtLeast(0)
        val track = queue.getOrNull(index)
        // Long-form always seeks server-side. So do transcoded tracks (e.g.
        // WMA→MP3): Emby serves them as a chunked stream of unknown length,
        // ExoPlayer marks the window unseekable, and an in-player seek on an
        // unseekable stream restarts from zero. Only trust the seekable flag
        // once READY — before that every stream looks unseekable.
        // A downloaded file is local and seekable, so seek it in-player even when
        // it's long-form (server-side seeking only applies to streamed content).
        // Long-form served statically is seekable like a local file, so it seeks in
        // the player too — that's what makes a seek instant instead of a transcode
        // restart, and what the skip buttons depend on.
        val needsServerSeek = activePlayerRef === this.player && track != null &&
            !downloadStore.isTrackDownloaded(track.id) && !track.seeksInPlayer && (
            track.isLongForm ||
                (player.playbackState == Player.STATE_READY && !player.isCurrentMediaItemSeekable)
            )
        if (track != null && needsServerSeek) {
            seekViaStreamOffset(index = index, track = track, positionMs = positionMs)
        } else {
            player.seekTo(positionMs.coerceAtLeast(0))
        }
        // Suppress a crossfade when the user seeks INTO this track's blend window:
        // a manual jump to the end has no runway for the helper to preload and
        // shouldn't fire a blend (it just plays out into a normal transition).
        // Re-enabled automatically if they seek back out of the tail.
        val duration = player.duration.takeIf { it != C.TIME_UNSET }
        val crossfadeMs = settings.snapshot().crossfadeDurationMs.toLong()
        suppressCrossfadeIndex = if (
            track != null && !track.isLongForm && duration != null && duration > 0 &&
            positionMs > duration - crossfadeMs
        ) index else -1
        publishState()
        reportProgress(lastReportedState, force = true, eventName = "TimeUpdate")
        persistSession()
    }

    /**
     * Nudge the current track by [deltaMs], clamped to its bounds. Used by the
     * audiobook skip buttons.
     *
     * Goes through [seekTo], so it inherits whichever seek path the track uses —
     * instant in-player for a directly-streamed book, server-side for a transcoded
     * one. Clamping to the track rather than crossing into the next one is
     * deliberate: skipping back at the start of chapter four should land at the
     * start of chapter four, not somewhere in chapter three.
     */
    fun skipBy(deltaMs: Long) {
        if (queue.isEmpty()) return
        val player = activePlayerRef
        val index = player.currentMediaItemIndex.coerceAtLeast(0)
        val current = queue.getOrNull(index)?.absolutePosition(index, player.currentPosition.coerceAtLeast(0L))
            ?: return
        val duration = state.value.durationMs.takeIf { it > 0L }
        val target = (current + deltaMs).coerceAtLeast(0L).let {
            if (duration != null) it.coerceAtMost(duration) else it
        }
        seekTo(target)
    }

    fun skipPrevious() {
        if (queue.isEmpty()) {
            scope.launch { ensureQueue(); if (queue.isEmpty()) openApp() else skipPrevious() }
            return
        }
        val player = activePlayerRef
        cancelCrossfade()
        clearSleepTimer()
        if (player.hasPreviousMediaItem()) player.seekToPreviousMediaItem() else player.seekTo(0)
        publishState()
        persistSession()
    }

    fun skipNext() {
        if (queue.isEmpty()) {
            scope.launch { ensureQueue(); if (queue.isEmpty()) openApp() else skipNext() }
            return
        }
        val player = activePlayerRef
        cancelCrossfade()
        clearSleepTimer()
        if (player.hasNextMediaItem()) player.seekToNextMediaItem()
        publishState()
        persistSession()
    }

    fun seekToQueueIndex(index: Int) {
        if (index !in queue.indices) return
        cancelCrossfade()
        clearSleepTimer()
        reportStopped(lastReportedState)
        lastReportedState = PlaybackUiState()
        streamOffsetsByIndex.remove(index)
        playSessionIdsByIndex[index] = UUID.randomUUID().toString()
        activePlayerRef.replaceMediaItem(
            index,
            activeMediaItem(index),
        )
        activePlayerRef.seekTo(index, 0L)
        applyPlaybackSpeed(index)
        playActive()
        reportStarted(queue[index], 0L, index)
        schedulePrefetch(index)
        publishState()
        persistSession()
    }

    fun moveQueueItem(fromIndex: Int, toIndex: Int) {
        val currentIndex = activePlayerRef.currentMediaItemIndex.coerceAtLeast(0)
        if (fromIndex !in queue.indices || toIndex !in queue.indices) return
        if (fromIndex <= currentIndex || toIndex <= currentIndex || fromIndex == toIndex) return
        cancelCrossfade()
        val indexed = queue.mapIndexed { index, track -> index to track }.toMutableList()
        val moved = indexed.removeAt(fromIndex)
        indexed.add(toIndex, moved)
        queue = indexed.map { it.second }
        remapPlaybackMetadata(indexed.map { it.first })
        activePlayerRef.moveMediaItem(fromIndex, toIndex)
        queueShuffled = true
        guestDjAttemptSignature = null
        schedulePrefetch(currentIndex)
        publishState()
    }

    fun removeQueueItem(index: Int) {
        val currentIndex = activePlayerRef.currentMediaItemIndex.coerceAtLeast(0)
        if (index !in queue.indices || index <= currentIndex) return
        cancelCrossfade()
        val indexed = queue.mapIndexed { oldIndex, track -> oldIndex to track }.toMutableList()
        indexed.removeAt(index)
        queue = indexed.map { it.second }
        remapPlaybackMetadata(indexed.map { it.first })
        activePlayerRef.removeMediaItem(index)
        guestDjAttemptSignature = null
        schedulePrefetch(currentIndex)
        publishState()
    }

    private fun remapPlaybackMetadata(oldIndicesByNewIndex: List<Int>) {
        val oldSessions = playSessionIdsByIndex.toMap()
        val oldOffsets = streamOffsetsByIndex.toMap()
        playSessionIdsByIndex = oldIndicesByNewIndex
            .mapIndexedNotNull { newIndex, oldIndex -> oldSessions[oldIndex]?.let { newIndex to it } }
            .toMap()
            .toMutableMap()
        streamOffsetsByIndex = oldIndicesByNewIndex
            .mapIndexedNotNull { newIndex, oldIndex -> oldOffsets[oldIndex]?.let { newIndex to it } }
            .toMap()
            .toMutableMap()
    }

    fun currentMetadataDurationMs(): Long? {
        val index = activePlayerRef.currentMediaItemIndex.coerceAtLeast(0)
        return queue.getOrNull(index)?.durationMs?.takeIf { it > 0L }
    }

    fun currentSessionPositionMs(): Long? {
        val player = activePlayerRef
        val index = player.currentMediaItemIndex.takeIf { it in queue.indices } ?: return null
        return queue[index].absolutePosition(index, player.currentPosition.coerceAtLeast(0L))
    }

    fun currentSessionBufferedPositionMs(): Long? {
        val player = activePlayerRef
        val index = player.currentMediaItemIndex.takeIf { it in queue.indices } ?: return null
        val absolute = queue[index].absolutePosition(index, player.bufferedPosition.coerceAtLeast(0L))
        return currentMetadataDurationMs()?.let { absolute.coerceAtMost(it) } ?: absolute
    }

    fun shuffleQueue() {
        if (queue.size < 2) return
        cancelCrossfade()
        val player = activePlayerRef
        val currentIndex = player.currentMediaItemIndex.coerceAtLeast(0)
        val currentTrack = queue.getOrNull(currentIndex)
        val currentPlaybackSessionId = playSessionIdsByIndex[currentIndex]
        val currentOffset = streamOffsetsByIndex[currentIndex]
        val currentPosition = player.currentPosition.coerceAtLeast(0)
        val wasPlaying = player.isPlaying
        // The playing item can stay exactly where it is in the player (no reload,
        // no gap) when it can just be moved to the front of the new order.
        val keepCurrent = !isCasting && currentTrack != null && player.mediaItemCount == queue.size
        val shuffledTail = queue
            .filterNot { it.id == currentTrack?.id }
            .shuffled(Random(System.nanoTime()))
        queue = if (currentTrack != null) listOf(currentTrack) + shuffledTail else shuffledTail
        queueShuffled = true
        guestDjAttemptSignature = null
        // Indices are about to be reassigned, so a suppression held against the old
        // ordering would land on an unrelated track and silently kill its crossfade.
        suppressCrossfadeIndex = -1
        transcodeSkipLoggedIndex = -1
        crossfadeSkipLoggedIndex = -1
        playSessionIdsByIndex = queue.indices
            .associateWith { index ->
                currentPlaybackSessionId.takeIf { index == 0 && currentTrack != null }
                    ?: UUID.randomUUID().toString()
            }
            .toMutableMap()
        streamOffsetsByIndex = queue
            .mapIndexedNotNull { index, track ->
                track.streamStartOffset().takeIf { it > 0 }?.let { index to it }
            }
            .toMap()
            .toMutableMap()
        if (keepCurrent) {
            // Its stream is the one already open, so it keeps that stream's offset.
            if (currentOffset != null) streamOffsetsByIndex[0] = currentOffset else streamOffsetsByIndex.remove(0)
            player.moveMediaItem(currentIndex, 0)
            player.replaceMediaItems(1, player.mediaItemCount, activeMediaItems().drop(1))
        } else {
            player.setMediaItems(
                activeMediaItems(),
                0,
                currentPosition,
            )
            player.prepare()
            if (wasPlaying) playActive() else player.pause()
        }
        schedulePrefetch(0)
        publishState()
        persistSession()
    }

    fun setSleepTimer(durationMs: Long) {
        require(durationMs > 0L) { "Sleep timer duration must be positive" }
        sleepTimerJob?.cancel()
        sleepTimerMode = SleepTimerMode.TIMED
        sleepTimerEndsAtMs = System.currentTimeMillis() + durationMs
        sleepTimerJob = scope.launch {
            while (isActive) {
                val remaining = sleepTimerEndsAtMs - System.currentTimeMillis()
                if (remaining <= 0L) {
                    sleepTimerJob = null
                    fadeAndPauseForSleepTimer(completedTrack = false)
                    return@launch
                }
                publishState()
                delay(minOf(remaining, SLEEP_TIMER_TICK_MS))
            }
        }
        publishState()
    }

    fun setSleepTimerEndOfTrack() {
        sleepTimerJob?.cancel()
        sleepTimerMode = SleepTimerMode.END_OF_TRACK
        sleepTimerEndsAtMs = 0L
        publishState()
    }

    fun cancelSleepTimer() {
        clearSleepTimer()
        publishState()
    }

    fun setAudiobookSpeed(speed: Float) {
        scope.launch { settings.setAudiobookSpeed(speed) }
    }

    fun setGuestDjEnabled(enabled: Boolean) {
        val player = activePlayerRef
        val current = queue.getOrNull(player.currentMediaItemIndex.coerceAtLeast(0))
        guestDjEnabled = enabled &&
            player.repeatMode == Player.REPEAT_MODE_OFF &&
            current?.guestDjEligible == true
        guestDjLoading = false
        guestDjAttemptSignature = null
        publishState()
        // Persist immediately: otherwise the toggle only reaches disk on the next
        // unrelated persist, and a process kill in between loses it.
        persistSession()
        if (guestDjEnabled) maybeInjectGuestDj()
    }

    fun cycleRepeatMode() {
        val player = activePlayerRef
        val nextMode = when (player.repeatMode) {
            Player.REPEAT_MODE_OFF -> PlaybackRepeatMode.ALL
            Player.REPEAT_MODE_ALL -> PlaybackRepeatMode.ONE
            else -> PlaybackRepeatMode.OFF
        }
        player.repeatMode = nextMode.toPlayerRepeatMode()
        if (player !== this.player) this.player.repeatMode = nextMode.toPlayerRepeatMode()
        castPlayer?.takeIf { it !== player }?.repeatMode = nextMode.toPlayerRepeatMode()
        if (nextMode != PlaybackRepeatMode.OFF && guestDjEnabled) {
            guestDjEnabled = false
            guestDjLoading = false
            guestDjAttemptSignature = null
        }
        scope.launch { settings.setPlaybackRepeatMode(nextMode.name) }
        publishState()
    }

    private fun resetRepeatForNewSession() {
        player.repeatMode = Player.REPEAT_MODE_OFF
        castPlayer?.repeatMode = Player.REPEAT_MODE_OFF
        scope.launch { settings.setPlaybackRepeatMode(PlaybackRepeatMode.OFF.name) }
    }

    private fun applyPlaybackSpeed(indexOverride: Int? = null) {
        val player = activePlayerRef
        val index = indexOverride ?: player.currentMediaItemIndex.coerceAtLeast(0)
        val speed = if (queue.getOrNull(index)?.contentKind == ContentKind.AUDIOBOOK) audiobookSpeed else 1f
        player.playbackParameters = PlaybackParameters(speed, 1f)
    }

    private fun mediaItem(
        track: PlaybackTrack,
        startOffsetMs: Long,
        playbackSessionId: String,
    ): MediaItem {
        val metadataBuilder = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setAlbumTitle(track.album)
            .setArtworkUri(track.imageUrl?.let(Uri::parse))
        val duration = track.durationMs?.takeIf { it > 0 }
        if (duration != null) {
            metadataBuilder.setDurationMs(duration)
            metadataBuilder.setExtras(
                Bundle().apply {
                    putString(PlatformMediaMetadata.METADATA_KEY_MEDIA_ID, track.id)
                    putString(PlatformMediaMetadata.METADATA_KEY_TITLE, track.title)
                    putString(PlatformMediaMetadata.METADATA_KEY_ARTIST, track.artist)
                    putString(PlatformMediaMetadata.METADATA_KEY_ALBUM, track.album)
                    putLong(PlatformMediaMetadata.METADATA_KEY_DURATION, duration)
                },
            )
        } else {
            Log.w(TAG, "Track ${track.id} has no Emby duration for MediaSession metadata")
        }
        val metadata = metadataBuilder.build()
        // Prefer a persistently downloaded file (offline playback) for any track —
        // a local file is seekable, so long-form resume is handled by the player
        // rather than a server offset. Otherwise fall back to the transient prefetch
        // cache (track-start music only) or streaming.
        val localUri = downloadStore.localUri(track.id)
            ?: if (startOffsetMs == 0L && !track.isLongForm) prefetchCache.cachedUri(track.id) else null

        val remoteUri = if (track.seeksInPlayer) {
            staticStreamUrl(track.id, playbackSessionId)
        } else {
            streamUrl(track.id, startOffsetMs, playbackSessionId)
        }
        return MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(localUri ?: Uri.parse(remoteUri))
            .setMediaMetadata(metadata)
            .build()
    }

    private fun activeMediaItems(): List<MediaItem> =
        if (isCasting) castMediaItems() else localMediaItems()

    private fun activeMediaItem(index: Int): MediaItem =
        if (isCasting) castMediaItem(index) else localMediaItem(index)

    private fun localMediaItems(): List<MediaItem> =
        queue.indices.map(::localMediaItem)

    private fun localMediaItem(index: Int): MediaItem =
        mediaItem(
            track = queue[index],
            startOffsetMs = streamOffsetsByIndex[index] ?: 0L,
            playbackSessionId = playbackSessionId(index),
        )

    private fun castMediaItems(): List<MediaItem> =
        queue.indices.map(::castMediaItem)

    private fun castMediaItem(index: Int): MediaItem {
        val track = queue[index]
        val metadataBuilder = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setAlbumTitle(track.album)
            .setArtworkUri(castImageUrl(track.imageUrl)?.let(Uri::parse))
        track.durationMs?.takeIf { it > 0L }?.let { metadataBuilder.setDurationMs(it) }
        return MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(Uri.parse(castStreamUrl(track.id, playbackSessionId(index))))
            .setMimeType(CAST_MIME)
            .setMediaMetadata(metadataBuilder.build())
            .build()
    }

    private fun streamUrl(itemId: String, startOffsetMs: Long, playbackSessionId: String): String {
        val snap = settings.snapshot()
        val base = snap.serverUrl?.trimEnd('/')
            ?: throw IllegalStateException("No Emby server configured")
        val userId = snap.userId?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Not signed in")
        val path = if (startOffsetMs > 0) "stream" else "universal"
        val builder = Uri.parse("$base/Audio/${Uri.encode(itemId)}/$path")
            .buildUpon()
            .appendQueryParameter("UserId", userId)
            .appendQueryParameter("MaxStreamingBitrate", "140000000")
            .appendQueryParameter("Container", if (startOffsetMs > 0) "mp3" else "mp3,aac,m4a,mp4,m4b,flac,webma,webm,wav,ogg")
            .appendQueryParameter("AudioCodec", if (startOffsetMs > 0) "mp3" else "mp3,aac,flac,vorbis,opus")
            .appendQueryParameter("TranscodingContainer", "mp3")
            .appendQueryParameter("TranscodingProtocol", "http")
            .appendQueryParameter("PlaySessionId", playbackSessionId)
        if (startOffsetMs > 0) {
            builder
                .appendQueryParameter("Static", "false")
                .appendQueryParameter("MediaSourceId", "mediasource_$itemId")
                .appendQueryParameter("StartTimeTicks", startOffsetMs.msToTicks().toString())
        }
        return builder.build().toString()
    }

    /**
     * The original file, unmodified, with byte-range support — no transcode and no
     * `StartTimeTicks`. The player seeks it directly, so this URL never changes for
     * the life of the item and a seek costs one range request.
     *
     * Deliberately minimal: with `Static=true` Emby ignores the transcoding
     * parameters, and sending them anyway invites a future reader to think they do
     * something here.
     */
    private fun staticStreamUrl(itemId: String, playbackSessionId: String): String {
        val snap = settings.snapshot()
        val base = snap.serverUrl?.trimEnd('/')
            ?: throw IllegalStateException("No Emby server configured")
        val userId = snap.userId?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Not signed in")
        return Uri.parse("$base/Audio/${Uri.encode(itemId)}/stream")
            .buildUpon()
            .appendQueryParameter("UserId", userId)
            .appendQueryParameter("Static", "true")
            .appendQueryParameter("MediaSourceId", "mediasource_$itemId")
            .appendQueryParameter("PlaySessionId", playbackSessionId)
            .build()
            .toString()
    }

    private fun castStreamUrl(itemId: String, playbackSessionId: String): String {
        val snap = settings.snapshot()
        val base = castBase()
            ?: throw IllegalStateException("No Cast server configured")
        val token = snap.accessToken?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Not signed in")
        val userId = snap.userId?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Not signed in")
        return Uri.parse("$base/Audio/${Uri.encode(itemId)}/universal")
            .buildUpon()
            .appendQueryParameter("UserId", userId)
            .appendQueryParameter("DeviceId", snap.deviceId)
            .appendQueryParameter("MaxStreamingBitrate", "140000000")
            .appendQueryParameter("Container", "mp3")
            .appendQueryParameter("AudioCodec", "mp3")
            .appendQueryParameter("TranscodingContainer", "mp3")
            .appendQueryParameter("TranscodingProtocol", "http")
            .appendQueryParameter("api_key", token)
            .appendQueryParameter("PlaySessionId", playbackSessionId)
            .build()
            .toString()
    }

    private fun castImageUrl(imageUrl: String?): String? {
        val url = imageUrl ?: return null
        val snap = settings.snapshot()
        val base = castBase()
        val rebased = if (base != null) {
            snap.serverUrl?.trimEnd('/')?.let { url.replace(it, base) } ?: url
        } else {
            url
        }
        val token = snap.accessToken?.takeIf { it.isNotBlank() } ?: return rebased
        if (rebased.contains("api_key=")) return rebased
        val separator = if (rebased.contains('?')) '&' else '?'
        return "$rebased${separator}api_key=$token"
    }

    private fun castBase(): String? {
        val snap = settings.snapshot()
        return snap.castServerUrl?.takeIf { it.isNotBlank() }?.trimEnd('/')
            ?: snap.serverUrl?.trimEnd('/')
    }

    private val isCasting: Boolean
        get() = activePlayerRef === castPlayer

    private fun localPlayerPosition(index: Int, absolutePositionMs: Long): Long =
        (absolutePositionMs - (streamOffsetsByIndex[index] ?: 0L)).coerceAtLeast(0L)

    private fun playbackSessionId(index: Int): String =
        playSessionIdsByIndex.getOrPut(index) { UUID.randomUUID().toString() }

    private fun refreshHeaders() {
        httpDataSourceFactory.setDefaultRequestProperties(playbackHeaders())
    }

    private fun playbackHeaders(): LinkedHashMap<String, String> {
        val snap = settings.snapshot()
        return linkedMapOf(
            "X-Emby-Authorization" to buildString {
                append("MediaBrowser ")
                append("Client=\"liquidWave\", ")
                append("Device=\"${Build.MODEL}\", ")
                append("DeviceId=\"${snap.deviceId}\", ")
                append("Version=\"${BuildConfig.VERSION_NAME}\"")
            },
        ).also { headers ->
            snap.accessToken?.takeIf { it.isNotBlank() }?.let { headers["X-Emby-Token"] = it }
        }
    }

    /** Start playback only after the foreground service/session are connected. */
    private fun playActive() {
        ensurePlaybackService()
        activePlayerRef.play()
    }

    /**
     * Ask the system to start the playback service, but only when we don't already
     * have a live connection to it.
     *
     * Every `startForegroundService()` creates a contract that the service must call
     * `startForeground()` in time, or Android ANRs the process. This used to fire
     * unconditionally on every [playActive] call, and a real ANR trace showed it
     * being issued in bursts — 11 starts, several within milliseconds of each other
     * — when playback kept retrying. One of those went unmatched and killed the app
     * mid-ride. Skipping the call once connected (and rate-limiting it otherwise)
     * keeps a retry loop from ever stacking up service starts. The service also has
     * its own foreground watchdog as a second line of defence.
     */
    private fun ensurePlaybackService() {
        if (notificationController?.isConnected != true) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastServiceStartMs >= SERVICE_START_DEBOUNCE_MS) {
                lastServiceStartMs = now
                val intent = Intent(context, SonicPlaybackService::class.java)
                ContextCompat.startForegroundService(context, intent)
            }
        }
        connectNotificationController()
    }

    private fun connectNotificationController() {
        if (notificationControllerFuture != null) return
        val token = SessionToken(context, ComponentName(context, SonicPlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        notificationControllerFuture = future
        future.addListener(
            { runCatching { notificationController = future.get() } },
            ContextCompat.getMainExecutor(context),
        )
    }

    private fun releaseNotificationController() {
        notificationControllerFuture?.let { MediaController.releaseFuture(it) }
        notificationControllerFuture = null
        notificationController = null
    }

    private fun publishState() {
        val player = activePlayerRef
        val index = player.currentMediaItemIndex.coerceAtLeast(0)
        val streamOffset = streamOffsetsByIndex[index] ?: 0L
        val position = streamOffset + player.currentPosition.coerceAtLeast(0)
        val originalDuration = queue.getOrNull(index)?.durationMs
        val currentTrack = queue.getOrNull(index)
        val duration = if (streamOffset > 0) {
            originalDuration ?: player.duration.takeIf { it != C.TIME_UNSET } ?: 0
        } else {
            player.duration.takeIf { it != C.TIME_UNSET } ?: originalDuration ?: 0
        }
        val nextState = PlaybackUiState(
            currentTrack = currentTrack,
            queue = queue,
            currentIndex = index,
            isPlaying = player.isPlaying,
            isBuffering = player.playbackState == Player.STATE_BUFFERING,
            playbackError = player.playerError?.friendlyMessage(),
            shuffleEnabled = queueShuffled,
            repeatMode = player.repeatMode.toPlaybackRepeatMode(),
            canSkipPrevious = player.hasPreviousMediaItem(),
            canSkipNext = player.hasNextMediaItem(),
            positionMs = position,
            durationMs = duration.coerceAtLeast(0),
            bufferedMs = streamOffset + player.bufferedPosition.coerceAtLeast(0),
            sleepTimerMode = sleepTimerMode,
            sleepTimerRemainingMs = sleepTimerRemainingMs(),
            audiobookSpeed = audiobookSpeed,
            skipBackSeconds = skipBackSeconds,
            skipForwardSeconds = skipForwardSeconds,
            guestDjEnabled = guestDjEnabled,
            guestDjAvailable = currentTrack?.guestDjEligible == true && player.repeatMode == Player.REPEAT_MODE_OFF,
            guestDjLoading = guestDjLoading,
            isCasting = isCasting,
            castVolume = castVolume.takeIf { isCasting } ?: CastVolumeState(),
            offlinePrefetch = offlinePrefetch,
            crossfadeFromTrack = crossfadeFromTrack,
            crossfadeBlendMs = crossfadeBlendMs,
        )
        if (isCasting && currentTrack != null) {
            lastCastIndex = index
            lastCastPositionMs = position
        }
        val previous = lastReportedState
        if (previous.currentTrack?.id != null && previous.currentTrack.id != nextState.currentTrack?.id) {
            val completedByCrossfade = crossfadeInProgress &&
                crossfadeFromTrack?.id == previous.currentTrack.id &&
                crossfadeFromIndex == previous.currentIndex
            reportStopped(previous, completedByCrossfade = completedByCrossfade)
        }
        // Set the primary player's normalisation gain whenever the current track
        // changes (independent of play state, so it's correct before the first frame).
        if (nextState.currentTrack != null && nextState.currentTrack.id != lastNormalizedTrackId) {
            applyNormalizationGain(nextState.currentTrack.id)
        }
        if (nextState.currentTrack != null && nextState.currentTrack.id != lastStartedItemId && nextState.isPlaying) {
            reportStarted(nextState.currentTrack, nextState.positionMs, nextState.currentIndex)
        }
        if (nextState.currentTrack != null && previous.currentIndex != nextState.currentIndex) {
            applyPlaybackSpeed()
            schedulePrefetch(nextState.currentIndex)
        }
        lastReportedState = nextState
        _state.value = nextState
    }

    private fun maybeFireEndOfTrackSleepTimer() {
        if (sleepTimerMode != SleepTimerMode.END_OF_TRACK || sleepTimerFiring) return
        val state = lastReportedState
        val track = state.currentTrack ?: return
        if (track.contentKind != ContentKind.AUDIOBOOK) return
        if (state.durationMs <= 0L) return
        val remaining = state.durationMs - state.positionMs
        if (remaining in 1..SLEEP_TIMER_FADE_MS) {
            scope.launch { fadeAndPauseForSleepTimer(completedTrack = true) }
        }
    }

    private suspend fun fadeAndPauseForSleepTimer(completedTrack: Boolean) {
        if (sleepTimerFiring) return
        sleepTimerFiring = true
        val player = activePlayerRef
        val currentJob = currentCoroutineContext()[Job]
        sleepTimerJob?.takeIf { it != currentJob }?.cancel()
        sleepTimerJob = null
        cancelCrossfade()
        val startingVolume = player.volume.coerceIn(0f, 1f).takeIf { it > 0f } ?: 1f
        val steps = (SLEEP_TIMER_FADE_MS / SLEEP_TIMER_FADE_STEP_MS).toInt().coerceAtLeast(1)
        repeat(steps) { step ->
            val progress = (step + 1).toFloat() / steps
            player.volume = startingVolume * (1f - progress)
            delay(SLEEP_TIMER_FADE_STEP_MS)
        }
        if (completedTrack) {
            val state = lastReportedState
            reportStopped(state.copy(positionMs = state.durationMs.coerceAtLeast(state.positionMs)))
        }
        player.pause()
        player.volume = 1f
        sleepTimerFiring = false
        clearSleepTimer()
        publishState()
    }

    private fun clearSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        sleepTimerMode = SleepTimerMode.OFF
        sleepTimerEndsAtMs = 0L
    }

    private fun sleepTimerRemainingMs(): Long =
        when (sleepTimerMode) {
            SleepTimerMode.TIMED -> (sleepTimerEndsAtMs - System.currentTimeMillis()).coerceAtLeast(0L)
            SleepTimerMode.END_OF_TRACK -> {
                val state = lastReportedState
                (state.durationMs - state.positionMs).takeIf { state.durationMs > 0L }?.coerceAtLeast(0L) ?: 0L
            }
            SleepTimerMode.OFF -> 0L
        }

    // Normalized song identity for dedup across duplicate library items: the same
    // song can exist under several Emby item ids, so id alone isn't enough.
    private fun contentKey(title: String, artist: String?): String =
        "${title.trim().lowercase()} ${artist?.trim()?.lowercase().orEmpty()}"

    private fun PlaybackTrack.contentKey(): String = contentKey(title, artist)

    private fun LibraryItem.contentKey(): String = contentKey(title, subtitle)

    private fun maybeInjectGuestDj() {
        if (!guestDjEnabled || guestDjLoading) return
        val player = activePlayerRef
        if (player.repeatMode != Player.REPEAT_MODE_OFF) {
            clearGuestDjState()
            publishState()
            return
        }
        val index = player.currentMediaItemIndex.takeIf { it in queue.indices } ?: return
        val current = queue[index]
        if (!current.guestDjEligible) {
            clearGuestDjState()
            publishState()
            return
        }
        val remaining = queue.lastIndex - index
        if (remaining >= GUEST_DJ_TRIGGER_REMAINING) return
        val signature = "$index:${current.id}:${queue.size}:${queue.lastOrNull()?.id}"
        if (signature == guestDjAttemptSignature) return
        guestDjAttemptSignature = signature
        guestDjLoading = true
        publishState()
        scope.launch {
            val result = runCatching { guestDjCandidates(current.id) }
            result.onSuccess { injected ->
                // Dedupe by item id AND by a normalized title+artist key. A library
                // with duplicate files holds the same song under several item ids;
                // those are all maximally similar to the seed, so one inject batch
                // can return three "different" tracks that are really one song
                // (the 36/37/38 repeat). The content key rejects those too.
                val additions = injected.newForQueue().take(GUEST_DJ_INJECT_COUNT)
                if (guestDjEnabled && additions.isNotEmpty()) {
                    appendGuestDjItems(additions)
                }
            }.onFailure { error ->
                Log.w(TAG, "Guest DJ injection failed", error)
            }
            guestDjLoading = false
            publishState()
        }
    }

    /** Music not already queued, by item id and by normalized title + artist (see the note above). */
    private fun List<LibraryItem>.newForQueue(): List<LibraryItem> {
        val seenIds = queue.map { it.id }.toMutableSet()
        val seenContent = queue.mapTo(mutableSetOf()) { it.contentKey() }
        return filter {
            it.contentKind == ContentKind.MUSIC &&
                seenIds.add(it.id) &&
                seenContent.add(it.contentKey())
        }
    }

    /**
     * What Guest DJ adds next. A queue built by the Artist Mix Creator keeps drawing
     * from the artists it was made from. Every other queue gets songs sonically
     * similar to the current track, as it always has, and so does an artist mix whose
     * artists have nothing new left or whose coordinator predates `exclude_ids` (it
     * returns the same picks again, which all count as already queued).
     */
    private suspend fun guestDjCandidates(currentTrackId: String): List<LibraryItem> {
        val count = bufferedCoordinatorTrackCount(GUEST_DJ_INJECT_COUNT)
        if (artistMixArtists.isNotEmpty()) {
            val fromArtists = runCatching {
                val picks = coordinator.artistMix(
                    ArtistMixRequestDto(
                        artists = artistMixArtists,
                        // Generous per artist: the coordinator pools them, shuffles, then
                        // cuts to [count], so an artist that has run out is simply skipped.
                        perArtist = count,
                        length = count,
                        excludeIds = queue.takeLast(GUEST_DJ_EXCLUDE_LIMIT).map { it.id },
                    ),
                ).tracks
                library.itemsByIds(picks.map { it.id }).newForQueue()
            }.onFailure { Log.w(TAG, "Guest DJ could not extend the artist mix", it) }
                .getOrDefault(emptyList())
            if (fromArtists.isNotEmpty()) return fromArtists
        }
        return coordinator.injectQueue(
            QueueInjectRequestDto(currentTrackId = currentTrackId, queueLength = count),
        ).injected.let { tracks -> library.itemsByIds(tracks.map { it.id }) }
    }

    private fun appendGuestDjItems(items: List<LibraryItem>) {
        if (items.isEmpty()) return
        val tracks = items.map { it.toPlaybackTrack() }
        val startIndex = queue.size
        tracks.forEachIndexed { offset, _ ->
            playSessionIdsByIndex[startIndex + offset] = UUID.randomUUID().toString()
        }
        queue = queue + tracks
        fetchLoudness(tracks.map { it.id })
        activePlayerRef.addMediaItems(
            tracks.mapIndexed { offset, track ->
                val index = startIndex + offset
                if (isCasting) {
                    castMediaItem(index)
                } else {
                    mediaItem(track, startOffsetMs = 0L, playbackSessionId = playbackSessionId(index))
                }
            },
        )
        schedulePrefetch(activePlayerRef.currentMediaItemIndex.coerceAtLeast(0))
    }

    private fun clearGuestDjState() {
        guestDjEnabled = false
        guestDjLoading = false
        guestDjAttemptSignature = null
    }

    private val PlaybackTrack.guestDjEligible: Boolean
        get() = contentKind == ContentKind.MUSIC || (contentKind == ContentKind.UNKNOWN && !isLongForm)

    private fun schedulePrefetch(anchorIndex: Int) {
        if (isCasting) {
            prefetchJob?.cancel()
            prefetchSignature = null
            setOfflinePrefetchState(OfflinePrefetchState(OfflinePrefetchStatus.UNAVAILABLE))
            return
        }
        val queueSnapshot = queue
        val upcoming = queueSnapshot
            .drop(anchorIndex + 1)
            .take(prefetchAheadCount)
            .filterNot { it.isLongForm }
        if (upcoming.isEmpty()) {
            prefetchJob?.cancel()
            prefetchSignature = null
            setOfflinePrefetchState(OfflinePrefetchState())
            return
        }
        val readyIds = upcoming
            .filter { prefetchCache.isCached(it.id) }
            .mapTo(mutableSetOf()) { it.id }
        setOfflinePrefetchState(
            OfflinePrefetchState(
                status = if (readyIds.size == upcoming.size) {
                    OfflinePrefetchStatus.READY
                } else {
                    OfflinePrefetchStatus.WARMING
                },
                readyCount = readyIds.size,
                targetCount = upcoming.size,
            ),
        )
        val signature = buildString {
            append(anchorIndex)
            append(':')
            append(queueSnapshot.joinToString(",") { it.id })
        }
        if (signature == prefetchSignature) return
        prefetchSignature = signature
        prefetchJob?.cancel()
        prefetchJob = scope.launch(Dispatchers.IO) {
            prefetchCache.deleteTracks(queueSnapshot.take(anchorIndex).map { it.id })
            // Those behind-anchor tracks had their MediaItems swapped to the local
            // cache files we just deleted. Revert them to streaming URLs so skipping
            // back re-streams instead of opening a missing file (ENOENT -> Source
            // error -> a player stuck in ERROR where play does nothing).
            if (anchorIndex > 0) {
                scope.launch { restoreStreamingItems(queueSnapshot, anchorIndex) }
            }
            val headers = playbackHeaders()
            upcoming.forEach { track ->
                val index = queueSnapshot.indexOfFirst { it.id == track.id }
                if (index <= anchorIndex) return@forEach
                val uri = prefetchCache.prefetch(
                    trackId = track.id,
                    streamUrl = streamUrl(track.id, 0L, UUID.randomUUID().toString()),
                    headers = headers,
                ) ?: return@forEach
                readyIds += track.id
                scope.launch {
                    if (prefetchSignature == signature) {
                        setOfflinePrefetchState(
                            OfflinePrefetchState(
                                status = if (readyIds.size == upcoming.size) {
                                    OfflinePrefetchStatus.READY
                                } else {
                                    OfflinePrefetchStatus.WARMING
                                },
                                readyCount = readyIds.size,
                                targetCount = upcoming.size,
                            ),
                        )
                    }
                }
                scope.launch {
                    if (queue.getOrNull(index)?.id == track.id && player.currentMediaItemIndex < index) {
                        Log.d(TAG, "Using prefetched file for ${track.id}: $uri")
                        player.replaceMediaItem(index, mediaItem(track, 0L, playbackSessionId(index)))
                    }
                }
            }
            scope.launch {
                if (prefetchSignature == signature && readyIds.isNotEmpty()) {
                    setOfflinePrefetchState(
                        OfflinePrefetchState(
                            status = OfflinePrefetchStatus.READY,
                            readyCount = readyIds.size,
                            targetCount = upcoming.size,
                        ),
                    )
                }
            }
        }
    }

    private fun setOfflinePrefetchState(next: OfflinePrefetchState) {
        if (offlinePrefetch == next) return
        offlinePrefetch = next
        val current = _state.value
        if (current.offlinePrefetch != next) {
            _state.value = current.copy(offlinePrefetch = next)
        }
    }

    /**
     * Rebuild the MediaItems for the already-played tracks before [beforeIndex]
     * as streaming URLs. Their prefetch cache files have just been deleted, so
     * [mediaItem] now resolves them to the network stream rather than a dangling
     * local file. Never touches the current item, so playback is not disturbed.
     */
    private fun restoreStreamingItems(queueSnapshot: List<PlaybackTrack>, beforeIndex: Int) {
        val current = player.currentMediaItemIndex
        for (index in 0 until beforeIndex.coerceAtMost(player.mediaItemCount)) {
            if (index == current) continue
            val track = queue.getOrNull(index) ?: continue
            if (queueSnapshot.getOrNull(index)?.id != track.id) continue
            player.replaceMediaItem(
                index,
                mediaItem(track, streamOffsetsByIndex[index] ?: 0L, playbackSessionId(index)),
            )
        }
    }

    /**
     * Self-heal a source error caused by a dangling local prefetch URI (the cache
     * file was evicted out from under a still-referenced MediaItem). Re-resolve the
     * current item to a streaming URL and resume, so the player never gets stuck in
     * ERROR — where play() is a no-op and only skipping forward escapes.
     */
    /**
     * Last-chance recovery when the primary player fails. Every failure is written to
     * [PlaybackErrorLog] first — logcat can't hold field errors long enough to read.
     *
     * Two recoverable cases:
     * - The item came from the PREFETCH CACHE, whatever the error. The cache can't
     *   tell good bytes from bad, so a corrupt or truncated copy (a download cut
     *   short when the bike stopped) used to fail with a raw decoder error and
     *   stop dead — and rebuilding the item would have picked the same file again.
     *   Drop the copy and stream it fresh, keeping the position.
     * - A cached file that was evicted under the player (FILE_NOT_FOUND).
     *
     * Each track gets one retry a minute, so a file that keeps failing can't loop.
     */
    private fun recoverFromSourceError(error: PlaybackException) {
        val index = player.currentMediaItemIndex.takeIf { it in queue.indices }
        val track = index?.let { queue[it] }
        val uri = player.currentMediaItem?.localConfiguration?.uri
        val fromCache = prefetchCache.isCacheUri(uri)
        val source = when {
            fromCache -> "prefetch cache"
            uri?.scheme == "file" || uri?.scheme == "content" -> "download"
            else -> "stream"
        }
        val now = System.currentTimeMillis()
        val lastRetry = track?.let { sourceRetryAt[it.id] } ?: 0L
        val retryAllowed = track != null && now - lastRetry > SOURCE_RETRY_COOLDOWN_MS
        val recoverable = fromCache || error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND
        val willRetry = recoverable && retryAllowed

        errorLog.record(
            event = "${error.errorCodeName} — ${track?.title ?: "?"} (${track?.id ?: "?"})",
            details = listOf(
                "source: $source",
                "position: ${player.currentPosition} ms",
                "action: ${if (willRetry) "dropped cached copy, retrying from server" else "none"}",
            ) + errorLog.causeLines(error),
        )
        Log.w(TAG, "Playback error (${error.errorCodeName}) from $source on ${track?.id}", error)

        if (!willRetry || index == null || track == null) return
        sourceRetryAt[track.id] = now
        if (fromCache) prefetchCache.invalidate(track.id)
        val wasPlaying = player.playWhenReady
        val position = player.currentPosition.coerceAtLeast(0L)
        player.replaceMediaItem(
            index,
            mediaItem(queue[index], streamOffsetsByIndex[index] ?: 0L, playbackSessionId(index)),
        )
        player.seekTo(index, position)
        player.prepare()
        if (wasPlaying) playActive()
    }

    // Per-track time of the last source-error retry; bounds recovery to one
    // attempt a minute so a file or stream that keeps failing can't spin.
    private val sourceRetryAt = mutableMapOf<String, Long>()

    private fun Int.toPlaybackRepeatMode(): PlaybackRepeatMode = when (this) {
        Player.REPEAT_MODE_ALL -> PlaybackRepeatMode.ALL
        Player.REPEAT_MODE_ONE -> PlaybackRepeatMode.ONE
        else -> PlaybackRepeatMode.OFF
    }

    private fun PlaybackRepeatMode.toPlayerRepeatMode(): Int = when (this) {
        PlaybackRepeatMode.ALL -> Player.REPEAT_MODE_ALL
        PlaybackRepeatMode.ONE -> Player.REPEAT_MODE_ONE
        PlaybackRepeatMode.OFF -> Player.REPEAT_MODE_OFF
    }

    private fun String.toPlayerRepeatMode(): Int = when (uppercase()) {
        PlaybackRepeatMode.ALL.name -> Player.REPEAT_MODE_ALL
        PlaybackRepeatMode.ONE.name -> Player.REPEAT_MODE_ONE
        else -> Player.REPEAT_MODE_OFF
    }

    private fun PlaybackTrack.resumePositionForPlayback(): Long {
        // Music never resumes from a stored position — only the live player
        // session carries one (pause, Android Auto handoff). Durable resume is
        // an audiobook/long-form concept; honouring server positions for music
        // replays stale skip/crossfade leftovers mid-song.
        if (!isLongForm) return 0
        val resume = playbackPositionMs.coerceAtLeast(0)
        val duration = durationMs
        if (duration != null && resume !in 1 until (duration - RESUME_END_PADDING_MS)) return 0
        return (resume - LONG_FORM_RESUME_PREROLL_MS).coerceAtLeast(0)
    }

    // Long-form (durable resume, server-offset /stream seek, no crossfade,
    // Played-on-completion) is driven by the explicit content kind when known.
    // Duration is only a fallback for UNKNOWN sources (e.g. mixed playlists) so a
    // long *music* track no longer masquerades as an audiobook (false resume,
    // suppressed crossfade) and a short audiobook chapter still resumes.
    private val PlaybackTrack.isLongForm: Boolean
        get() = when (contentKind) {
            ContentKind.AUDIOBOOK -> true
            ContentKind.MUSIC -> false
            ContentKind.UNKNOWN -> (durationMs ?: 0L) >= LONG_FORM_MIN_DURATION_MS
        }

    /**
     * True when Emby can hand us the original file and the player can seek it
     * itself — so we ask for `Static=true` and never involve the server in a seek.
     *
     * Only long-form takes this route. Music already streams fine and its seeks
     * are cheap, so there's no reason to widen the blast radius.
     *
     * Why it matters: seeking a *transcoded* stream costs a full server round trip,
     * because Emby keys a transcode to its start offset and ExoPlayer marks the
     * chunked result unseekable. On a 14-hour audiobook that meant every scrub
     * re-encoded from the new position — seconds of silence per attempt, and the
     * reason a ±15s button was unusable before this. Served statically, Emby
     * answers byte ranges (verified: a range request 700 MB into an m4b returns
     * 206 immediately), so a seek is one HTTP request and no transcode at all.
     *
     * Fails safe: an unknown container means "assume transcoding" and keep the
     * server-offset path, matching willTranscode's rule.
     */
    private val PlaybackTrack.streamsDirectly: Boolean
        get() {
            val known = container?.trim()?.lowercase() ?: return false
            return known in DIRECT_PLAY_CONTAINERS
        }

    /** Long-form we can serve whole and seek in the player, like a download. */
    private val PlaybackTrack.seeksInPlayer: Boolean
        get() = isLongForm && streamsDirectly

    private fun PlaybackTrack.streamStartOffset(): Long =
        // A downloaded file is a normal seekable local file: no server-side offset;
        // the resume position is applied by the player instead (playerStartPosition).
        // A directly-streamable long-form source behaves the same way — that's the
        // whole point of serving it statically.
        if (isLongForm && !downloadStore.isTrackDownloaded(id) && !streamsDirectly) {
            resumePositionForPlayback()
        } else {
            0L
        }

    private fun PlaybackTrack.playerStartPosition(index: Int): Long =
        resumePositionForPlayback() - (streamOffsetsByIndex[index] ?: 0L)

    private fun PlaybackTrack.absolutePosition(index: Int, playerPositionMs: Long): Long =
        (streamOffsetsByIndex[index] ?: 0L) + playerPositionMs

    /**
     * Tells Emby the current stream session for [index] is finished, so it reaps
     * that PlaySessionId's transcode instead of leaving it running.
     *
     * Deliberately narrower than [reportStopped], which is for playback actually
     * ending: that one also marks the track played when it's near the end and
     * writes a resume position. Neither is right mid-seek — seeking from the last
     * minute of a book would mark it finished. This only closes the server job.
     *
     * Reports the position being seeked TO rather than away from: the new session
     * reports progress there within a second anyway, and if the app dies in that
     * gap it's better for resume to land where the user asked to be.
     */
    private fun retireStreamSession(index: Int, track: PlaybackTrack, positionMs: Long) {
        val staleSessionId = playSessionIdsByIndex[index] ?: return
        val queueSize = queue.size
        scope.launch {
            runCatching {
                embyApi.reportPlaybackStopped(
                    PlaybackReportDto(
                        itemId = track.id,
                        positionTicks = positionMs.msToTicks(),
                        playSessionId = staleSessionId,
                        isPaused = true,
                        playlistIndex = index,
                        playlistLength = queueSize,
                    ),
                )
            }
        }
    }

    /** Reopens the stream at [positionMs] via `/stream?StartTimeTicks=` (server-side seek). */
    private fun seekViaStreamOffset(index: Int, track: PlaybackTrack, positionMs: Long) {
        val nextOffset = positionMs.coerceAtLeast(0)
        val wasPlaying = player.isPlaying
        // Emby keys transcode jobs by PlaySessionId: re-requesting /stream with a
        // new StartTimeTicks but the same session returns the ALREADY-RUNNING job
        // — audio keeps coming from the old position while the position counter
        // shows the seek target. A fresh id forces a new job that honours the
        // offset (verified against Emby 4.10 for wma/mp3/m4b sources).
        //
        // Retiring the OLD id first is what stops that from leaking. Emby keeps
        // one transcode per PlaySessionId, so abandoning an id abandons its
        // ffmpeg: the job keeps running, pinned to a core, with nothing reading
        // it. Every seek left one behind. Audiobooks always land here — long-form
        // forces needsServerSeek for anything streamed — so a book burned a fresh
        // transcode per scrub: twelve against one m4b in forty seconds on
        // 2026-09-07, five of which outlived the session and held all four cores
        // for twelve minutes. Music mostly escaped it, needing to be both
        // transcoded and unseekable to reach this path at all.
        retireStreamSession(index = index, track = track, positionMs = nextOffset)
        playSessionIdsByIndex[index] = UUID.randomUUID().toString()
        streamOffsetsByIndex[index] = nextOffset
        player.replaceMediaItem(
            index,
            mediaItem(track, nextOffset, playbackSessionId(index)),
        )
        player.seekTo(index, 0L)
        player.prepare()
        if (wasPlaying) playActive() else player.pause()
    }

    /**
     * Two-phase crossfade driver, polled while playing. Phase 1 *arms* a few
     * seconds before the blend point by preloading the outgoing track's tail on
     * the secondary player (buffered while paused, so there's no gap when it
     * starts). Phase 2 *fires* at the blend point: it starts the buffered tail,
     * advances the primary to the next track, and ramps their volumes past each
     * other. Never runs for audiobooks (long-form), repeat-one, the last track,
     * or a next track that is long-form.
     */
    /**
     * Crossfade skips were silent, so "why didn't it blend?" was unanswerable from a log.
     * Throttled to one line per (index, reason) so the poll loop can't spam it.
     */
    private fun logCrossfadeSkip(index: Int, reason: String) {
        if (crossfadeSkipLoggedIndex == index && crossfadeSkipLoggedReason == reason) return
        crossfadeSkipLoggedIndex = index
        crossfadeSkipLoggedReason = reason
        val title = queue.getOrNull(index)?.title ?: "?"
        Log.w(TAG, "Crossfade skipped ($reason): $title")
    }

    private fun maybeStartCrossfade() {
        if (crossfadeInProgress) return
        val snap = settings.snapshot()
        if (!snap.crossfadeEnabled) {
            cancelCrossfade()
            return
        }
        if (!player.isPlaying) return
        if (player.repeatMode == Player.REPEAT_MODE_ONE) {
            logCrossfadeSkip(-1, "repeat-one")
            return
        }
        val index = player.currentMediaItemIndex.coerceAtLeast(0)
        if (crossfadeArmed && crossfadeArmedIndex != index) {
            cancelCrossfade()
        }
        // Don't blend a track the user manually seeked to the end of.
        if (index == suppressCrossfadeIndex) {
            logCrossfadeSkip(index, "seeked into the blend window")
            return
        }
        val current = queue.getOrNull(index) ?: return
        if (current.isLongForm) return
        if ((streamOffsetsByIndex[index] ?: 0L) > 0L) {
            logCrossfadeSkip(index, "stream offset ${streamOffsetsByIndex[index]}ms (server-side start)")
            return
        }
        val nextIndex = player.nextMediaItemIndex
        if (nextIndex == C.INDEX_UNSET) {
            logCrossfadeSkip(index, "no next track")
            return
        }
        val next = queue.getOrNull(nextIndex) ?: return
        if (next.isLongForm) return
        // Crossfade needs BOTH tracks to direct-play. A track Emby transcodes (e.g.
        // WMA) can't be blended: the helper's second transcode races the primary's
        // stream and can restart it — heard as the first track looping until you
        // skip. Do a clean cut instead. An unknown container counts as transcoding
        // (see willTranscode) — failing open here is what let the loop come back
        // three times.
        //
        // KNOWN ROUGH EDGE: returning here also skips the edge trimming below, so a
        // skipped transition plays the outgoing track's silent outro AND the
        // incoming track's silent intro in full — audibly a long gap rather than a
        // tight cut. Worth applying the trim to plain cuts too.
        if (current.willTranscode() || next.willTranscode()) {
            if (crossfadeArmed && crossfadeArmedIndex == index) cancelCrossfade()
            if (transcodeSkipLoggedIndex != index) {
                transcodeSkipLoggedIndex = index
                Log.w(
                    TAG,
                    "Crossfade skipped (transcode): ${current.title} (${current.container}) " +
                        "-> ${next.title} (${next.container})",
                )
            }
            return
        }
        val duration = player.duration.takeIf { it != C.TIME_UNSET } ?: return
        val crossfadeMs = snap.crossfadeDurationMs.toLong()
        // Anchor the blend on where the music actually ENDS, not the file's
        // nominal end — otherwise a mastered fade-out means the blend spends
        // its window mixing near-silence (the "lull" at transitions, #38).
        val blendEnd = if (crossfadeArmed) crossfadeArmedBlendEndMs else blendEndMs(current.id, duration)
        val tailFromMs = (blendEnd - crossfadeMs).coerceAtLeast(0)
        val remaining = blendEnd - player.currentPosition.coerceAtLeast(0)

        if (!crossfadeArmed && remaining in 1..(crossfadeMs + CROSSFADE_PRELOAD_MS)) {
            armCrossfade(current, tailFromMs, index)
            crossfadeArmedBlendEndMs = blendEnd
        }
        if (!crossfadeArmed || crossfadeArmedIndex != index || crossfadeFireJob != null) return
        val helperHasTailBuffered = fadePlayerReady &&
            (fadePlayer?.bufferedPosition ?: 0L) >= tailFromMs + CROSSFADE_BUFFER_MARGIN_MS
        when {
            // Fire on a precise schedule, not on the next 50ms poll after the
            // blend point: the helper's tail starts at tailFromMs, so any firing
            // lag replays audio the primary has already played past that mark —
            // heard as a stutter at the start of the blend.
            helperHasTailBuffered && remaining - crossfadeMs <= CROSSFADE_FIRE_LEAD_MS ->
                scheduleCrossfadeFire(crossfadeMs, blendEnd)
            !helperHasTailBuffered && remaining <= MIN_CROSSFADE_START_MS -> {
                Log.w(TAG, "Crossfade helper was not ready; preserving normal transition")
                cancelCrossfade()
            }
        }
    }

    /**
     * Where the outgoing track's blend should complete: its measured effective
     * end (skipping a silent tail / the inaudible part of a fade-out), else the
     * file's full duration — which is also the fallback whenever the coordinator
     * hasn't measured the track or the user turned trimming off.
     */
    /**
     * Whether Emby will transcode this track (so it can't be crossfaded reliably —
     * see the direct-play gate in the blend loop). A null/unknown container is
     * assumed direct-play so the common case never regresses.
     */
    /**
     * Whether Emby will transcode this track, which makes it unsafe to crossfade:
     * the blend opens a second stream of the same track and the concurrent
     * transcode restarts it, so the track loops until the user skips.
     *
     * An unknown container fails SAFE (treated as "will transcode"). It used to
     * fail open, which is how this bug came back four times: each fix plugged one
     * path that dropped `container`, but any future path that dropped it silently
     * re-enabled the loop. The costs are wildly asymmetric — a needless clean cut
     * is barely noticeable, a looping track ruins a ride.
     */
    private fun PlaybackTrack.willTranscode(): Boolean {
        val c = container?.lowercase()
        if (c == null) {
            // If this shows up routinely, containers aren't reaching the player and
            // crossfade is being disabled far more than intended — the fix then is
            // to carry `container` authoritatively from the coordinator rather than
            // through per-screen conversions.
            Log.w(TAG, "Crossfade skipped (unknown container): $title")
            return true
        }
        return c !in DIRECT_PLAY_CONTAINERS
    }

    private fun blendEndMs(trackId: String, duration: Long): Long {
        if (!trimEdgesEnabled || trackId == lateEdgesTrackId) return duration
        val end = edgesByTrackId[trackId]?.endMs ?: return duration
        // Never blend past the file, and ignore a degenerate value that would
        // leave no room for the blend.
        return end.coerceIn(1L, duration)
    }

    /**
     * Where the INCOMING track should start: past its leading silence, so the
     * blend fades in on music rather than dead air. 0 (the file's start) unless
     * a meaningful intro was measured — a sub-second trim isn't worth a seek.
     */
    private fun blendStartMs(trackId: String?): Long {
        if (!trimEdgesEnabled || trackId == null) return 0L
        val start = edgesByTrackId[trackId]?.startMs ?: return 0L
        return if (start >= CROSSFADE_MIN_INTRO_TRIM_MS) start else 0L
    }

    /**
     * Drag the helper onto the primary's playhead while it is still MUTED.
     *
     * Both are playing the same outgoing track, but the helper starts ~110 ms
     * behind: warming its AudioTrack is exactly what makes it lose that time,
     * and nothing corrected for it. At the handoff swap the two copies then
     * comb-filter instead of reinforcing, partially cancelling into a ~3 dB dip
     * at the 50/50 point. That dip used to hide inside the outgoing track's
     * fade-out; anchoring the blend on the music (#38) moved it into loud audio
     * and made it obvious.
     *
     * Correcting by seeking is only safe here because the helper is silent, so
     * a re-buffer costs nothing audible. Each seek itself takes time, during
     * which the primary moves on, so this converges rather than fixing it in
     * one shot — and gives up rather than fighting a helper that will not
     * settle (an out-of-sync blend still beats no blend).
     */
    /**
     * Learn the helper's start latency from what actually happened.
     *
     * The helper is seeked and buffered at an exact position while paused, so
     * its content position is not in doubt — the ONLY error is that `play()`
     * takes time to produce audio, and it silently loses exactly that much
     * ground. So rather than servo the two players together with corrective
     * seeks (which re-introduce the very latency they correct, and oscillated
     * badly in practice), start the helper that much EARLIER and let it land
     * aligned by construction.
     *
     * [offsetMs] is the residual measured at the swap: positive = helper still
     * behind = we started it too late. Smoothed because it varies a little per
     * transition, and clamped so one bad reading can't wreck later blends.
     */
    private fun learnHelperStartLatency(offsetMs: Long) {
        val route = currentAudioRouteKey()
        val corrected = helperStartLatencyMs + offsetMs
        val smoothed = helperStartLatencyMs + ((corrected - helperStartLatencyMs) * HELPER_LATENCY_SMOOTHING).toLong()
        helperStartLatencyMs = smoothed.coerceIn(0L, HELPER_LATENCY_MAX_MS)
        Log.d(
            TAG,
            "Helper start latency [$route]: residual=${offsetMs}ms -> estimate=${helperStartLatencyMs}ms",
        )
        // Keep it across process death so the next session starts calibrated.
        val snapshot = latencyByRoute.toMap()
        scope.launch { runCatching { helperLatencyStore.save(snapshot) } }
    }

    /**
     * A stable key for the current audio output, so the learned helper latency is
     * remembered per route rather than shared across wildly different ones.
     *
     * Unrecognised outputs fall back to their raw platform type ("type_N"), which
     * still gives them their own slot — better than lumping them in with the
     * speaker and re-learning every time.
     */
    private fun currentAudioRouteKey(): String {
        val type = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager
                    .getAudioDevicesForAttributes(platformMediaAttributes)
                    .firstOrNull()
                    ?.type
            } else {
                null
            }
        }.getOrNull() ?: return legacyAudioRouteKey()
        return when (type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth"
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired"
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_ACCESSORY,
            -> "usb"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
            else -> "type_$type"
        }
    }

    @Suppress("DEPRECATION")
    private fun legacyAudioRouteKey(): String = when {
        audioManager.isBluetoothA2dpOn -> "bluetooth"
        audioManager.isWiredHeadsetOn -> "wired"
        else -> "speaker"
    }

    /**
     * Waits out the exact time to the blend point, then fires. Re-reads the live
     * position after every sleep so a stall/rebuffer during the wait can't make
     * the blend fire early; a pause cancels the job via cancelCrossfade.
     */
    private fun scheduleCrossfadeFire(crossfadeMs: Long, blendEndMs: Long) {
        // Lazy start so the job reference is assigned before the body can run
        // (Main.immediate would otherwise execute a no-wait fire synchronously
        // inside launch). endCrossfade owns cancelling/clearing the reference.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            // Phase 1: start the helper MUTED before the blend point, so its
            // AudioTrack is warm and already rendering when we swap to it.
            //
            // Start EARLY by the measured start latency: play() doesn't produce
            // audio instantly, and the helper silently loses exactly that much
            // ground, landing behind the primary. Two copies of the same track
            // a hundred-odd ms apart comb-filter instead of reinforcing, which
            // dips the level at the swap — the artifact #38 exposed by moving
            // the blend out of the fade-out and into loud music.
            while (isActive) {
                if (player.duration == C.TIME_UNSET) break
                val wait = (blendEndMs - player.currentPosition) - crossfadeMs -
                    CROSSFADE_HELPER_PREROLL_MS - helperStartLatencyMs
                if (wait <= 0) break
                delay(wait)
            }
            if (!crossfadeArmed) return@launch
            fadePlayer?.let {
                it.volume = 0f
                it.play()
            }
            // Phase 2: precise wait to the blend point itself.
            while (isActive) {
                if (player.duration == C.TIME_UNSET) break
                val wait = (blendEndMs - player.currentPosition) - crossfadeMs
                if (wait <= 0) break
                delay(wait)
            }
            if (!crossfadeArmed) return@launch
            val remaining = blendEndMs - player.currentPosition
            if (remaining <= 0) {
                // The track ended (or ran past its effective end) under us; let
                // the normal transition stand.
                cancelCrossfade()
                return@launch
            }
            fireCrossfade(blendDurationMs = remaining.coerceAtMost(crossfadeMs))
        }
        crossfadeFireJob = job
        job.start()
    }

    private fun armCrossfade(outgoing: PlaybackTrack, tailFromMs: Long, index: Int) {
        crossfadeArmed = true
        crossfadeArmedIndex = index
        fadePlayerReady = false
        // Use the normal direct-play source and seek to the tail. Reopening the
        // track through Emby's transcoder is too slow for a reliable handoff.
        // A fresh helper starts with playWhenReady=false, so the tail buffers
        // paused (no audio) until the blend point.
        val helper = fadePlayerInstance()
        helper.volume = 0f
        helper.playWhenReady = false
        // The helper plays the OUTGOING track's tail, so normalise it to that
        // track's level (fireCrossfade switches the primary to the incoming
        // track's gain when it advances).
        fadeGain.gain = normalizationGainFor(outgoing.id)
        // The helper is a concurrent Emby playback request. Reusing the
        // primary queue's PlaySessionId lets a helper transcode replace the
        // server-side stream context, so the primary's next item can receive
        // the wrong bytes and fail extraction during the handoff.
        helper.setMediaItem(
            mediaItem(
                track = outgoing,
                startOffsetMs = 0L,
                playbackSessionId = UUID.randomUUID().toString(),
            ),
        )
        // A preroll before the tail: the helper starts rendering this stretch
        // muted so its AudioTrack is warm when the blend point arrives.
        helper.seekTo((tailFromMs - CROSSFADE_HELPER_PREROLL_MS).coerceAtLeast(0))
        helper.prepare()
        Log.d(
            TAG,
            "Crossfade armed index=$index tailFromMs=$tailFromMs playWhenReady=${helper.playWhenReady}",
        )
    }

    private fun fireCrossfade(blendDurationMs: Long) {
        val helper = fadePlayer ?: run {
            // Helper went away (released) — fall back to a normal transition.
            cancelCrossfade()
            return
        }
        crossfadeInProgress = true
        crossfadeArmed = false
        crossfadeTargetIndex = player.nextMediaItemIndex
        // Capture the outgoing track before advancing so Now Playing can dissolve
        // its artwork over the blend (publishState reads these).
        crossfadeFromIndex = player.currentMediaItemIndex.coerceAtLeast(0)
        crossfadeFromTrack = queue.getOrNull(crossfadeFromIndex)
        crossfadeBlendMs = blendDurationMs
        // The helper has been rendering muted since the preroll; make sure it is
        // actually running in case the fire happened before phase 1 could start
        // it (a late fire inside the blend window).
        if (!helper.isPlaying) helper.play()
        // Residual offset between the two copies of the outgoing track. Near
        // zero means the swap below sums cleanly; a large value means they
        // comb-filter and the swap dips. Feed it back so the next blend starts
        // the helper by a better-calibrated amount.
        val helperOffsetMs = player.currentPosition - helper.currentPosition
        Log.d(TAG, "Crossfade fired durationMs=$blendDurationMs helperOffsetMs=$helperOffsetMs")
        learnHelperStartLatency(helperOffsetMs)
        crossfadeJob?.cancel()
        crossfadeJob = scope.launch {
            // Micro-crossfade the outgoing track from the primary to the warm
            // helper. alignHelperToPrimary() has already dragged the two copies
            // onto the same playhead, so this swap is between (near-)identical
            // signals and stays at constant level; a hard cut here was instead
            // audible as a hole at the transition.
            val swapSteps = (CROSSFADE_SWAP_MS / CROSSFADE_RAMP_STEP_MS).toInt().coerceAtLeast(1)
            for (step in 1..swapSteps) {
                val f = step.toFloat() / swapSteps
                // LINEAR, not equal-power: the two players carry the SAME
                // (correlated) content here, so the halves must sum to unity —
                // an equal-power pair summed +3dB and was audible as a brief
                // loudness bump right at the blend point.
                helper.volume = f
                player.volume = 1f - f
                Log.d(
                    TAG,
                    "Blend swap $step/$swapSteps pVol=${player.volume} hVol=${helper.volume} " +
                        "hPos=${helper.currentPosition} hState=${helper.playbackState} " +
                        "hPlaying=${helper.isPlaying} fadeGain=${fadeGain.gain}",
                )
                delay(CROSSFADE_RAMP_STEP_MS)
            }
            player.volume = 0f
            // Apply the incoming track's normalisation gain only now that the
            // primary is silent and about to leave the outgoing track: the
            // playback thread can push the next item's first buffers through
            // the sink before the listener-driven publishState() applies it,
            // which briefly played the incoming at the outgoing track's gain.
            queue.getOrNull(crossfadeTargetIndex)?.let { applyNormalizationGain(it.id) }
            // Advance the primary; the helper keeps the outgoing track audible
            // while the next decoder becomes ready. Skip the seek if the track
            // ended naturally during the swap (the player already advanced).
            // Start the incoming track past its leading silence so the blend
            // fades in on music rather than dead air (#38).
            if (player.currentMediaItemIndex == crossfadeFromIndex) {
                val introMs = blendStartMs(queue.getOrNull(crossfadeTargetIndex)?.id)
                if (introMs > 0 && crossfadeTargetIndex in queue.indices) {
                    player.seekTo(crossfadeTargetIndex, introMs)
                } else {
                    player.seekToNextMediaItem()
                }
            }
            // Do not spend the fade duration while the incoming decoder is
            // buffering. The outgoing helper remains at full volume meanwhile.
            var readyWaitMs = 0L
            while (
                player.playbackState != Player.STATE_READY &&
                readyWaitMs < CROSSFADE_INCOMING_READY_TIMEOUT_MS
            ) {
                delay(CROSSFADE_READY_POLL_MS)
                readyWaitMs += CROSSFADE_READY_POLL_MS
            }
            if (player.playbackState != Player.STATE_READY) {
                Log.w(TAG, "Incoming track missed crossfade readiness timeout")
                endCrossfade()
                return@launch
            }
            Log.d(TAG, "Crossfade ramp starting after readyWaitMs=$readyWaitMs")
            val steps = (blendDurationMs / CROSSFADE_RAMP_STEP_MS).toInt().coerceAtLeast(1)
            // The incoming ease is time-capped, not just fraction-based: the
            // outgoing's own mastered fade-out plus the incoming's intro make
            // the transition naturally quiet, so the incoming must reach full
            // volume fast to fill it. The outgoing ease keeps the fraction —
            // its only job is softening cold endings.
            val fadeInFraction = (CROSSFADE_MAX_FADE_IN_MS.toFloat() / blendDurationMs)
                .coerceAtMost(CROSSFADE_EDGE_FRACTION)
            for (step in 1..steps) {
                val f = step.toFloat() / steps
                // Both tracks mix at FULL volume through the middle of the
                // blend: tracks usually carry their own mastered fade-out and
                // intro, so shaping the whole blend double-fades them and
                // audibly dips the combined level. Only the edges are eased so
                // a cold start or ending can't produce a hard seam.
                val fadeIn = (f / fadeInFraction).coerceAtMost(1f)
                val fadeOut = ((1f - f) / CROSSFADE_EDGE_FRACTION).coerceAtMost(1f)
                player.volume = sin(fadeIn * (PI.toFloat() / 2f))
                helper.volume = sin(fadeOut * (PI.toFloat() / 2f))
                if (step % 16 == 1) {
                    Log.d(
                        TAG,
                        "Blend trace f=$f pVol=${player.volume} hVol=${helper.volume} " +
                            "pPos=${player.currentPosition} hPos=${helper.currentPosition} " +
                            "pState=${player.playbackState} hState=${helper.playbackState} " +
                            "hPlaying=${helper.isPlaying} mainGain=${mainGain.gain} " +
                            "fadeGain=${fadeGain.gain}",
                    )
                }
                delay(CROSSFADE_RAMP_STEP_MS)
            }
            endCrossfade()
        }
    }

    private fun endCrossfade() {
        crossfadeFireJob?.cancel()
        crossfadeFireJob = null
        crossfadeJob?.cancel()
        crossfadeJob = null
        // Fully release the helper so no second decoder lingers during normal
        // single-track playback.
        releaseFadePlayer()
        player.volume = 1f
        crossfadeInProgress = false
        crossfadeArmed = false
        crossfadeArmedIndex = -1
        crossfadeTargetIndex = -1
        crossfadeFromTrack = null
        crossfadeFromIndex = -1
        crossfadeBlendMs = 0
        publishState()
    }

    /** Aborts any armed or in-flight crossfade and restores the primary's volume. */
    private fun cancelCrossfade() {
        if (!crossfadeInProgress && !crossfadeArmed) return
        endCrossfade()
    }

    /**
     * Linear gain for a track from its measured loudness, levelling toward
     * [NORMALIZATION_TARGET_LUFS]. Returns 1.0 (unity) when normalisation is off
     * or we have no loudness for the track. The dB range is clamped so a very
     * quiet track gets a sane boost cap and a very loud one isn't crushed.
     */
    private fun normalizationGainFor(trackId: String): Float {
        if (!normalizationEnabled) return 1f
        val lufs = lufsByTrackId[trackId] ?: return 1f
        val gainDb = (NORMALIZATION_TARGET_LUFS - lufs)
            .coerceIn(NORMALIZATION_MIN_GAIN_DB, NORMALIZATION_MAX_GAIN_DB)
        return 10.0.pow(gainDb / 20.0).toFloat()
    }

    /** Apply the primary player's gain for [trackId] (called on each track change). */
    private fun applyNormalizationGain(trackId: String) {
        normalizationRampJob?.cancel()
        normalizationPending = false
        lastNormalizedTrackId = trackId
        mainGain.gain = normalizationGainFor(trackId)
    }

    /**
     * Apply loudness that arrived while its track was already loaded. Eased in
     * when audible, so the level doesn't jump mid-song, and held back during a
     * blend, where the two players' gains are being managed already.
     */
    private fun applyLateNormalizationGain() {
        if (crossfadeInProgress) {
            normalizationPending = true
            return
        }
        normalizationPending = false
        val trackId = lastReportedState.currentTrack?.id ?: return
        // An armed helper holds this same track, still muted: keep its level matched.
        if (crossfadeArmed) fadeGain.gain = normalizationGainFor(trackId)
        if (!player.isPlaying) {
            applyNormalizationGain(trackId)
            return
        }
        normalizationRampJob?.cancel()
        lastNormalizedTrackId = trackId
        val from = mainGain.gain
        normalizationRampJob = scope.launch {
            for (step in 1..NORMALIZATION_RAMP_STEPS) {
                val f = step.toFloat() / NORMALIZATION_RAMP_STEPS
                mainGain.gain = from + (normalizationGainFor(trackId) - from) * f
                delay(NORMALIZATION_RAMP_STEP_MS)
            }
        }
    }

    /**
     * Polled while playing: fetch loudness/edges for any queued track the
     * coordinator hasn't answered for yet, backing off after failures.
     */
    private fun ensurePlaybackData() {
        if (normalizationPending && !crossfadeInProgress) applyLateNormalizationGain()
        val current = queue
        if (current === playbackDataCheckedQueue) return
        if (playbackDataInFlight.isNotEmpty()) return
        if (SystemClock.elapsedRealtime() < playbackDataRetryAtMs) return
        if (settings.snapshot().coordinatorUrl.isNullOrBlank()) return
        val missing = current.map { it.id }.filter { it !in playbackDataAnswered }
        if (missing.isEmpty()) {
            playbackDataCheckedQueue = current
        } else {
            fetchLoudness(missing)
        }
    }

    /** Fetch loudness and edges for a queue's tracks (best-effort; no coordinator → no-op). */
    private fun fetchLoudness(ids: List<String>) {
        // Either value can be missing on its own, so having one isn't enough to skip a track.
        val unknown = ids
            .filter { (it !in lufsByTrackId || it !in edgesByTrackId) && it !in playbackDataInFlight }
            .distinct()
        playbackDataAnswered.addAll(ids.filter { it in lufsByTrackId && it in edgesByTrackId })
        if (unknown.isEmpty()) return
        playbackDataInFlight.addAll(unknown)
        scope.launch {
            val result = runCatching { coordinator.loudness(LoudnessRequestDto(unknown)) }
            playbackDataInFlight.removeAll(unknown.toSet())
            val response = result.getOrElse { error ->
                val wait = (PLAYBACK_DATA_RETRY_MS shl playbackDataFailures.coerceAtMost(5))
                    .coerceAtMost(PLAYBACK_DATA_RETRY_MAX_MS)
                playbackDataFailures++
                playbackDataRetryAtMs = SystemClock.elapsedRealtime() + wait
                // Type only: messages can carry the server address.
                Log.w(TAG, "Loudness/edges fetch failed (${error.javaClass.simpleName}); retry in ${wait}ms")
                return@launch
            }
            playbackDataFailures = 0
            playbackDataRetryAtMs = 0L
            playbackDataAnswered.addAll(unknown)
            Log.d(
                TAG,
                "Loudness/edges fetched: asked=${unknown.size} loudness=${response.loudness.size} " +
                    "edges=${response.edges.size}",
            )
            // One call returns both loudness (volume normalisation) and edges
            // (crossfade trimming); either map may be empty independently, so
            // don't bail early on one being absent.
            lufsByTrackId.putAll(response.loudness)
            markLateEdges(response.edges)
            edgesByTrackId.putAll(response.edges)
            // Re-apply for whatever is playing now that its loudness may be known.
            applyLateNormalizationGain()
        }
    }

    /**
     * If the playing track is already at (or almost at) the blend point its new
     * edges imply, there's no time to buffer the helper there: blending on them
     * would replay audio already heard. Leave that one track on its full duration.
     */
    private fun markLateEdges(edges: Map<String, TrackEdgesDto>) {
        val trackId = lastReportedState.currentTrack?.id ?: return
        val end = edges[trackId]?.endMs ?: return
        val crossfadeMs = settings.snapshot().crossfadeDurationMs.toLong()
        val untilBlend = end - crossfadeMs - player.currentPosition
        lateEdgesTrackId = trackId.takeIf { untilBlend < CROSSFADE_FIRE_LEAD_MS + LATE_EDGES_MARGIN_MS }
    }

    private fun reportStarted(track: PlaybackTrack, positionMs: Long, index: Int) {
        lastStartedItemId = track.id
        val sessionId = playbackSessionId(index)
        scope.launch {
            runCatching {
                embyApi.reportPlaybackStarted(
                    PlaybackReportDto(
                        itemId = track.id,
                        positionTicks = positionMs.msToTicks(),
                        playSessionId = sessionId,
                        isPaused = false,
                    ),
                )
            }
        }
    }

    private fun reportProgressIfDue() {
        val state = lastReportedState
        if (state.currentTrack == null) return
        if (state.playbackError != null) return
        reportProgress(state, force = false)
    }

    private fun reportProgress(
        state: PlaybackUiState,
        force: Boolean,
        eventName: String = "TimeUpdate",
    ) {
        val track = state.currentTrack ?: return
        if (state.playbackError != null) return
        val now = System.currentTimeMillis()
        if (!force && now - lastProgressReportMs < PROGRESS_REPORT_INTERVAL_MS) return
        lastProgressReportMs = now
        val sessionId = playbackSessionId(state.currentIndex)
        scope.launch {
            runCatching {
                embyApi.reportPlaybackProgress(
                    PlaybackReportDto(
                        itemId = track.id,
                        positionTicks = state.positionMs.msToTicks(),
                        playSessionId = sessionId,
                        isPaused = !state.isPlaying,
                        playlistIndex = state.currentIndex,
                        playlistLength = state.queue.size,
                        eventName = eventName,
                    ),
                )
            }
            // Durable resume is written for long-form only. Music must never
            // accumulate server-side positions (stale skip/crossfade leftovers
            // would replay mid-song), and a rolling Played=false write would
            // wipe played status earned in other sessions/clients.
            if (track.isLongForm) {
                val synced = runCatching { syncLongFormResume(track, state.positionMs) }.isSuccess
                recordDownloadProgress(track, state.positionMs, played = false, synced = synced)
            }
        }
    }

    /** Persist a downloaded long-form position locally; flush any offline backlog when online. */
    private suspend fun recordDownloadProgress(
        track: PlaybackTrack,
        positionMs: Long,
        played: Boolean,
        synced: Boolean,
        flushNow: Boolean = false,
    ) {
        if (!downloadStore.isTrackDownloaded(track.id)) return
        val pos = if (played) 0L else durableResumePosition(track, positionMs)
        // The book's chapter order is the current queue (downloaded long-form items),
        // so advancing keeps a single resume point and earlier chapters don't pull
        // resume backward — locally or, after flush, on Emby.
        val orderedIds = queue.filter { it.isLongForm && downloadStore.isTrackDownloaded(it.id) }.map { it.id }
        downloadProgress.setBookmark(orderedIds, track.id, pos, played, syncedToServer = synced, flushNow = flushNow)
        if (synced) flushPendingProgress()
    }

    /** Push positions saved while offline up to Emby once a write succeeds (we're online). */
    private fun flushPendingProgress() {
        val pending = downloadProgress.unsynced()
        if (pending.isEmpty()) return
        scope.launch {
            pending.forEach { (itemId, prog) ->
                val ok = runCatching {
                    writeUserDataById(itemId, prog.positionMs, prog.played)
                }.isSuccess
                if (ok) downloadProgress.markSynced(itemId)
            }
        }
    }

    /**
     * Final report for a track that is no longer current (transitioned away,
     * stopped, or replaced by a new queue). Completion — natural end, or a
     * crossfade handoff that fires up to the fade duration early — marks the
     * item Played with its position cleared, for both music and audiobook
     * chapters; chapter completion is what lets a book resume from the right
     * chapter when no chapter holds a mid position. A music track stopped
     * mid-way reports position 0 (skipped is skipped) and leaves UserData
     * untouched so earlier played status survives.
     */
    private fun reportStopped(state: PlaybackUiState, completedByCrossfade: Boolean = false) {
        val track = state.currentTrack ?: return
        val completed = track.isCompletedAt(state.positionMs, completedByCrossfade)
        val reportPositionMs = if (completed || track.isLongForm) state.positionMs else 0L
        val sessionId = playbackSessionId(state.currentIndex)
        scope.launch {
            runCatching {
                embyApi.reportPlaybackStopped(
                    PlaybackReportDto(
                        itemId = track.id,
                        positionTicks = reportPositionMs.msToTicks(),
                        playSessionId = sessionId,
                        isPaused = true,
                        playlistIndex = state.currentIndex,
                        playlistLength = state.queue.size,
                    ),
                )
            }
            val synced = when {
                completed -> runCatching { writeUserData(track, positionMs = 0L, played = true) }.isSuccess
                track.isLongForm -> runCatching { syncLongFormResume(track, state.positionMs) }.isSuccess
                else -> true
            }
            // A stop/transition is a good moment to persist the final position to disk.
            if (completed || track.isLongForm) {
                recordDownloadProgress(track, state.positionMs, played = completed, synced = synced, flushNow = true)
            }
        }
    }

    private fun PlaybackTrack.isCompletedAt(positionMs: Long, completedByCrossfade: Boolean): Boolean {
        val duration = durationMs ?: return false
        if (duration <= 0) return false
        var threshold = RESUME_END_PADDING_MS
        if (completedByCrossfade && !isLongForm) {
            // Only a blend that actually fired earns early completion credit.
            // Merely enabling crossfade must not turn a manual near-end stop or
            // skip into a completed listen.
            threshold = maxOf(threshold, crossfadeBlendMs + CROSSFADE_COMPLETION_SLACK_MS)
        }
        return positionMs >= duration - threshold
    }

    private suspend fun syncLongFormResume(track: PlaybackTrack, positionMs: Long) {
        writeUserData(track, durableResumePosition(track, positionMs), played = false)
    }

    private suspend fun writeUserData(track: PlaybackTrack, positionMs: Long, played: Boolean) =
        writeUserDataById(track.id, positionMs, played)

    private suspend fun writeUserDataById(itemId: String, positionMs: Long, played: Boolean) {
        val userId = settings.snapshot().userId?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Not signed in")
        embyApi.updateUserData(
            userId = userId,
            itemId = itemId,
            body = UserDataUpdateDto(
                playbackPositionTicks = positionMs.msToTicks(),
                played = played,
            ),
        )
    }

    private fun durableResumePosition(track: PlaybackTrack, positionMs: Long): Long {
        val position = positionMs.coerceAtLeast(0)
        if (position < RESUME_MIN_POSITION_MS) return 0
        val duration = track.durationMs ?: return position
        return if (position < duration - RESUME_END_PADDING_MS) position else 0
    }

    private fun Long.msToTicks(): Long = coerceAtLeast(0) * 10_000

    private fun PlaybackException.friendlyMessage(): String = when (errorCode) {
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "Couldn't open this stream"
        else -> "Playback failed"
    }

    private companion object {
        // Containers Emby can direct-play to this client — MIRRORS the "Container"
        // list sent in the stream URL. A source outside this set is transcoded, and
        // transcoded tracks are excluded from crossfade (the blend can't handle a
        // second concurrent transcode of the same track).
        val DIRECT_PLAY_CONTAINERS = setOf(
            "mp3", "aac", "m4a", "mp4", "m4b", "flac", "webma", "webm", "wav", "ogg",
        )

        // Volume normalisation target + safe gain range (EBU R128 LUFS / dB).
        // -14 LUFS is the common streaming reference; most masters sit louder than
        // this and are gently attenuated, while quiet tracks are boosted up to a
        // capped amount to avoid pumping or clipping.
        const val NORMALIZATION_TARGET_LUFS = -14.0
        const val NORMALIZATION_MIN_GAIN_DB = -15.0
        const val NORMALIZATION_MAX_GAIN_DB = 6.0
        // Easing for loudness that arrives mid-song (1s in total).
        const val NORMALIZATION_RAMP_STEPS = 20
        const val NORMALIZATION_RAMP_STEP_MS = 50L
        // Retry backoff for the loudness/edges fetch: 10s, doubling to 5 min.
        const val PLAYBACK_DATA_RETRY_MS = 10_000L
        const val PLAYBACK_DATA_RETRY_MAX_MS = 300_000L
        // Buffering time the helper needs, on top of the fire lead, to use new edges.
        const val LATE_EDGES_MARGIN_MS = 2_000L
        const val PROGRESS_REPORT_INTERVAL_MS = 3_000L
        const val RESUME_MIN_POSITION_MS = 5_000L
        const val RESUME_END_PADDING_MS = 5_000L
        const val LONG_FORM_MIN_DURATION_MS = 20 * 60 * 1000L
        const val LONG_FORM_RESUME_PREROLL_MS = 5_000L
        const val CROSSFADE_POLL_MS = 50L
        const val CROSSFADE_RAMP_STEP_MS = 25L
        const val CROSSFADE_READY_POLL_MS = 10L
        const val CROSSFADE_INCOMING_READY_TIMEOUT_MS = 1_500L
        const val CROSSFADE_PRELOAD_MS = 12_000L
        const val CROSSFADE_BUFFER_MARGIN_MS = 500L
        // How far ahead of the blend point a buffered helper may schedule its
        // precisely-timed fire. Must exceed the helper preroll so phase 1 can
        // start the muted helper on time; kept short so playback stalls can't
        // accrue much drift between scheduling and firing (re-checked anyway).
        // How far ahead of the blend the fire is scheduled. Must exceed the
        // preroll + HELPER_LATENCY_MAX_MS so phase 1 can start the helper on time.
        const val CROSSFADE_FIRE_LEAD_MS = 3_000L
        // Muted helper run-up before the blend point, warming its AudioTrack so
        // the swap has no cold-start hole. Must stay under CROSSFADE_FIRE_LEAD_MS
        // with room for helperStartLatencyMs on top.
        const val CROSSFADE_HELPER_PREROLL_MS = 800L
        // Helper start latency (see learnHelperStartLatency). Initial guess only
        // — measured at ~110-190ms on a Pixel 8 Pro — then learned per session.
        const val HELPER_START_LATENCY_INITIAL_MS = 120L
        const val HELPER_LATENCY_SMOOTHING = 0.6      // favour the new reading, but damp noise
        // A wild reading must not break later blends, but this has to clear real
        // Bluetooth latency: a headset needing ~1000ms sat pinned at the old 600ms
        // cap, so every blend replayed the last ~400ms of the outgoing track.
        const val HELPER_LATENCY_MAX_MS = 1_500L
        // Length of the equal-power handoff swap from primary to helper.
        const val CROSSFADE_SWAP_MS = 100L
        // Only skip an incoming track's intro if it's worth a seek — trimming a
        // couple of hundred ms costs a rebuffer for something nobody hears.
        const val CROSSFADE_MIN_INTRO_TRIM_MS = 500L
        const val MIN_CROSSFADE_START_MS = 2_000L
        const val CROSSFADE_COMPLETION_SLACK_MS = 1_000L
        // Fraction of the blend spent easing each edge (incoming in at the
        // start, outgoing out at the end); the middle mixes both at full volume.
        const val CROSSFADE_EDGE_FRACTION = 0.3f
        // Hard cap on the incoming ease-in so the next track fills the
        // transition quickly even on long blends.
        const val CROSSFADE_MAX_FADE_IN_MS = 750L
        const val PREFETCH_AHEAD_COUNT = 3
        const val SOURCE_RETRY_COOLDOWN_MS = 60_000L
        const val GUEST_DJ_TRIGGER_REMAINING = 3
        const val GUEST_DJ_INJECT_COUNT = 5
        const val GUEST_DJ_EXCLUDE_LIMIT = 1000
        const val CAST_MIME = "audio/mpeg"
        const val CAST_VOLUME_DEBOUNCE_MS = 80L
        const val CAST_VOLUME_PENDING_GRACE_MS = 1_500L
        const val CAST_VOLUME_RECONCILE_TOLERANCE = 0.015f
        const val SLEEP_TIMER_TICK_MS = 1_000L
        const val SLEEP_TIMER_FADE_MS = 3_000L
        const val SLEEP_TIMER_FADE_STEP_MS = 100L
        const val SESSION_PERSIST_THROTTLE_MS = 10_000L

        // Floor between startForegroundService() calls while no live connection to
        // the service exists, so a retry loop can't stack up unmatched starts.
        const val SERVICE_START_DEBOUNCE_MS = 1_000L
        const val TAG = "PlaybackController"
    }
}
