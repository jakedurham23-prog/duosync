package app.duosync.core

import kotlin.math.abs

/**
 * A fake player that behaves like Nuvio as seen through Android's media session:
 * seeks and resumes take time, state is published in stale snapshots, and its media clock runs at
 * a slightly wrong rate (different devices never agree exactly).
 */
class SimPlayer(
    val name: String,
    private val clock: MonoClock,
    private val mediaRate: Double = 1.0,
    private val seekLatencyMs: Long = 350,
    private val playLatencyMs: Long = 180,
    private val publishEveryMs: Long = 500,
) : PlayerAdapter {
    override var onChanged: (() -> Unit)? = null
    private var basePos = 0L
    private var baseAt = clock.nowMs()
    private var playing = false          // user intent
    private var busyUntil = 0L           // seeking / starting: position frozen
    private var bufferingUntil = 0L
    private var lastPublished = PlayerState(available = true, sampledAtMs = clock.nowMs())
    private var lastPublishAt = 0L
    var commands = 0; private set
    private val rng = java.util.Random(name.hashCode().toLong())

    @Synchronized fun truePos(now: Long = clock.nowMs()): Long {
        val frozen = now < busyUntil || now < bufferingUntil || !playing
        return if (frozen) basePos else basePos + ((now - maxOf(baseAt, busyUntil, bufferingUntil)) * mediaRate).toLong()
    }

    @Synchronized private fun rebase(now: Long) { basePos = truePos(now); baseAt = now }

    @Synchronized override fun state(): PlayerState {
        val now = clock.nowMs()
        // Like Nuvio's session: a snapshot is published periodically, its timestamp is publish time,
        // but the position inside was sampled up to `publishEveryMs/2` earlier.
        // Event-driven like a real media session: play/pause/buffering changes publish at once.
        val bufferingNow = now < bufferingUntil || now < busyUntil
        val changed = lastPublished.playing != playing || lastPublished.buffering != bufferingNow
        if (changed || now - lastPublishAt >= publishEveryMs) {
            lastPublishAt = now
            // The position was read at a random moment of the polling cycle before publishing.
            val sampledEarlier = if (changed) 0 else (rng.nextDouble() * publishEveryMs / 2).toLong()
            val buffering = now < bufferingUntil || now < busyUntil
            lastPublished = PlayerState(
                available = true, positionMs = truePos(now - sampledEarlier).coerceAtLeast(0),
                sampledAtMs = now, playing = playing, buffering = buffering, speed = 1.0,
                durationMs = 7_200_000, title = "Test Episode",
            )
        }
        return lastPublished
    }

    private fun forcePublish() { lastPublishAt = 0 }

    @Synchronized override fun play() { val n = clock.nowMs(); rebase(n); if (!playing) { playing = true; busyUntil = n + playLatencyMs }; commands++; forcePublish() }
    @Synchronized override fun pause() { val n = clock.nowMs(); rebase(n); playing = false; commands++; forcePublish() }
    @Synchronized override fun seekTo(positionMs: Long) {
        val n = clock.nowMs(); rebase(n); basePos = positionMs; baseAt = n; busyUntil = n + seekLatencyMs; commands++; forcePublish()
    }

    /** User presses on this device's own remote. */
    fun userPlay() { play(); onChanged?.invoke() }
    fun userPause() { pause(); onChanged?.invoke() }
    fun userSeek(p: Long) { seekTo(p); onChanged?.invoke() }
    /** Decoder hiccup: playback silently falls behind without reporting buffering. */
    @Synchronized fun slip(ms: Long) { val n = clock.nowMs(); rebase(n); basePos -= ms }
    @Synchronized fun buffer(ms: Long) { val n = clock.nowMs(); rebase(n); bufferingUntil = n + ms; forcePublish() }
    fun notifyChanged() = onChanged?.invoke()
}

/** Each simulated device gets its own clock origin and a slightly wrong tick rate. */
class SkewedClock(private val originMs: Long, private val rate: Double) : MonoClock {
    private val start = System.nanoTime()
    override fun nowMs(): Long = originMs + ((System.nanoTime() - start) / 1_000_000.0 * rate).toLong()
}

object SimTest {
    private var failures = 0
    private val results = ArrayList<String>()

    private fun check(name: String, ok: Boolean, detail: String) {
        val line = (if (ok) "PASS " else "FAIL ") + name + " — " + detail
        println(line); results += line
        if (!ok) failures++
    }

    private fun sleep(ms: Long) = Thread.sleep(ms)

    class Rig(val tvRate: Double = 1.0, tcp: Int, udp: Int) {
        val phoneClock = SkewedClock(1_000_000, 1.0)
        val tvClock = SkewedClock(987_654_321, 1.00005)         // different boot time + 50 ppm
        val phonePlayer = SimPlayer("phone", phoneClock)
        val tvPlayer = SimPlayer("tv", tvClock, mediaRate = tvRate, seekLatencyMs = 450, publishEveryMs = 1_000)
        val phoneStore = MemoryPeerStore()
        val tvStore = MemoryPeerStore()
        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        val tv = DuoSyncNode(Identity("tv-shield-01", "Shield"), tvStore, tvPlayer, SyncSettings(), tvClock, tcp, udp) { logs += "TV: $it" }
        val phone = DuoSyncNode(Identity("phone-pixel-01", "Phone"), phoneStore, phonePlayer, SyncSettings(), phoneClock, tcp + 1, udp) { logs += "PH: $it" }
        val tvPort = tcp

        /** True alignment error: TV position − (phone position + offset), measured at one instant. */
        fun error(): Long {
            val off = tv.engine.localOffsetMs()
            return tvPlayer.truePos() - (phonePlayer.truePos() + off)
        }

        fun close() { phone.close(); tv.close() }
    }

    private fun waitFor(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (cond()) return true; sleep(50) }
        return cond()
    }

    /** Sample |error| for a while; returns (max, mean). */
    private fun sampleError(r: Rig, ms: Long): Pair<Long, Long> {
        var mx = 0L; var sum = 0L; var n = 0
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { val e = abs(r.error()); mx = maxOf(mx, e); sum += e; n++; sleep(100) }
        return mx to (sum / maxOf(1, n))
    }

    @JvmStatic
    fun main(args: Array<String>) {
        securityTests()
        val r = Rig(tvRate = 1.0, tcp = 47701, udp = 47702)
        try { syncScenario(r) } finally { r.close() }
        val d = Rig(tvRate = 1.0005, tcp = 47711, udp = 47712)   // TV media clock 500 ppm fast
        try { driftScenario(d) } finally { d.close() }
        println()
        println(if (failures == 0) "ALL ${results.size} CHECKS PASSED" else "$failures OF ${results.size} CHECKS FAILED")
        if (failures > 0) System.exit(1)
    }

    private fun securityTests() {
        // Msg codec round trip with awkward characters.
        val m = Msg.of("st", "ti" to "Señor & Co = 100% \"ok\"\n", "pos" to 42L, "pl" to true)
        val back = Msg.decode(m.encode())
        check("codec", back != null && back["ti"] == m["ti"] && back.long("pos") == 42L && back.bool("pl"), m.encode())

        val tvStore = MemoryPeerStore(); val phStore = MemoryPeerStore()
        val tvId = Identity("tv-x", "TV"); val phId = Identity("ph-x", "Phone")
        var code: String? = "123456"
        val accepted = java.util.concurrent.LinkedBlockingQueue<Connection>()
        val srv = LinkServer(47690, tvId, tvStore, { code }, { accepted += it }).also { it.start() }
        try {
            val wrong = runCatching { Connection.connect("127.0.0.1", 47690, phId, phStore, "000000") }
            check("wrong pairing code rejected", wrong.exceptionOrNull()?.message == "Wrong pairing code", "${wrong.exceptionOrNull()?.message}")
            val unpaired = runCatching { Connection.connect("127.0.0.1", 47690, phId, phStore) }
            check("unpaired device rejected", unpaired.isFailure, "${unpaired.exceptionOrNull()?.message}")

            val c = Connection.connect("127.0.0.1", 47690, phId, phStore, "123456")
            val s = accepted.poll(3, java.util.concurrent.TimeUnit.SECONDS)
            check("pairing with code", s != null && phStore.get("tv-x") != null && tvStore.get("ph-x") != null &&
                phStore.get("tv-x")!!.secretHex == tvStore.get("ph-x")!!.secretHex, "both sides stored the same 256-bit key")
            c.send(Msg.of("hello2", "x" to 1)); val got = s!!.receive()
            check("authenticated message delivered", got?.type == "hello2", "$got")
            c.close(); s.close()

            code = null   // pairing window closed
            val c2 = Connection.connect("127.0.0.1", 47690, phId, phStore)
            val s2 = accepted.poll(3, java.util.concurrent.TimeUnit.SECONDS)
            check("reconnect with saved pairing (no code)", s2 != null, "auth with stored key")

            // Tampering: send a line with a wrong MAC through a raw socket in place of c2.
            c2.send(Msg.of("ok1")); check("valid line accepted", s2!!.receive()?.type == "ok1", "")
            val forged = Msg.of("cmd", "a" to "pause").encode() + "&_s=99&_m=" + "00".repeat(32)
            val f = c2.javaClass.getDeclaredField("out").apply { isAccessible = true }.get(c2) as java.io.OutputStream
            f.write((forged + "\n").toByteArray()); f.flush()
            check("forged command rejected", s2.receive() == null && s2.closed, "connection dropped on bad MAC")
            c2.close()
            val stranger = runCatching { Connection.connect("127.0.0.1", 47690, Identity("evil", "Evil"), MemoryPeerStore().also { it.put(Peer("tv-x", "TV", "11".repeat(32))) }) }
            check("stranger with fake key rejected", stranger.isFailure, "${stranger.exceptionOrNull()?.message}")
            check("pairing URI round trip", DuoSyncNode.parsePairingUri("duosync://pair?h=192.168.1.20&p=47601&c=482913&id=x&n=Living%20Room") == Triple("192.168.1.20", 47601, "482913"), "")
        } finally { srv.close() }
    }

    private fun syncScenario(r: Rig) {
        r.tv.start(); r.phone.start()
        val code = r.tv.startPairing()
        val peer = r.phone.pair("127.0.0.1", r.tvPort, code)
        r.tv.stopPairing()
        r.phone.engine.becomeMaster()
        check("phone paired with TV over TCP", peer.name == "Shield" && waitFor(3_000) { r.tv.isConnected }, "peer=${peer.name}")
        check("roles agreed", waitFor(3_000) { r.phone.engine.role == Role.MASTER && r.tv.engine.role == Role.FOLLOWER }, "phone=${r.phone.engine.role} tv=${r.tv.engine.role}")
        check("clocks synced", waitFor(3_000) { r.tv.engine.status().timeSynced }, "rtt=${r.tv.engine.status().rttMs} ms")

        // 1. Play on master
        r.phonePlayer.userSeek(600_000); r.phonePlayer.userPlay()
        check("TV starts when phone plays", waitFor(4_000) { r.tvPlayer.state().playing }, "")
        sleep(5_000)
        val (mx1, avg1) = sampleError(r, 5_000)
        check("aligned after play", mx1 < 300, "max ${mx1} ms, mean ${avg1} ms")

        // 2. Seek on master
        r.phonePlayer.userSeek(1_800_000)
        check("TV follows seek", waitFor(4_000) { abs(r.error()) < 1_000 }, "err ${r.error()} ms")
        sleep(5_000)
        val (mx2, avg2) = sampleError(r, 4_000)
        check("aligned after seek", mx2 < 300, "max ${mx2} ms, mean ${avg2} ms")

        // 3. Pause on master
        r.phonePlayer.userPause()
        check("TV pauses when phone pauses", waitFor(2_000) { !r.tvPlayer.state().playing }, "")
        sleep(1_500)
        check("paused at same spot", abs(r.error()) < 250, "err ${r.error()} ms")

        // 4. Resume
        r.phonePlayer.userPlay()
        check("TV resumes", waitFor(3_000) { r.tvPlayer.state().playing }, "")
        sleep(6_000)
        val (mx3, avg3) = sampleError(r, 4_000)
        check("aligned after resume", mx3 < 300, "max ${mx3} ms, mean ${avg3} ms")

        // 5. Manual offset: TV copy has a 5.5 s longer intro
        r.tv.engine.adjustOffset(5_500)
        check("offset shared to phone", waitFor(2_000) { r.phone.engine.localOffsetMs() == -5_500L }, "phone sees itself 5.5 s behind")
        r.tv.engine.resyncNow()
        sleep(6_000)
        val (mx4, avg4) = sampleError(r, 4_000)
        check("offset applied (TV 5.5 s ahead)", mx4 < 300, "max ${mx4} ms, mean ${avg4} ms; raw diff ${r.tvPlayer.truePos() - r.phonePlayer.truePos()} ms")

        // 6. TV buffers for 4 s
        r.tvPlayer.buffer(4_000)
        check("phone pauses while TV buffers", waitFor(3_000) { !r.phonePlayer.state().playing }, r.phone.engine.status().lastAction)
        check("phone resumes when TV ready", waitFor(8_000) { r.phonePlayer.state().playing }, r.phone.engine.status().lastAction)
        sleep(6_000)
        val (mx5, avg5) = sampleError(r, 4_000)
        check("aligned after buffering", mx5 < 300, "max ${mx5} ms, mean ${avg5} ms")

        // 7. Pause pressed on the TV remote → forwarded to phone
        r.tvPlayer.userPause()
        check("TV remote pause pauses phone", waitFor(4_000) { !r.phonePlayer.state().playing }, r.tv.engine.status().lastAction)
        r.tvPlayer.userPlay()
        check("TV remote play resumes phone", waitFor(4_000) { r.phonePlayer.state().playing }, "")
        sleep(6_000)
        check("aligned after remote control", sampleError(r, 3_000).first < 300, "err ${r.error()} ms")

        // 8. Swap roles: TV becomes master, then seek on TV
        r.tv.engine.becomeMaster()
        check("roles swapped", waitFor(2_000) { r.phone.engine.role == Role.FOLLOWER && r.tv.engine.role == Role.MASTER }, "")
        r.tvPlayer.userSeek(3_000_000)
        check("phone follows TV seek", waitFor(4_000) { abs(r.error()) < 1_000 }, "err ${r.error()} ms")
        sleep(6_000)
        check("aligned with TV as master", sampleError(r, 3_000).first < 300, "err ${r.error()} ms")

        // 9. Drop the connection; nodes must reconnect by themselves using the saved pairing
        r.phone.disconnect()
        check("auto-reconnect", waitFor(10_000) { r.phone.isConnected && r.tv.isConnected && r.tv.engine.status().timeSynced }, "")
        sleep(5_000)
        check("still aligned after reconnect", sampleError(r, 3_000).first < 300, "err ${r.error()} ms")
        println("  phone corrections=${r.phone.engine.status().corrections} tv corrections=${r.tv.engine.status().corrections}")
    }

    private fun driftScenario(r: Rig) {
        r.tv.start(); r.phone.start()
        r.phone.pair("127.0.0.1", r.tvPort, r.tv.startPairing())
        r.phone.engine.becomeMaster()
        waitFor(3_000) { r.tv.engine.status().timeSynced && r.tv.engine.role == Role.FOLLOWER }
        r.phonePlayer.userSeek(100_000); r.phonePlayer.userPlay()
        sleep(6_000)
        val before = r.tv.engine.status().corrections
        val (mx, avg) = sampleError(r, 30_000)
        val n = r.tv.engine.status().corrections - before
        check("steady playback, TV clock 500 ppm off (30 s)", mx < 300 && n <= 1, "max ${mx} ms, mean ${avg} ms, $n corrective seeks")
        r.tvPlayer.slip(700)
        check("silent 700 ms slip detected and corrected", waitFor(8_000) { abs(r.error()) < 200 && r.tv.engine.status().corrections > before + n },
            "err ${r.error()} ms after ${r.tv.engine.status().corrections - before - n} seek(s)")
        sleep(4_000)
        val (mx2, avg2) = sampleError(r, 5_000)
        check("aligned after slip", mx2 < 300, "max ${mx2} ms, mean ${avg2} ms")
    }
}
