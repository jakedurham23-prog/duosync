package app.duosync.core

/** Monotonic clock in milliseconds (Android: SystemClock.elapsedRealtime, JVM: nanoTime). */
fun interface MonoClock {
    fun nowMs(): Long

    companion object {
        val SYSTEM = MonoClock { System.nanoTime() / 1_000_000L }
    }
}

/**
 * A point-in-time view of the local player, as reported by Nuvio.
 * [positionMs] was true at local monotonic time [sampledAtMs]; while playing it advances at [speed].
 */
data class PlayerState(
    val available: Boolean,
    val positionMs: Long = 0L,
    val sampledAtMs: Long = 0L,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val ended: Boolean = false,
    val speed: Double = 1.0,
    val durationMs: Long = 0L,
    val title: String = "",
) {
    /** Where playback is at local time [nowMs]. */
    fun positionAt(nowMs: Long): Long =
        if (playing && !buffering) positionMs + ((nowMs - sampledAtMs) * speed).toLong() else positionMs

    companion object {
        val NONE = PlayerState(available = false)
    }
}

/**
 * Bridge to the real player. Android implements this with MediaController (Nuvio's media session);
 * Nuvio Desktop implements it directly on its mpv controller.
 */
interface PlayerAdapter {
    fun state(): PlayerState
    fun play()
    fun pause()
    fun seekTo(positionMs: Long)

    /** Set by the engine; adapters call it whenever the player reports a change. */
    var onChanged: (() -> Unit)?
}
