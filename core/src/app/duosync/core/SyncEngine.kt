package app.duosync.core

import kotlin.math.abs
import kotlin.math.max

enum class Role { MASTER, FOLLOWER }

/** User-tunable settings. Shared between the two devices with a `cfg` message. */
data class SyncSettings(
    /** The copy on device [aheadId] runs [offsetMs] ahead of the other device's copy (may be negative). */
    val offsetMs: Long = 0L,
    val aheadId: String = "",
    /** Drift larger than this (while both play) triggers a corrective seek on the follower. */
    val driftThresholdMs: Long = 300L,
    /** Never correct more often than this, so a bad sample can't cause a stutter loop. */
    val minCorrectionIntervalMs: Long = 3_000L,
    /** Pause the master while the follower is buffering, resume when it's ready again. */
    val pauseMasterWhileFollowerBuffers: Boolean = true,
    /** Play/pause/seek done on the follower's own remote is forwarded to the master. */
    val followerCanControl: Boolean = true,
    /** Device id of the device that is master. Empty until one device takes control. */
    val masterId: String = "",
    /** Wall-clock time of the last change; the newer side wins when the two devices disagree. */
    val rev: Long = 0L,
)

data class SyncStatus(
    val connected: Boolean = false,
    val peerName: String = "",
    val role: Role = Role.FOLLOWER,
    val timeSynced: Boolean = false,
    val rttMs: Long = -1L,
    val localPlayerFound: Boolean = false,
    val localTitle: String = "",
    val peerPlayerFound: Boolean = false,
    /** Follower only: local position minus target (ms). Positive = this device is ahead. */
    val driftMs: Long? = null,
    val corrections: Int = 0,
    val lastAction: String = "",
    val settings: SyncSettings = SyncSettings(),
)

/**
 * Transport-independent synchronisation logic.
 *
 * The host calls [onConnected]/[onDisconnected]/[onMessage] from the link, and [tick] about every
 * 100–250 ms. The engine sends protocol messages through [send] and drives the local player
 * through [player].
 */
class SyncEngine(
    private val deviceId: String,
    private val player: PlayerAdapter,
    private val clock: MonoClock = MonoClock.SYSTEM,
    initialSettings: SyncSettings = SyncSettings(),
    private val log: (String) -> Unit = {},
) {
    @Volatile var send: (Msg) -> Unit = {}
    @Volatile var onStatus: (SyncStatus) -> Unit = {}
    /** Called when the peer changes shared settings, so the host can persist them. */
    @Volatile var onSettingsChanged: (SyncSettings) -> Unit = {}

    private val lock = Any()

    var settings: SyncSettings = initialSettings
        private set

    val role: Role get() = if (settings.masterId == deviceId) Role.MASTER else Role.FOLLOWER

    private var connected = false
    private var peerName = ""
    private val timeSync = TimeSync()

    // ---------- master-side state ----------
    private var epoch = 0L
    private var lastSentState: PlayerState? = null
    private var lastStateSentAt = 0L
    private var peerStatus: Msg? = null
    private var peerBufferingSince = -1L
    private var autoPausedForPeer = false
    private var peerReadySince = -1L

    // ---------- follower-side state ----------
    private class MasterState(
        val positionMs: Long,
        val sampledLocalMs: Long,
        val playing: Boolean,
        val buffering: Boolean,
        val ended: Boolean,
        val speed: Double,
        val epoch: Long,
        val title: String,
        val available: Boolean,
    ) {
        fun positionAt(nowMs: Long): Long =
            if (playing && !buffering) positionMs + ((nowMs - sampledLocalMs) * speed).toLong() else positionMs
    }

    private var master: MasterState? = null
    private val masterTrack = PhaseTracker()
    private val localTrack = PhaseTracker()
    private var cooldownUntil = 0L
    private var lastCommandAt = -1_000_000L   // last command this engine sent to the local player
    private var lastCommandKind = ""           // "play" | "pause" | "seek"
    private var lastCorrectionAt = -1_000_000L
    private var corrections = 0
    private var lastAction = ""
    private var seekLeadMs = 120L      // learned: how far ahead to aim a seek while playing
    private var startLeadMs = 150L     // learned: how far ahead to aim before resuming
    private var pendingLearn: Pending? = null
    private var expectLocal: PlayerState? = null   // for detecting user actions on the follower
    private var expectLocalAt = 0L
    private var bufferedSinceExpect = false
    private var lastFollowerStatusAt = 0L
    private var lastReportedBuffering: Boolean? = null
    private var lastDrift: Long? = null
    private var refineAllowed = false

    private class Pending(val kind: String, val checkAfterMs: Long, val refinable: Boolean = true)

    init {
        player.onChanged = { onPlayerChanged() }
    }

    // ================= public API =================

    fun onConnected(peerName: String) = synchronized(lock) {
        connected = true
        this.peerName = peerName
        timeSync.reset()
        master = null
        masterTrack.reset()
        localTrack.reset()
        peerStatus = null
        autoPausedForPeer = false
        expectLocal = null
        lastSentState = null
        sendCfg()
        timeSync.startBurst(clock.nowMs())
        publish()
    }

    fun onDisconnected() = synchronized(lock) {
        connected = false
        master = null
        peerStatus = null
        if (autoPausedForPeer) {
            // Don't leave the master stuck paused because the other device vanished.
            autoPausedForPeer = false
            player.play()
            lastAction = "Peer disconnected – resumed playback"
        }
        publish()
    }

    fun updateSettings(changed: SyncSettings) = synchronized(lock) {
        val newSettings = changed.copy(rev = maxOf(System.currentTimeMillis(), settings.rev + 1))
        val roleChanged = newSettings.masterId != settings.masterId
        settings = newSettings
        onSettingsChanged(newSettings)
        if (roleChanged) resetRoleState()
        if (connected) sendCfg()
        publish()
    }

    fun becomeMaster() = updateSettings(settings.copy(masterId = deviceId))

    /** Offset as seen from this device: how far this device's copy is ahead of the other one. */
    fun localOffsetMs(): Long = synchronized(lock) {
        if (settings.aheadId.isEmpty() || settings.aheadId == deviceId) settings.offsetMs else -settings.offsetMs
    }

    /** Shift this device's copy forward (+) or backward (−) relative to the other device. */
    fun adjustOffset(deltaMs: Long) = synchronized(lock) {
        val s = settings
        updateSettings(
            if (s.aheadId.isEmpty() || s.aheadId == deviceId) s.copy(aheadId = deviceId, offsetMs = s.offsetMs + deltaMs)
            else s.copy(offsetMs = s.offsetMs - deltaMs),
        )
    }

    fun setLocalOffset(ms: Long) = adjustOffset(ms - localOffsetMs())

    /** Offset the follower adds to the master position. */
    private fun followerOffset(): Long =
        if (settings.aheadId.isEmpty() || settings.aheadId == deviceId) settings.offsetMs else -settings.offsetMs

    /** Force an immediate resync of the follower (e.g. after changing the offset). */
    fun resyncNow() = synchronized(lock) {
        if (role == Role.FOLLOWER) {
            cooldownUntil = 0
            lastCorrectionAt = -1_000_000L
            followerControl(force = true)
        } else if (connected) {
            send(Msg.of("resync"))
        }
    }

    fun onMessage(m: Msg) = synchronized(lock) {
        val now = clock.nowMs()
        when (m.type) {
            "ping" -> send(Msg.of("pong", "id" to m["id"], "t0" to m["t0"], "t1" to now, "t2" to clock.nowMs()))
            "pong" -> timeSync.onPong(m.long("t0"), m.long("t1"), m.long("t2"), now)
            "cfg" -> applyRemoteCfg(m)
            "st" -> onMasterState(m, now)
            "fs" -> onFollowerStatus(m, now)
            "cmd" -> onFollowerCommand(m)
            "resync" -> {
                if (role == Role.FOLLOWER) {
                    cooldownUntil = 0
                    lastCorrectionAt = -1_000_000L
                }
            }
        }
        tickLocked(now)
    }

    fun tick() = synchronized(lock) { tickLocked(clock.nowMs()) }

    fun status(): SyncStatus = synchronized(lock) { buildStatus() }

    /** Diagnostics: (estimated local position, estimated master position) right now. */
    fun estimates(): Pair<Long, Long> = synchronized(lock) { val n = clock.nowMs(); localTrack.positionAt(n) to masterTrack.positionAt(n) }

    // ================= internals =================

    private fun resetRoleState() {
        master = null
        masterTrack.reset()
        localTrack.reset()
        autoPausedForPeer = false
        expectLocal = null
        pendingLearn = null
        lastSentState = null
        cooldownUntil = 0
    }

    private fun sendCfg() {
        val s = settings
        send(
            Msg.of(
                "cfg",
                "master" to s.masterId, "off" to s.offsetMs, "ahead" to s.aheadId, "thr" to s.driftThresholdMs,
                "mci" to s.minCorrectionIntervalMs, "pfb" to s.pauseMasterWhileFollowerBuffers,
                "fcc" to s.followerCanControl, "rev" to s.rev, "from" to deviceId, "ver" to PROTOCOL_VERSION,
            ),
        )
    }

    private fun applyRemoteCfg(m: Msg) {
        val remoteRev = m.long("rev")
        val remoteWins = remoteRev > settings.rev ||
            (remoteRev == settings.rev && (m["from"] ?: "") < deviceId)
        if (!remoteWins) {
            if (remoteRev < settings.rev) sendCfg()   // peer is behind: tell it our newer settings
            return
        }
        val s = settings.copy(
            rev = remoteRev,
            masterId = m["master"]?.takeIf { it.isNotEmpty() } ?: settings.masterId,
            offsetMs = m.long("off", settings.offsetMs),
            aheadId = m["ahead"] ?: settings.aheadId,
            driftThresholdMs = m.long("thr", settings.driftThresholdMs),
            minCorrectionIntervalMs = m.long("mci", settings.minCorrectionIntervalMs),
            pauseMasterWhileFollowerBuffers = m["pfb"]?.let { it == "1" } ?: settings.pauseMasterWhileFollowerBuffers,
            followerCanControl = m["fcc"]?.let { it == "1" } ?: settings.followerCanControl,
        )
        if (s != settings) {
            val roleChanged = s.masterId != settings.masterId
            settings = s
            if (roleChanged) resetRoleState()
            if (role == Role.FOLLOWER) { cooldownUntil = 0; lastCorrectionAt = -1_000_000L }
            onSettingsChanged(s)
        }
    }

    private fun onPlayerChanged() = synchronized(lock) {
        val now = clock.nowMs()
        if (role == Role.MASTER) masterMaybeSendState(now, force = false) else tickLocked(now)
        publish()
    }

    private fun tickLocked(now: Long) {
        if (connected) {
            timeSync.maybePing(now)?.let { send(it) }
            if (role == Role.MASTER) masterTick(now) else followerControl(force = false)
        }
        publish()
    }

    // ----- master -----

    private fun masterTick(now: Long) {
        masterMaybeSendState(now, force = false)
        val s = settings
        val ps = peerStatus ?: return
        // Only when the follower is stuck while it should be playing, not for a quick seek while paused.
        // Buffering right after the follower's own seek is expected and short; give it longer.
        val peerBuffering = ps.bool("bf") && ps.bool("av") && ps.bool("pl")
        if (peerBuffering) {
            peerReadySince = -1
            if (peerBufferingSince < 0) peerBufferingSince = now
            val st = player.state()
            val patience = if (ps.bool("sb")) 5_000 else 800
            if (s.pauseMasterWhileFollowerBuffers && !autoPausedForPeer && st.playing && !st.buffering &&
                now - peerBufferingSince > patience
            ) {
                autoPausedForPeer = true
                player.pause()
                lastAction = "Paused while $peerName buffers"
                log(lastAction)
                masterMaybeSendState(now, force = true)
            }
        } else {
            peerBufferingSince = -1
            if (autoPausedForPeer) {
                if (peerReadySince < 0) peerReadySince = now
                if (now - peerReadySince > 1_000) {
                    autoPausedForPeer = false
                    player.play()
                    lastAction = "$peerName ready – resumed"
                    log(lastAction)
                }
            }
        }
    }

    private fun masterMaybeSendState(now: Long, force: Boolean) {
        if (!connected) return
        val st = player.state()
        val prev = lastSentState
        val discrete = prev == null || prev.available != st.available || prev.playing != st.playing ||
            prev.buffering != st.buffering || prev.ended != st.ended || prev.title != st.title ||
            abs(st.positionAt(now) - prev.positionAt(now)) > 1_500
        // Users acting on the master directly cancel an automatic pause.
        if (autoPausedForPeer && prev != null && st.playing && !prev.playing) autoPausedForPeer = false
        if (discrete) epoch++
        if (!force && !discrete && now - lastStateSentAt < 1_000) return
        lastSentState = st
        lastStateSentAt = now
        send(
            Msg.of(
                "st",
                "av" to st.available, "pos" to st.positionMs, "at" to st.sampledAtMs,
                "pl" to st.playing, "bf" to st.buffering, "end" to st.ended, "sp" to st.speed,
                "ep" to epoch, "ti" to st.title.take(120), "dur" to st.durationMs,
            ),
        )
    }

    private fun onFollowerStatus(m: Msg, now: Long) {
        peerStatus = m
    }

    private fun onFollowerCommand(m: Msg) {
        if (role != Role.MASTER || !settings.followerCanControl) return
        when (m["a"]) {
            "play" -> { player.play(); lastAction = "$peerName pressed play" }
            "pause" -> { player.pause(); lastAction = "$peerName pressed pause" }
            "seek" -> {
                val pos = max(0L, m.long("pos"))
                player.seekTo(pos)
                lastAction = "$peerName seeked to ${fmt(pos)}"
            }
        }
        autoPausedForPeer = false
        log(lastAction)
    }

    // ----- follower -----

    private fun onMasterState(m: Msg, now: Long) {
        if (role != Role.FOLLOWER) return
        val theta = timeSync.offsetMs ?: return  // can't map master clock yet
        val prevEpoch = master?.epoch
        master = MasterState(
            positionMs = m.long("pos"),
            sampledLocalMs = m.long("at") - theta,
            playing = m.bool("pl"),
            buffering = m.bool("bf"),
            ended = m.bool("end"),
            speed = m.double("sp", 1.0),
            epoch = m.long("ep"),
            title = m["ti"] ?: "",
            available = m.bool("av"),
        )
        val ms = master!!
        masterTrack.update(ms.positionMs, ms.sampledLocalMs, ms.playing && !ms.buffering && !ms.ended, ms.speed)
        if (prevEpoch != null && prevEpoch != ms.epoch) {
            // The master just played/paused/seeked: react immediately, ignore cooldowns.
            cooldownUntil = 0
            lastCorrectionAt = -1_000_000L
        }
    }

    private fun followerControl(force: Boolean) {
        val now = clock.nowMs()
        val local = player.state()
        reportFollowerStatus(now, local)
        val ms = master
        if (ms == null || !local.available || !ms.available) { lastDrift = null; return }

        localTrack.update(local.positionMs, local.sampledAtMs, local.playing && !local.buffering, local.speed)
        if (detectUserAction(now, local, ms)) return
        if (!force && now < cooldownUntil) return

        learnFromLastCommand(now, local, ms)

        val target = max(0L, masterTrack.positionAt(now) + followerOffset())
        val localPos = localTrack.positionAt(now)
        // Fine corrections need at least two reports from each side since the last jump.
        val confident = localTrack.samples >= 2 && masterTrack.samples >= 2
        val diff = localPos - target
        lastDrift = diff
        val masterRunning = ms.playing && !ms.buffering && !ms.ended

        if (!masterRunning) {
            if (local.playing && !local.buffering) {
                command(now, "pause", 500) { player.pause() }
                return
            }
            if (!local.playing && abs(diff) > 200) {
                command(now, "seek ${fmt(target)} (paused)", 900) { player.seekTo(target) }
            }
            return
        }

        if (local.buffering) return  // wait for our own buffer; master is told via `fs`

        if (!local.playing) {
            // Already parked at the right spot (we paused with the master): just resume; a seek
            // here would only add buffering. Otherwise jump ahead by the learned start-up time.
            if (abs(diff) <= 400) {
                command(now, "resume", 1_500) { player.play() }
            } else {
                val aim = target + startLeadMs
                player.seekTo(aim)
                command(now, "play from ${fmt(aim)}", 1_500) { player.play() }
            }
            pendingLearn = Pending("start", now + 1_500)
            return
        }

        val sinceCorrection = now - lastCorrectionAt
        // Right after a start or seek we know the lead estimate was imperfect: allow one finer
        // correction. Otherwise only correct real drift, and not too often.
        if (!confident) return
        val limit = if (refineAllowed) REFINE_THRESHOLD_MS else settings.driftThresholdMs
        if (refineAllowed && abs(diff) <= REFINE_THRESHOLD_MS) refineAllowed = false
        if (abs(diff) > limit && (force || refineAllowed || sinceCorrection >= settings.minCorrectionIntervalMs)) {
            refineAllowed = false
            val aim = target + seekLeadMs
            corrections++
            lastCorrectionAt = now
            command(now, "corrected ${signed(diff)}", 1_500) { player.seekTo(aim) }
            pendingLearn = Pending("seek", now + 1_500, refinable = abs(diff) > settings.driftThresholdMs)
        }
    }

    /** After a seek-while-playing or a resume, see how far off we landed and adapt the lead time. */
    private fun learnFromLastCommand(now: Long, local: PlayerState, ms: MasterState) {
        val p = pendingLearn ?: return
        if (now < p.checkAfterMs) return
        if (localTrack.samples < 2 || masterTrack.samples < 2) {
            if (now < p.checkAfterMs + 6_000) return   // wait for trustworthy readings
            pendingLearn = null; return
        }
        pendingLearn = null
        if (!local.playing || local.buffering || !ms.playing || ms.buffering) return
        val residual = localTrack.positionAt(now) - (masterTrack.positionAt(now) + followerOffset())
        if (abs(residual) > 3_000) return
        if (p.kind == "seek") seekLeadMs = (seekLeadMs - residual * 6 / 10).coerceIn(0L, 5_000L)
        else startLeadMs = (startLeadMs - residual * 6 / 10).coerceIn(0L, 5_000L)
        // seek-while-playing lands about as far off as a resume does; share what we learned
        if (p.kind == "start" && corrections == 0) seekLeadMs = startLeadMs
        refineAllowed = p.refinable
    }

    private inline fun command(now: Long, what: String, cooldownMs: Long, action: () -> Unit) {
        action()
        lastCommandAt = now
        lastCommandKind = when {
            what.startsWith("pause") -> "pause"
            what.startsWith("play") || what.startsWith("resume") -> "play"
            else -> "seek"
        }
        cooldownUntil = now + cooldownMs
        expectLocal = null
        lastAction = what
        log("follower: $what")
    }

    /**
     * Notice play/pause/seek done with the follower's own remote (not by us) and forward it to the
     * master, so either remote controls both screens.
     */
    private fun detectUserAction(now: Long, local: PlayerState, ms: MasterState): Boolean {
        // Compare stable (non-buffering) states only: pressing play usually shows a moment of
        // buffering before playback runs.
        if (local.buffering) { bufferedSinceExpect = true; return false }
        val prev = expectLocal
        val seekComparable = !bufferedSinceExpect && now - expectLocalAt < 1_000
        expectLocal = local
        expectLocalAt = now
        bufferedSinceExpect = false
        if (prev == null || !settings.followerCanControl) return false
        // A change our own last command explains is not a user action.
        val recent = now - lastCommandAt < 2_000
        val ourPlay = recent && lastCommandKind == "play"
        val ourPause = recent && lastCommandKind == "pause"
        val ourSeek = recent && (lastCommandKind == "seek" || lastCommandKind == "play")
        val masterRunning = ms.playing && !ms.buffering
        val toMaster = { p: Long -> max(0L, p - followerOffset()) }
        when {
            prev.playing && !local.playing && masterRunning && !ourPause -> {
                send(Msg.of("cmd", "a" to "pause"))
                lastAction = "Pause pressed here → master"
            }
            !prev.playing && local.playing && !masterRunning && !ourPlay -> {
                send(Msg.of("cmd", "a" to "play"))
                lastAction = "Play pressed here → master"
            }
            seekComparable && !ourSeek && abs(local.positionAt(now) - prev.positionAt(now)) > 2_500 -> {
                send(Msg.of("cmd", "a" to "seek", "pos" to toMaster(local.positionAt(now))))
                lastAction = "Seek here → master"
            }
            else -> return false
        }
        log("follower: $lastAction")
        // Give the master time to act and send its new state before we correct anything.
        cooldownUntil = now + 1_500
        return true
    }

    private fun reportFollowerStatus(now: Long, local: PlayerState) {
        val bufferingChanged = lastReportedBuffering != local.buffering
        if (!bufferingChanged && now - lastFollowerStatusAt < 1_000) return
        lastFollowerStatusAt = now
        lastReportedBuffering = local.buffering
        send(
            Msg.of(
                "fs", "av" to local.available, "bf" to local.buffering, "pl" to local.playing,
                "pos" to local.positionAt(now), "dr" to (lastDrift ?: 0L), "ti" to local.title.take(120),
                "sb" to (local.buffering && now - lastCommandAt < 5_000),
            ),
        )
    }

    // ----- status -----

    private fun buildStatus(): SyncStatus {
        val local = player.state()
        val peerFound = if (role == Role.MASTER) peerStatus?.bool("av") == true else master?.available == true
        return SyncStatus(
            connected = connected,
            peerName = peerName,
            role = role,
            timeSynced = timeSync.offsetMs != null,
            rttMs = timeSync.bestRttMs ?: -1,
            localPlayerFound = local.available,
            localTitle = local.title,
            peerPlayerFound = peerFound,
            driftMs = if (role == Role.FOLLOWER) lastDrift else peerStatus?.long("dr")?.let { -it },
            corrections = corrections,
            lastAction = lastAction,
            settings = settings,
        )
    }

    private var lastPublished: SyncStatus? = null
    private fun publish() {
        val s = buildStatus()
        if (s != lastPublished) {
            lastPublished = s
            onStatus(s)
        }
    }

    companion object {
        const val PROTOCOL_VERSION = 1
        const val REFINE_THRESHOLD_MS = 120L
        fun fmt(ms: Long): String {
            val t = max(0L, ms) / 1000
            return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, t / 60 % 60, t % 60) else "%d:%02d".format(t / 60, t % 60)
        }
        fun signed(ms: Long) = (if (ms >= 0) "+" else "") + ms + " ms"
    }
}

/**
 * NTP-style clock offset estimation. Keeps the sample with the smallest round trip, which is the
 * one least distorted by Wi-Fi jitter.
 */
class TimeSync {
    private data class Sample(val offset: Long, val rtt: Long, val at: Long)
    private val samples = ArrayDeque<Sample>()
    private var nextPingAt = 0L
    private var burstLeft = 0
    private var pingId = 0

    var offsetMs: Long? = null; private set
    var bestRttMs: Long? = null; private set

    fun reset() { samples.clear(); offsetMs = null; bestRttMs = null; burstLeft = 0; nextPingAt = 0 }

    fun startBurst(now: Long) { burstLeft = 8; nextPingAt = now }

    fun maybePing(now: Long): Msg? {
        if (now < nextPingAt) return null
        nextPingAt = now + if (burstLeft > 0) { burstLeft--; 150 } else 2_000
        return Msg.of("ping", "id" to ++pingId, "t0" to now)
    }

    fun onPong(t0: Long, t1: Long, t2: Long, t3: Long) {
        val rtt = (t3 - t0) - (t2 - t1)
        if (rtt < 0 || rtt > 5_000) return
        val offset = ((t1 - t0) + (t2 - t3)) / 2     // peer clock − local clock
        samples.addLast(Sample(offset, rtt, t3))
        while (samples.size > 16) samples.removeFirst()
        val best = samples.minByOrNull { it.rtt }!!
        offsetMs = best.offset
        bestRttMs = best.rtt
    }
}
