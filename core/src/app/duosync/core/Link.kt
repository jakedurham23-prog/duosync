package app.duosync.core

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException

/** This device's identity. */
data class Identity(val deviceId: String, val name: String)

/** A device we paired with. [secret] is a random 32-byte key agreed during pairing (hex). */
data class Peer(val deviceId: String, val name: String, val secretHex: String, val lastHost: String = "", val lastPort: Int = 0)

/** Persistence for paired devices (Android: SharedPreferences, desktop: a file). */
interface PeerStore {
    fun all(): List<Peer>
    fun get(deviceId: String): Peer? = all().firstOrNull { it.deviceId == deviceId }
    fun put(peer: Peer)
    fun remove(deviceId: String)
}

class MemoryPeerStore : PeerStore {
    private val map = LinkedHashMap<String, Peer>()
    @Synchronized override fun all() = map.values.toList()
    @Synchronized override fun put(peer: Peer) { map[peer.deviceId] = peer }
    @Synchronized override fun remove(deviceId: String) { map.remove(deviceId) }
}

class HandshakeException(message: String) : IOException(message)

/**
 * One authenticated TCP connection. Every line after the handshake carries a sequence number and
 * an HMAC, so other devices on the Wi-Fi can't inject play/pause/seek commands.
 */
class Connection private constructor(
    private val socket: Socket,
    val peer: Peer,
    private val sessionKey: ByteArray,
    private val reader: LineReader,
    private val out: OutputStream,
) : Closeable {
    private var sendSeq = 0L
    private var recvSeq = 0L
    @Volatile var closed = false; private set

    fun send(m: Msg) {
        if (closed) return
        val body = m.encode()
        val line: String
        synchronized(this) {
            val seq = ++sendSeq
            line = "$body&_s=$seq&_m=" + Crypto.hmacHex(sessionKey, seq.toString(), body)
            try {
                out.write((line + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
            } catch (e: IOException) {
                close()
            }
        }
    }

    /** Blocks for the next authenticated message; null when the connection ends. */
    fun receive(): Msg? {
        while (!closed) {
            val line = try { reader.readLine() } catch (_: SocketTimeoutException) {
                close(); return null   // peer silent for too long (it pings every 2 s)
            } catch (_: IOException) { close(); return null } ?: run { close(); return null }
            val sIdx = line.lastIndexOf("&_s=")
            val mIdx = line.lastIndexOf("&_m=")
            if (sIdx < 0 || mIdx < sIdx) { close(); return null }
            val body = line.substring(0, sIdx)
            val seq = line.substring(sIdx + 4, mIdx).toLongOrNull() ?: run { close(); return null }
            val mac = line.substring(mIdx + 4)
            if (seq <= recvSeq || !Crypto.equalsCt(mac, Crypto.hmacHex(sessionKey, seq.toString(), body))) {
                close(); return null
            }
            recvSeq = seq
            return Msg.decode(body) ?: continue
        }
        return null
    }

    val remoteHost: String get() = socket.inetAddress?.hostAddress ?: ""

    override fun close() {
        closed = true
        try { socket.close() } catch (_: IOException) {}
    }

    companion object {
        const val READ_TIMEOUT_MS = 10_000

        private fun sessionKey(secret: ByteArray, sNonce: String, cNonce: String) =
            Crypto.hmac(secret, "session", sNonce, cNonce)

        /**
         * Server side of the handshake. [pairingCode] is non-null only while the TV shows a code.
         * Returns the connection, or throws [HandshakeException].
         */
        fun accept(socket: Socket, me: Identity, store: PeerStore, pairingCode: () -> String?): Connection {
            socket.soTimeout = READ_TIMEOUT_MS
            socket.tcpNoDelay = true
            val reader = LineReader(socket.getInputStream())
            val out = socket.getOutputStream()
            fun write(m: Msg) { out.write((m.encode() + "\n").toByteArray(Charsets.UTF_8)); out.flush() }

            val sNonce = Crypto.randomHex(16)
            write(Msg.of("hello", "id" to me.deviceId, "name" to me.name, "nonce" to sNonce, "ver" to SyncEngine.PROTOCOL_VERSION))
            val m = reader.readLine()?.let { Msg.decode(it) } ?: throw HandshakeException("no reply")
            val cId = m["id"] ?: throw HandshakeException("no id")
            val cName = m["name"] ?: "Device"
            val cNonce = m["nonce"] ?: throw HandshakeException("no nonce")
            val mac = m["mac"] ?: throw HandshakeException("no mac")
            when (m.type) {
                "auth" -> {
                    val peer = store.get(cId)
                    if (peer == null) { write(Msg.of("err", "why" to "unknown")); throw HandshakeException("unknown device $cName") }
                    val secret = Crypto.unhex(peer.secretHex)
                    if (!Crypto.equalsCt(mac, Crypto.hmacHex(secret, "auth", sNonce, cNonce, cId, me.deviceId))) {
                        write(Msg.of("err", "why" to "badauth")); throw HandshakeException("bad auth from $cName")
                    }
                    write(Msg.of("ok", "mac" to Crypto.hmacHex(secret, "ok", sNonce, cNonce)))
                    val updated = peer.copy(name = cName, lastHost = socket.inetAddress.hostAddress ?: "")
                    store.put(updated)
                    return Connection(socket, updated, sessionKey(secret, sNonce, cNonce), reader, out)
                }
                "pair" -> {
                    val code = pairingCode()
                    if (code == null) { write(Msg.of("err", "why" to "notpairing")); throw HandshakeException("not in pairing mode") }
                    if (!Crypto.equalsCt(mac, Crypto.hmacHex(code.toByteArray(), "pair", sNonce, cNonce, cId))) {
                        write(Msg.of("err", "why" to "badcode")); throw HandshakeException("wrong pairing code")
                    }
                    val secret = Crypto.randomBytes(32)
                    val wrapKey = Crypto.sha256(code, sNonce, cNonce)
                    write(
                        Msg.of(
                            "paired", "sec" to Crypto.seal(wrapKey, secret),
                            "mac" to Crypto.hmacHex(secret, "ok", sNonce, cNonce),
                        ),
                    )
                    val peer = Peer(cId, cName, Crypto.hex(secret), socket.inetAddress.hostAddress ?: "", 0)
                    store.put(peer)
                    return Connection(socket, peer, sessionKey(secret, sNonce, cNonce), reader, out)
                }
                else -> throw HandshakeException("unexpected ${m.type}")
            }
        }

        /**
         * Client side. Pass [pairingCode] for first-time pairing, otherwise the stored secret is used.
         */
        fun connect(host: String, port: Int, me: Identity, store: PeerStore, pairingCode: String? = null, timeoutMs: Int = 4_000): Connection {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                socket.soTimeout = READ_TIMEOUT_MS
                socket.tcpNoDelay = true
                val reader = LineReader(socket.getInputStream())
                val out = socket.getOutputStream()
                fun write(m: Msg) { out.write((m.encode() + "\n").toByteArray(Charsets.UTF_8)); out.flush() }

                val hello = reader.readLine()?.let { Msg.decode(it) }
                if (hello == null || hello.type != "hello") throw HandshakeException("not a DuoSync device")
                val sId = hello["id"] ?: throw HandshakeException("no id")
                val sName = hello["name"] ?: "Device"
                val sNonce = hello["nonce"] ?: throw HandshakeException("no nonce")
                val cNonce = Crypto.randomHex(16)

                if (pairingCode != null) {
                    write(
                        Msg.of(
                            "pair", "id" to me.deviceId, "name" to me.name, "nonce" to cNonce,
                            "mac" to Crypto.hmacHex(pairingCode.toByteArray(), "pair", sNonce, cNonce, me.deviceId),
                        ),
                    )
                    val r = reader.readLine()?.let { Msg.decode(it) } ?: throw HandshakeException("no reply")
                    if (r.type == "err") throw HandshakeException(errText(r["why"]))
                    if (r.type != "paired") throw HandshakeException("unexpected ${r.type}")
                    val secret = Crypto.open(Crypto.sha256(pairingCode, sNonce, cNonce), r["sec"] ?: "")
                        ?: throw HandshakeException("pairing failed")
                    if (!Crypto.equalsCt(r["mac"] ?: "", Crypto.hmacHex(secret, "ok", sNonce, cNonce))) throw HandshakeException("pairing failed")
                    val peer = Peer(sId, sName, Crypto.hex(secret), host, port)
                    store.put(peer)
                    return Connection(socket, peer, sessionKey(secret, sNonce, cNonce), reader, out)
                }

                val peer = store.get(sId) ?: throw HandshakeException("This device isn't paired yet – pair it first")
                val secret = Crypto.unhex(peer.secretHex)
                write(
                    Msg.of(
                        "auth", "id" to me.deviceId, "name" to me.name, "nonce" to cNonce,
                        "mac" to Crypto.hmacHex(secret, "auth", sNonce, cNonce, me.deviceId, sId),
                    ),
                )
                val r = reader.readLine()?.let { Msg.decode(it) } ?: throw HandshakeException("no reply")
                if (r.type == "err") throw HandshakeException(errText(r["why"]))
                if (r.type != "ok" || !Crypto.equalsCt(r["mac"] ?: "", Crypto.hmacHex(secret, "ok", sNonce, cNonce))) {
                    throw HandshakeException("authentication failed")
                }
                val updated = peer.copy(name = sName, lastHost = host, lastPort = port)
                store.put(updated)
                return Connection(socket, updated, sessionKey(secret, sNonce, cNonce), reader, out)
            } catch (e: Exception) {
                try { socket.close() } catch (_: IOException) {}
                throw e
            }
        }

        private fun errText(why: String?) = when (why) {
            "unknown" -> "The other device forgot this pairing – pair again"
            "badauth" -> "Pairing keys don't match – pair again"
            "notpairing" -> "The TV isn't showing a pairing code"
            "badcode" -> "Wrong pairing code"
            else -> "Connection refused ($why)"
        }
    }
}

/** Line reader with a hard length limit (no unbounded buffering from a misbehaving peer). */
class LineReader(private val input: InputStream, private val maxLen: Int = 16_384) {
    private val buf = ByteArray(8_192)
    private var pos = 0
    private var len = 0

    fun readLine(): String? {
        val line = java.io.ByteArrayOutputStream()
        while (true) {
            if (pos == len) {
                len = input.read(buf)
                pos = 0
                if (len <= 0) return if (line.size() > 0) line.toString("UTF-8") else null
            }
            val b = buf[pos++]
            if (b == '\n'.code.toByte()) return line.toString("UTF-8").trimEnd('\r')
            line.write(b.toInt())
            if (line.size() > maxLen) throw IOException("line too long")
        }
    }
}

/** Listens for the other device. The newest authenticated connection replaces any older one. */
class LinkServer(
    private val port: Int,
    private val me: Identity,
    private val store: PeerStore,
    private val pairingCode: () -> String?,
    private val onConnection: (Connection) -> Unit,
    private val log: (String) -> Unit = {},
) : Closeable {
    @Volatile private var server: ServerSocket? = null
    @Volatile private var running = false
    val boundPort: Int get() = server?.localPort ?: port

    fun start() {
        running = true
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(port))
        server = ss
        Thread({
            while (running) {
                val s = try { ss.accept() } catch (_: IOException) { break }
                Thread({
                    try {
                        onConnection(Connection.accept(s, me, store, pairingCode))
                    } catch (e: Exception) {
                        log("rejected connection: ${e.message}")
                        try { s.close() } catch (_: IOException) {}
                    }
                }, "duosync-handshake").apply { isDaemon = true }.start()
            }
        }, "duosync-accept").apply { isDaemon = true }.start()
    }

    override fun close() {
        running = false
        try { server?.close() } catch (_: IOException) {}
    }
}
