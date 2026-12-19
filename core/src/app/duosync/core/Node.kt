package app.duosync.core

import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap

/**
 * Everything one device runs: listener, reconnecting dialer, LAN discovery beacon, the sync engine
 * and its tick loop. Android wraps this in a foreground service; Nuvio Desktop runs it in-process.
 */
class DuoSyncNode(
    val me: Identity,
    val store: PeerStore,
    player: PlayerAdapter,
    initialSettings: SyncSettings,
    private val clock: MonoClock = MonoClock.SYSTEM,
    private val tcpPort: Int = DEFAULT_TCP_PORT,
    private val udpPort: Int = DEFAULT_UDP_PORT,
    private val log: (String) -> Unit = {},
) : Closeable {

    val engine = SyncEngine(me.deviceId, player, clock, initialSettings, log)

    @Volatile var onLinkError: (String) -> Unit = {}

    private var server: LinkServer? = null
    @Volatile private var active: Connection? = null
    @Volatile private var activeInitiator = ""
    @Volatile private var running = false
    @Volatile private var pairing: Pair<String, Long>? = null
    private val seenAt = ConcurrentHashMap<String, InetSocketAddress>()   // deviceId -> last beacon address
    private val seenInfo = ConcurrentHashMap<String, Pair<String, Long>>()  // deviceId -> (name, last seen)

    /** A DuoSync device announcing itself on this Wi-Fi network. */
    data class Discovered(val deviceId: String, val name: String, val host: String, val port: Int, val paired: Boolean)

    /** Devices heard in the last 10 seconds (paired or not), for the pairing screen. */
    fun discovered(): List<Discovered> {
        val now = clock.nowMs()
        return seenInfo.entries.filter { now - it.value.second < 10_000 }.mapNotNull { (id, info) ->
            val a = seenAt[id] ?: return@mapNotNull null
            Discovered(id, info.first, a.address.hostAddress ?: "", a.port, store.get(id) != null)
        }.sortedBy { it.name }
    }

    val connectedPeer: Peer? get() = active?.takeIf { !it.closed }?.peer
    private var beaconSocket: DatagramSocket? = null

    val isConnected: Boolean get() = active?.closed == false
    val listenPort: Int get() = server?.boundPort ?: tcpPort

    init {
        engine.send = { m -> active?.send(m) }
    }

    fun start() {
        if (running) return
        running = true
        server = LinkServer(tcpPort, me, store, ::currentPairingCode, { c -> adopt(c, initiator = c.peer.deviceId) }, log)
            .also { it.start() }
        startBeacon()
        thread("duosync-tick") {
            while (running) {
                try { engine.tick() } catch (e: RuntimeException) { log("tick failed: $e") }
                Thread.sleep(150)
            }
        }
        thread("duosync-dialer") { dialLoop() }
    }

    /** TV side: show this code (and a QR with [pairingUri]) for five minutes. */
    fun startPairing(): String {
        val code = Crypto.pairingCode()
        pairing = code to clock.nowMs() + 5 * 60_000
        return code
    }

    fun stopPairing() { pairing = null }

    fun pairingUri(code: String, host: String = localIpv4() ?: ""): String =
        "duosync://pair?h=$host&p=$listenPort&c=$code&id=${me.deviceId}&n=" + java.net.URLEncoder.encode(me.name, "UTF-8")

    private fun currentPairingCode(): String? {
        val p = pairing ?: return null
        if (clock.nowMs() > p.second) { pairing = null; return null }
        return p.first
    }

    /** Phone side: pair using the code / QR shown on the TV. Blocking; call off the UI thread. */
    fun pair(host: String, port: Int, code: String): Peer {
        val c = Connection.connect(host, port, me, store, pairingCode = code)
        adopt(c, initiator = me.deviceId)
        return c.peer
    }

    fun forget(deviceId: String) {
        store.remove(deviceId)
        if (active?.peer?.deviceId == deviceId) active?.close()
    }

    fun disconnect() { active?.close() }

    private fun adopt(c: Connection, initiator: String) {
        synchronized(this) {
            val cur = active
            if (cur != null && !cur.closed) {
                // Both sides may dial at once; keep the connection started by the smaller device id.
                if (cur.peer.deviceId == c.peer.deviceId && activeInitiator <= initiator) {
                    c.close(); return
                }
                cur.close()
            }
            active = c
            activeInitiator = initiator
        }
        log("connected to ${c.peer.name} (${c.remoteHost})")
        engine.onConnected(c.peer.name)
        thread("duosync-recv") {
            while (true) {
                val m = c.receive() ?: break
                try { engine.onMessage(m) } catch (e: RuntimeException) { log("message ${m.type} failed: $e") }
            }
            synchronized(this) { if (active === c) active = null }
            if (active == null) {
                log("disconnected from ${c.peer.name}")
                engine.onDisconnected()
            }
        }
    }

    private fun dialLoop() {
        var backoff = 1_000L
        while (running) {
            if (isConnected) { backoff = 1_000L; Thread.sleep(1_000); continue }
            val peer = store.all().lastOrNull()
            if (peer == null) { Thread.sleep(1_000); continue }
            val candidates = LinkedHashSet<Pair<String, Int>>()
            seenAt[peer.deviceId]?.let { candidates += (it.address.hostAddress ?: "") to it.port }
            if (peer.lastHost.isNotEmpty()) candidates += peer.lastHost to (if (peer.lastPort > 0) peer.lastPort else DEFAULT_TCP_PORT)
            var ok = false
            for ((h, p) in candidates) {
                if (!running || isConnected) { ok = true; break }
                try {
                    adopt(Connection.connect(h, p, me, store), initiator = me.deviceId)
                    ok = true
                    break
                } catch (e: HandshakeException) {
                    onLinkError(e.message ?: "handshake failed")
                    log("dial $h:$p: ${e.message}")
                } catch (e: Exception) {
                    log("dial $h:$p: ${e.message}")
                }
            }
            if (!ok) {
                Thread.sleep(backoff)
                backoff = (backoff * 2).coerceAtMost(8_000L)
            } else backoff = 1_000L
        }
    }

    // ----- UDP beacon: lets paired devices find each other after DHCP changes an IP address -----

    private fun startBeacon() {
        val sock = try {
            DatagramSocket(null).apply { reuseAddress = true; broadcast = true; bind(InetSocketAddress(udpPort)) }
        } catch (e: Exception) { log("beacon disabled: ${e.message}"); return }
        beaconSocket = sock
        thread("duosync-beacon-rx") {
            val buf = ByteArray(512)
            while (running) {
                val pkt = DatagramPacket(buf, buf.size)
                try { sock.receive(pkt) } catch (_: Exception) { break }
                val parts = String(pkt.data, 0, pkt.length, Charsets.UTF_8).split('|')
                if (parts.size >= 3 && parts[0] == "duosync1" && parts[1] != me.deviceId) {
                    val port = parts[2].toIntOrNull() ?: continue
                    seenAt[parts[1]] = InetSocketAddress(pkt.address, port)
                    val name = parts.getOrNull(3)?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull() } ?: "Device"
                    seenInfo[parts[1]] = name.take(60) to clock.nowMs()
                }
            }
        }
        thread("duosync-beacon-tx") {
            while (running) {
                val data = "duosync1|${me.deviceId}|$listenPort|${java.net.URLEncoder.encode(me.name, "UTF-8")}".toByteArray()
                for (addr in broadcastAddresses()) {
                    try { sock.send(DatagramPacket(data, data.size, addr, udpPort)) } catch (_: Exception) {}
                }
                Thread.sleep(3_000)
            }
        }
    }

    override fun close() {
        running = false
        server?.close()
        active?.close()
        beaconSocket?.close()
    }

    private fun thread(name: String, body: () -> Unit) =
        Thread({ try { body() } catch (_: InterruptedException) {} }, name).apply { isDaemon = true; start() }

    companion object {
        const val DEFAULT_TCP_PORT = 47601
        const val DEFAULT_UDP_PORT = 47602

        fun broadcastAddresses(): List<InetAddress> {
            val out = ArrayList<InetAddress>()
            try {
                for (ni in NetworkInterface.getNetworkInterfaces()) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (ia in ni.interfaceAddresses) ia.broadcast?.let { out += it }
                }
            } catch (_: Exception) {}
            if (out.isEmpty()) out += InetAddress.getByName("255.255.255.255")
            return out
        }

        /** First private IPv4 address of this device, for the pairing QR code. */
        fun localIpv4(): String? = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<java.net.Inet4Address>()
                .map { it.hostAddress }
                .sortedBy { if (it.startsWith("192.168.") || it.startsWith("10.")) 0 else 1 }
                .firstOrNull()
        } catch (_: Exception) { null }

        /** Parses `duosync://pair?h=…&p=…&c=…` from the QR code. */
        fun parsePairingUri(uri: String): Triple<String, Int, String>? {
            if (!uri.startsWith("duosync://pair?")) return null
            val q = uri.substringAfter('?').split('&').mapNotNull {
                val i = it.indexOf('='); if (i <= 0) null else it.substring(0, i) to java.net.URLDecoder.decode(it.substring(i + 1), "UTF-8")
            }.toMap()
            val h = q["h"] ?: return null
            val p = q["p"]?.toIntOrNull() ?: return null
            val c = q["c"] ?: return null
            return Triple(h, p, c)
        }
    }
}
