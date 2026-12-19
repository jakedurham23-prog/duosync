package app.duosync.android

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import app.duosync.core.Crypto
import app.duosync.core.Identity
import app.duosync.core.Peer
import app.duosync.core.PeerStore
import app.duosync.core.SyncSettings

/** Small persistence layer on SharedPreferences: identity, paired devices, shared settings. */
class Prefs(context: Context) : PeerStore {
    private val ctx = context.applicationContext
    private val sp = context.getSharedPreferences("duosync", Context.MODE_PRIVATE)
    private val isTv = context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)

    val identity: Identity
        get() {
            var id = sp.getString("deviceId", null)
            if (id == null) { id = Crypto.randomHex(8); sp.edit().putString("deviceId", id).apply() }
            return Identity(id, deviceName)
        }

    var deviceName: String
        get() = sp.getString("name", null) ?: defaultName
        set(v) = sp.edit().putString("name", v.take(40)).apply()

    private val defaultName: String = run {
        val n = runCatching { Settings.Global.getString(ctx.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()
        val model = Build.MODEL ?: "Android"
        (n?.takeIf { it.isNotBlank() } ?: model) + if (isTv) " (TV)" else ""
    }

    var settings: SyncSettings
        get() = SyncSettings(
            offsetMs = sp.getLong("off", 0L),
            aheadId = sp.getString("ahead", "") ?: "",
            driftThresholdMs = sp.getLong("thr", 300L),
            minCorrectionIntervalMs = sp.getLong("mci", 3_000L),
            pauseMasterWhileFollowerBuffers = sp.getBoolean("pfb", true),
            followerCanControl = sp.getBoolean("fcc", true),
            masterId = sp.getString("master", "") ?: "",
            rev = sp.getLong("rev", 0L),
        )
        set(s) = sp.edit()
            .putLong("off", s.offsetMs).putString("ahead", s.aheadId).putLong("thr", s.driftThresholdMs)
            .putLong("mci", s.minCorrectionIntervalMs).putBoolean("pfb", s.pauseMasterWhileFollowerBuffers)
            .putBoolean("fcc", s.followerCanControl).putString("master", s.masterId).putLong("rev", s.rev)
            .apply()

    var enabled: Boolean
        get() = sp.getBoolean("enabled", true)
        set(v) = sp.edit().putBoolean("enabled", v).apply()

    // ---- PeerStore: one line per peer, fields separated by tabs ----

    @Synchronized override fun all(): List<Peer> =
        sp.getStringSet("peers", emptySet())!!.mapNotNull { line ->
            val f = line.split('\t')
            if (f.size < 5) null else Peer(f[0], f[1], f[2], f[3], f[4].toIntOrNull() ?: 0)
        }.sortedBy { sp.getLong("seen_${it.deviceId}", 0L) }   // last = most recently used

    @Synchronized override fun put(peer: Peer) {
        val others = all().filter { it.deviceId != peer.deviceId }
        val line = listOf(peer.deviceId, peer.name.replace('\t', ' '), peer.secretHex, peer.lastHost, peer.lastPort.toString()).joinToString("\t")
        sp.edit()
            .putStringSet("peers", (others.map(::encode) + line).toSet())
            .putLong("seen_${peer.deviceId}", System.currentTimeMillis())
            .apply()
    }

    @Synchronized override fun remove(deviceId: String) {
        sp.edit().putStringSet("peers", all().filter { it.deviceId != deviceId }.map(::encode).toSet()).remove("seen_$deviceId").apply()
    }

    private fun encode(p: Peer) = listOf(p.deviceId, p.name.replace('\t', ' '), p.secretHex, p.lastHost, p.lastPort.toString()).joinToString("\t")
}
