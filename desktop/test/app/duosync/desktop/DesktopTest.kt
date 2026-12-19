package app.duosync.desktop

import app.duosync.core.*
import kotlin.math.abs

/** Nuvio Desktop side (fake mpv behind DuoSyncDesktop.bind) synced with a phone node over TCP. */
object DesktopTest {
    @JvmStatic fun main(a: Array<String>) {
        System.setProperty("java.awt.headless", "true")
        val dir = java.nio.file.Files.createTempDirectory("duosync-desktop").toFile()
        DuoSyncDesktop.start(dir)
        val clock = MonoClock.SYSTEM
        // fake mpv: position advances while playing
        var pos = 0L; var at = clock.nowMs(); var playing = false
        fun cur() = if (playing) pos + (clock.nowMs() - at) else pos
        DuoSyncDesktop.bind(
            play = { pos = cur(); at = clock.nowMs(); playing = true },
            pause = { pos = cur(); at = clock.nowMs(); playing = false },
            seekTo = { pos = it; at = clock.nowMs() },
            read = { DuoSyncDesktop.Snapshot(cur(), playing, false, false, 1.0, 3_600_000) },
            title = { "Episode 1" },
        )
        val ticker = Thread { while (true) { DuoSyncDesktop.onPlayerTick(); Thread.sleep(250) } }.apply { isDaemon = true; start() }

        val phonePlayer = SimPlayer("phone", clock)
        val phone = DuoSyncNode(Identity("phone-1", "Phone"), MemoryPeerStore(), phonePlayer, SyncSettings(), clock, 47621, DuoSyncNode.DEFAULT_UDP_PORT)
        phone.start()
        val pc = DuoSyncDesktop.node!!
        phone.pair("127.0.0.1", pc.listenPort, pc.startPairing())
        phone.engine.becomeMaster()
        Thread.sleep(2_000)
        phonePlayer.userSeek(1_200_000); phonePlayer.userPlay()
        Thread.sleep(10_000)
        val err = cur() - phonePlayer.truePos()
        println("desktop follows phone play: err=$err ms, playing=$playing -> " + if (playing && abs(err) < 150) "PASS" else "FAIL")
        phonePlayer.userPause(); Thread.sleep(1_500)
        println("desktop follows phone pause: playing=$playing err=${cur() - phonePlayer.truePos()} -> " + if (!playing) "PASS" else "FAIL")
        val stored = java.io.File(dir, "duosync.properties").readText()
        println("pairing persisted to file: " + if (stored.contains("peer.phone-1.secret")) "PASS" else "FAIL")
        System.exit(0)
    }
}
