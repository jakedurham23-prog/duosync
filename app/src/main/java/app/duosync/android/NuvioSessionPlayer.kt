package app.duosync.android

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import app.duosync.core.PlayerAdapter
import app.duosync.core.PlayerState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Reads and controls Nuvio through its standard Android media session.
 *
 * Nuvio (phone: com.nuvio.app, Android TV: com.nuvio.tv) publishes a MediaSession while a video
 * plays, with position, play/pause/buffering state and support for play, pause and seek-to. Android
 * exposes other apps' sessions only to apps the user granted notification access
 * ([SessionAccessService]); nothing here needs root or changes to Nuvio.
 */
class NuvioSessionPlayer(private val context: Context) : PlayerAdapter {

    override var onChanged: (() -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val manager = context.getSystemService(MediaSessionManager::class.java)
    private val listenerComponent = ComponentName(context, SessionAccessService::class.java)
    @Volatile private var controller: MediaController? = null
    @Volatile var accessGranted = false; private set
    @Volatile var controlledPackage: String? = null; private set

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list -> pick(list) }

    private val callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) { onChanged?.invoke() }
        override fun onMetadataChanged(metadata: MediaMetadata?) { onChanged?.invoke() }
        override fun onSessionDestroyed() {
            main.post { refresh() }
        }
    }

    /** Call from the main thread. Safe to call repeatedly (e.g. after access is granted). */
    fun start() {
        accessGranted = SessionAccessService.isEnabled(context)
        if (!accessGranted) return
        try {
            manager.removeOnActiveSessionsChangedListener(sessionsListener)
            manager.addOnActiveSessionsChangedListener(sessionsListener, listenerComponent, main)
            refresh()
        } catch (e: SecurityException) {
            accessGranted = false
            Log.w(TAG, "notification access missing", e)
        }
    }

    fun stop() {
        runCatching { manager.removeOnActiveSessionsChangedListener(sessionsListener) }
        controller?.unregisterCallback(callback)
        controller = null
    }

    fun refresh() {
        try { pick(manager.getActiveSessions(listenerComponent)) } catch (e: SecurityException) { accessGranted = false }
    }

    private fun pick(list: List<MediaController>?) {
        // Prefer a Nuvio session that is playing, then any Nuvio session.
        val nuvio = list.orEmpty().filter { it.packageName in NUVIO_PACKAGES }
        val best = nuvio.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: nuvio.firstOrNull()
        val cur = controller
        if (best?.sessionToken == cur?.sessionToken) return
        cur?.unregisterCallback(callback)
        controller = best
        controlledPackage = best?.packageName
        best?.registerCallback(callback, main)
        onChanged?.invoke()
    }

    override fun state(): PlayerState {
        val c = controller ?: return PlayerState.NONE
        val ps = c.playbackState ?: return PlayerState.NONE
        if (ps.state == PlaybackState.STATE_NONE || ps.state == PlaybackState.STATE_ERROR) return PlayerState.NONE
        val md = c.metadata
        val playing = ps.state == PlaybackState.STATE_PLAYING ||
            (ps.state == PlaybackState.STATE_BUFFERING && ps.playbackSpeed > 0f)
        val buffering = ps.state == PlaybackState.STATE_BUFFERING || ps.state == PlaybackState.STATE_CONNECTING
        val updatedAt = ps.lastPositionUpdateTime.takeIf { it > 0 } ?: SystemClock.elapsedRealtime()
        return PlayerState(
            available = true,
            positionMs = ps.position.coerceAtLeast(0L),
            sampledAtMs = updatedAt,
            // Nuvio's mpv session pauses its clock while buffering; Media3 reports speed 0 when paused.
            playing = playing || (buffering && wasPlaying),
            buffering = buffering,
            ended = ps.state == PlaybackState.STATE_STOPPED,
            speed = ps.playbackSpeed.takeIf { it > 0f }?.toDouble() ?: 1.0,
            durationMs = md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L,
            title = md?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: "",
        ).also { if (!buffering) wasPlaying = it.playing }
    }

    @Volatile private var wasPlaying = false

    override fun play() = onMain { controller?.transportControls?.play() }
    override fun pause() = onMain { controller?.transportControls?.pause() }
    override fun seekTo(positionMs: Long) = onMain { controller?.transportControls?.seekTo(positionMs.coerceAtLeast(0L)) }

    /** Transport controls are cheap binder calls; run them on the main thread, but don't block long. */
    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) { block(); return }
        val done = CountDownLatch(1)
        main.post { try { block() } finally { done.countDown() } }
        done.await(300, TimeUnit.MILLISECONDS)
    }

    companion object {
        private const val TAG = "NuvioSessionPlayer"
        /** Nuvio phone, Android TV, Play Store and debug builds. */
        val NUVIO_PACKAGES = setOf("com.nuvio.app", "com.nuvio.tv", "com.nuvio.appdebug", "com.nuviodebug.com", "com.nuvio.tv.debug")
    }
}
