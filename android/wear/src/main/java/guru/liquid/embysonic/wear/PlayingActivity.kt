package guru.liquid.embysonic.wear

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status

/**
 * What the phone is doing. [start] changes each time music starts or resumes; it
 * is 0 when the phone didn't say (before 1.1.2, or an answer to the open app).
 */
data class PhoneState(
    val title: String,
    val artist: String,
    val playing: Boolean,
    val start: Long = 0L,
)

/**
 * The ongoing activity: the song's name on the watch face, leading to the media
 * controls. It stays for a while after a pause, so music can be resumed from it.
 *
 * It expires by itself if nothing confirms it, so losing the phone can't leave it
 * claiming that music is playing. The phone repeats itself well inside that time.
 *
 * What is showing is read back from the notification, not remembered, because this
 * process comes and goes.
 */
object PlayingActivity {

    private class Showing(val state: PhoneState, val at: Long)

    private val handler = Handler(Looper.getMainLooper())
    private var waiting: PhoneState? = null
    private var waitingPost: Runnable? = null
    private var dueAt = 0L

    /**
     * The watch puts up its own media icon each time music starts, and whichever of
     * the two is newest is the one on the watch face. Updating ours doesn't count,
     * so on each start it waits a moment and is then put up afresh.
     */
    @Synchronized
    fun update(context: Context, reported: PhoneState, ageMs: Long = 0L) {
        // Out of range, the phone's last word can arrive long after it was true.
        val lifeMs = (if (reported.playing) PLAYING_EXPIRES_MS else PAUSED_EXPIRES_MS) - ageMs.coerceAtLeast(0L)
        if (lifeMs <= 0 || (!reported.playing && reported.title.isBlank())) return hide(context)
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return

        val showing = showing(context)
        val state = if (reported.start != 0L) {
            reported
        } else {
            reported.copy(start = waiting?.start ?: showing?.state?.start ?: 0L)
        }
        if (!state.playing) {
            stopWaiting()
            // Nothing to keep if it never got as far as the watch face.
            if (showing != null && showing.state != state) post(context, state, lifeMs)
            return
        }
        if (showing != null && showing.state.playing && showing.state.start == state.start) {
            // The open app asks every few seconds; only redraw when it matters.
            val recent = System.currentTimeMillis() - showing.at in 0 until REDRAW_MS
            if (showing.state != state || !recent) post(context, state, lifeMs)
            return
        }

        // A start. If one is already waiting, keep its time and take the newer song.
        if (waiting == null) dueAt = SystemClock.uptimeMillis() + START_WAIT_MS
        waitingPost?.let(handler::removeCallbacks)
        val app = context.applicationContext
        val show = Runnable { postWaiting(app, state, lifeMs) }
        waiting = state
        waitingPost = show
        handler.postAtTime(show, dueAt)
    }

    @Synchronized
    fun hide(context: Context) {
        stopWaiting()
        NotificationManagerCompat.from(context).cancel(ID)
    }

    @Synchronized
    private fun postWaiting(context: Context, state: PhoneState, lifeMs: Long) {
        // A pause or a newer song may have got in just before.
        if (waiting !== state) return
        stopWaiting()
        NotificationManagerCompat.from(context).cancel(ID)
        post(context, state, lifeMs)
    }

    private fun stopWaiting() {
        waitingPost?.let(handler::removeCallbacks)
        waitingPost = null
        waiting = null
    }

    private fun showing(context: Context): Showing? {
        val ours = context.getSystemService(NotificationManager::class.java)
            .activeNotifications.firstOrNull { it.id == ID } ?: return null
        val extras = ours.notification.extras
        return Showing(
            PhoneState(
                title = extras.getString(KEY_TITLE).orEmpty(),
                artist = extras.getString(KEY_ARTIST).orEmpty(),
                playing = extras.getBoolean(KEY_PLAYING),
                start = extras.getLong(KEY_START),
            ),
            ours.postTime,
        )
    }

    // The permission is what areNotificationsEnabled() checks, in update().
    @SuppressLint("MissingPermission")
    private fun post(context: Context, state: PhoneState, lifeMs: Long) {
        val manager = NotificationManagerCompat.from(context)
        val channel = NotificationChannel(CHANNEL, "Now playing", NotificationManager.IMPORTANCE_DEFAULT)
        channel.setSound(null, null)
        channel.enableVibration(false)
        manager.createNotificationChannel(channel)

        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java)
                .setAction(MainActivity.ACTION_NOW_PLAYING)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val song = state.title.ifBlank { "Playing on your phone" }
        // On the watch face a symbol says paused: the word would crowd out the song.
        val icon = if (state.playing) R.drawable.ic_stat_playing else R.drawable.ic_stat_paused
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_playing)
            .setContentTitle(if (state.playing) song else "Paused · $song")
            .setContentText(state.artist)
            .setContentIntent(open)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setLocalOnly(true)
            .setTimeoutAfter(lifeMs)
            .addExtras(
                Bundle().apply {
                    putString(KEY_TITLE, state.title)
                    putString(KEY_ARTIST, state.artist)
                    putBoolean(KEY_PLAYING, state.playing)
                    putLong(KEY_START, state.start)
                },
            )
        OngoingActivity.Builder(context, ID, notification)
            .setStaticIcon(icon)
            .setTouchIntent(open)
            .setStatus(Status.Builder().addTemplate("#song#").addPart("song", Status.TextPart(song)).build())
            .build()
            .apply(context)
        manager.notify(ID, notification.build())
    }

    /** How long a start waits for the watch's own media icon. */
    const val START_WAIT_MS = 2_000L

    private const val CHANNEL = "playing"
    private const val ID = 1
    private const val REDRAW_MS = 60_000L

    /** Longer than two of the phone's reminders (WatchStatePublisher). */
    private const val PLAYING_EXPIRES_MS = 12 * 60_000L
    private const val PAUSED_EXPIRES_MS = 10 * 60_000L

    private const val KEY_TITLE = "lw.title"
    private const val KEY_ARTIST = "lw.artist"
    private const val KEY_PLAYING = "lw.playing"
    private const val KEY_START = "lw.start"
}
