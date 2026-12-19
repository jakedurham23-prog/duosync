package app.duosync.core

/**
 * Turns noisy position reports into a steady estimate.
 *
 * Media sessions publish snapshots whose position was read a little *before* the timestamp they
 * carry (never after). While playback runs continuously, each report gives a "phase"
 * (position − time × speed); the freshest reading is the largest phase. Taking the maximum over
 * recent reports removes most of that random lag. Any jump, pause or buffering starts over.
 */
class PhaseTracker(private val window: Int = 12, private val jumpMs: Long = 600) {
    private val phases = ArrayDeque<Double>()
    private var lastSampleAt = Long.MIN_VALUE
    private var lastPos = Long.MIN_VALUE
    private var running = false
    private var speed = 1.0
    private var frozenPos = 0L

    /** Reports seen since the last discontinuity. */
    var samples = 0; private set

    fun reset() { phases.clear(); samples = 0; lastSampleAt = Long.MIN_VALUE; lastPos = Long.MIN_VALUE }

    fun update(positionMs: Long, sampledAtMs: Long, running: Boolean, speed: Double) {
        if (sampledAtMs == lastSampleAt && positionMs == lastPos) return   // same report again
        lastSampleAt = sampledAtMs
        lastPos = positionMs
        if (!running) {
            if (this.running || frozenPos != positionMs) { this.running = false; phases.clear(); samples = 0 }
            frozenPos = positionMs
            samples++
            return
        }
        val phase = positionMs - sampledAtMs * speed
        val cur = phases.maxOrNull()
        if (!this.running || speed != this.speed || (cur != null && kotlin.math.abs(phase - cur) > jumpMs)) {
            phases.clear(); samples = 0
        }
        this.running = true
        this.speed = speed
        phases.addLast(phase)
        while (phases.size > window) phases.removeFirst()
        samples++
    }

    fun positionAt(nowMs: Long): Long =
        if (!running) frozenPos else ((phases.maxOrNull() ?: 0.0) + nowMs * speed).toLong()
}
