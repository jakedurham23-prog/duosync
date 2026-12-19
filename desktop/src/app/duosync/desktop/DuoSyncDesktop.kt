package app.duosync.desktop

import app.duosync.core.Crypto
import app.duosync.core.DuoSyncNode
import app.duosync.core.Identity
import app.duosync.core.MonoClock
import app.duosync.core.Peer
import app.duosync.core.PeerStore
import app.duosync.core.PlayerAdapter
import app.duosync.core.PlayerState
import app.duosync.core.SyncSettings
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.util.Properties

/**
 * DuoSync inside Nuvio Desktop. Nuvio calls [start] once at launch and [bind] while its player
 * is on screen; everything else (pairing window, tray icon, network) lives here, independent of
 * Nuvio's internals.
 */
object DuoSyncDesktop {

    /** What Nuvio's mpv player reports, read fresh on each call. */
    data class Snapshot(
        val positionMs: Long,
        val playing: Boolean,
        val loading: Boolean,
        val ended: Boolean,
        val speed: Double,
        val durationMs: Long,
    )

    private val clock = MonoClock.SYSTEM
    private val player = DesktopPlayer()
    @Volatile var node: DuoSyncNode? = null; private set
    lateinit var store: FileStore; private set

    @Synchronized
    fun start(dataDir: File = defaultDataDir()) {
        if (node != null) return
        store = FileStore(File(dataDir, "duosync.properties"))
        val n = DuoSyncNode(store.identity(), store, player, store.settings(), clock) { System.err.println("[DuoSync] $it") }
        n.engine.onSettingsChanged = { store.saveSettings(it) }
        node = n
        n.start()
        SyncWindow.installTray()
    }

    /**
     * Connect Nuvio's player while it's on screen. Close the returned handle when the player goes.
     * [read] returns null while the player is opening or being released.
     */
    fun bind(
        play: () -> Unit,
        pause: () -> Unit,
        seekTo: (Long) -> Unit,
        read: () -> Snapshot?,
        title: () -> String,
    ): Closeable {
        val b = DesktopPlayer.Binding(play, pause, seekTo, read, title)
        player.binding = b
        player.onChanged?.invoke()
        return Closeable {
            if (player.binding === b) player.binding = null
            player.onChanged?.invoke()
        }
    }

    /** Nuvio's 250 ms player loop calls this so play/pause/buffering changes go out immediately. */
    fun onPlayerTick() = player.pollForChanges()

    fun showWindow() = SyncWindow.show()

    private fun defaultDataDir(): File {
        val base = System.getenv("APPDATA")?.let { File(it) } ?: File(System.getProperty("user.home"), ".config")
        return File(base, "Nuvio").apply { mkdirs() }
    }

    /** [PlayerAdapter] over Nuvio Desktop's embedded mpv. Reads are direct, so samples are fresh. */
    private class DesktopPlayer : PlayerAdapter {
        class Binding(
            val play: () -> Unit,
            val pause: () -> Unit,
            val seekTo: (Long) -> Unit,
            val read: () -> Snapshot?,
            val title: () -> String,
        )

        @Volatile var binding: Binding? = null
        override var onChanged: (() -> Unit)? = null
        private var last: PlayerState? = null

        override fun state(): PlayerState {
            val b = binding ?: return PlayerState.NONE
            val now = MonoClock.SYSTEM.nowMs()
            val s = runCatching { b.read() }.getOrNull() ?: return PlayerState(available = true, sampledAtMs = now, buffering = true)
            return PlayerState(
                available = true,
                positionMs = s.positionMs.coerceAtLeast(0),
                sampledAtMs = now,
                // mpv reports "paused" separately from "loading"; while loading after a seek it
                // still intends to play, which is what the engine needs to know.
                playing = s.playing || (s.loading && last?.playing == true),
                buffering = s.loading,
                ended = s.ended,
                speed = if (s.speed > 0) s.speed else 1.0,
                durationMs = s.durationMs,
                title = runCatching { b.title() }.getOrDefault(""),
            )
        }

        fun pollForChanges() {
            val s = state()
            val l = last
            last = s
            if (l == null || l.playing != s.playing || l.buffering != s.buffering || l.available != s.available ||
                kotlin.math.abs(s.positionAt(s.sampledAtMs) - l.positionAt(s.sampledAtMs)) > 1_500
            ) onChanged?.invoke()
        }

        override fun play() { binding?.play?.invoke() }
        override fun pause() { binding?.pause?.invoke() }
        override fun seekTo(positionMs: Long) { binding?.seekTo?.invoke(positionMs.coerceAtLeast(0)) }
    }

    /** Identity, settings and paired devices in one small properties file. */
    class FileStore(private val file: File) : PeerStore {
        private val p = Properties().apply { if (file.exists()) file.inputStream().use { load(it) } }

        @Synchronized private fun save() {
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp")
            tmp.outputStream().use { p.store(it, "DuoSync for Nuvio Desktop") }
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        }

        @Synchronized fun identity(): Identity {
            val id = p.getProperty("deviceId") ?: Crypto.randomHex(8).also { p.setProperty("deviceId", it); save() }
            val name = p.getProperty("name") ?: (runCatching { InetAddress.getLocalHost().hostName }.getOrNull() ?: "PC") + " (Nuvio Desktop)"
            return Identity(id, name)
        }

        @Synchronized fun settings() = SyncSettings(
            offsetMs = p.getProperty("off")?.toLongOrNull() ?: 0L,
            aheadId = p.getProperty("ahead") ?: "",
            driftThresholdMs = p.getProperty("thr")?.toLongOrNull() ?: 300L,
            minCorrectionIntervalMs = p.getProperty("mci")?.toLongOrNull() ?: 3_000L,
            pauseMasterWhileFollowerBuffers = p.getProperty("pfb") != "0",
            followerCanControl = p.getProperty("fcc") != "0",
            masterId = p.getProperty("master") ?: "",
            rev = p.getProperty("rev")?.toLongOrNull() ?: 0L,
        )

        @Synchronized fun saveSettings(s: SyncSettings) {
            p.setProperty("off", s.offsetMs.toString()); p.setProperty("ahead", s.aheadId)
            p.setProperty("thr", s.driftThresholdMs.toString()); p.setProperty("mci", s.minCorrectionIntervalMs.toString())
            p.setProperty("pfb", if (s.pauseMasterWhileFollowerBuffers) "1" else "0")
            p.setProperty("fcc", if (s.followerCanControl) "1" else "0")
            p.setProperty("master", s.masterId); p.setProperty("rev", s.rev.toString())
            save()
        }

        @Synchronized override fun all(): List<Peer> =
            p.stringPropertyNames().filter { it.startsWith("peer.") && it.endsWith(".secret") }.map { k ->
                val id = k.removePrefix("peer.").removeSuffix(".secret")
                Peer(id, p.getProperty("peer.$id.name") ?: "Device", p.getProperty(k), p.getProperty("peer.$id.host") ?: "",
                    p.getProperty("peer.$id.port")?.toIntOrNull() ?: 0)
            }.sortedBy { p.getProperty("peer.${it.deviceId}.seen")?.toLongOrNull() ?: 0L }

        @Synchronized override fun put(peer: Peer) {
            val k = "peer.${peer.deviceId}"
            p.setProperty("$k.secret", peer.secretHex); p.setProperty("$k.name", peer.name)
            p.setProperty("$k.host", peer.lastHost); p.setProperty("$k.port", peer.lastPort.toString())
            p.setProperty("$k.seen", System.currentTimeMillis().toString())
            save()
        }

        @Synchronized override fun remove(deviceId: String) {
            p.stringPropertyNames().filter { it.startsWith("peer.$deviceId.") }.forEach { p.remove(it) }
            save()
        }
    }
}
