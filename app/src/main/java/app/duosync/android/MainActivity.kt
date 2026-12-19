package app.duosync.android

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import app.duosync.core.DuoSyncNode
import app.duosync.core.Role
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlin.math.abs
import kotlin.math.roundToLong

class MainActivity : AppCompatActivity() {

    private val main = Handler(Looper.getMainLooper())
    private val isTv by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) }
    private val svc: SyncService? get() = SyncService.instance
    private val refresher = { render() }
    private var seekBarUserTouch = false

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        val text = result.contents ?: return@registerForActivityResult
        val target = DuoSyncNode.parsePairingUri(text)
        if (target == null) toast("That QR code isn't a DuoSync pairing code") else pair(target.first, target.second, target.third)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        if (Prefs(this).enabled) SyncService.start(this)
        wire()
        // Phones scan; TVs show the code. Hide the buttons that don't apply.
        v<Button>(R.id.showCode).visibility = if (isTv) View.VISIBLE else View.GONE
        v<Button>(R.id.scanQr).visibility = if (isTv) View.GONE else View.VISIBLE
        v<Button>(R.id.enterCode).visibility = if (isTv) View.GONE else View.VISIBLE
        v<TextView>(R.id.about).text = "DuoSync ${packageManager.getPackageInfo(packageName, 0).versionName} · this device: ${Prefs(this).deviceName}"
        if (isTv) v<Button>(R.id.showCode).requestFocus()
    }

    override fun onResume() {
        super.onResume()
        svc?.addListener(refresher)
        svc?.onAccessChanged()
        tick()
    }

    override fun onPause() {
        super.onPause()
        svc?.removeListener(refresher)
        main.removeCallbacksAndMessages(null)
    }

    private fun tick() {
        render()
        main.postDelayed({ tick() }, 1_000)
    }

    private fun wire() {
        v<Button>(R.id.roleButton).setOnClickListener { svc?.node?.engine?.becomeMaster() }
        v<Button>(R.id.offM1s).setOnClickListener { adjust(-1_000) }
        v<Button>(R.id.offM100).setOnClickListener { adjust(-100) }
        v<Button>(R.id.offP100).setOnClickListener { adjust(100) }
        v<Button>(R.id.offP1s).setOnClickListener { adjust(1_000) }
        v<Button>(R.id.offReset).setOnClickListener { svc?.node?.engine?.setLocalOffset(0); svc?.node?.engine?.resyncNow() }
        v<Button>(R.id.resync).setOnClickListener { svc?.node?.engine?.resyncNow(); toast("Resyncing") }
        v<SeekBar>(R.id.offsetSeek).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                // 0..1200 → −60 s … +60 s in 100 ms steps
                svc?.node?.engine?.setLocalOffset((progress - 600) * 100L)
            }
            override fun onStartTrackingTouch(sb: SeekBar) { seekBarUserTouch = true }
            override fun onStopTrackingTouch(sb: SeekBar) { seekBarUserTouch = false; svc?.node?.engine?.resyncNow() }
        })
        v<Button>(R.id.showCode).setOnClickListener { showPairingCode() }
        v<Button>(R.id.scanQr).setOnClickListener {
            scanLauncher.launch(ScanOptions().setPrompt("Scan the QR code on the TV").setBeepEnabled(false).setOrientationLocked(false))
        }
        v<Button>(R.id.enterCode).setOnClickListener { enterCode() }
        v<Button>(R.id.forget).setOnClickListener { forget() }
        v<Button>(R.id.accessButton).setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                .onFailure { toast("This device has no settings screen for it – use the ADB command") }
        }
        v<CheckBox>(R.id.optPause).setOnCheckedChangeListener { b, checked ->
            if (!b.isPressed && !b.isFocused) return@setOnCheckedChangeListener
            svc?.node?.engine?.let { e -> e.updateSettings(e.settings.copy(pauseMasterWhileFollowerBuffers = checked)) }
        }
        v<CheckBox>(R.id.optRemote).setOnCheckedChangeListener { b, checked ->
            if (!b.isPressed && !b.isFocused) return@setOnCheckedChangeListener
            svc?.node?.engine?.let { e -> e.updateSettings(e.settings.copy(followerCanControl = checked)) }
        }
        v<Button>(R.id.thrDown).setOnClickListener { threshold(-50) }
        v<Button>(R.id.thrUp).setOnClickListener { threshold(+50) }
        v<Button>(R.id.stopStart).setOnClickListener {
            if (svc != null) startService(Intent(this, SyncService::class.java).setAction(SyncService.ACTION_STOP))
            else SyncService.start(this)
            main.postDelayed({ svc?.addListener(refresher); render() }, 500)
        }
    }

    private fun adjust(delta: Long) {
        val e = svc?.node?.engine ?: return
        e.adjustOffset(delta)
        e.resyncNow()
        render()
    }

    private fun threshold(delta: Long) {
        val e = svc?.node?.engine ?: return
        e.updateSettings(e.settings.copy(driftThresholdMs = (e.settings.driftThresholdMs + delta).coerceIn(150, 1_000)))
        render()
    }

    // ---------------- rendering ----------------

    private fun render() {
        val s = svc
        v<Button>(R.id.stopStart).text = getString(if (s == null) R.string.start else R.string.stop)
        if (s == null) {
            v<TextView>(R.id.statusLine).text = "Sync is stopped"
            listOf(R.id.statusDetail, R.id.statusNuvio, R.id.statusDrift, R.id.statusAction).forEach { v<TextView>(it).text = "" }
            return
        }
        val st = s.status
        val e = s.node.engine

        v<TextView>(R.id.statusLine).text = when {
            st.connected -> "Connected to ${st.peerName}"
            s.prefs.all().isEmpty() -> "Not paired yet"
            else -> "Looking for ${s.prefs.all().last().name}…"
        }
        v<TextView>(R.id.statusDetail).text = buildString {
            if (st.connected) append(if (st.timeSynced) "Clocks synced (Wi-Fi round trip ${st.rttMs} ms)" else "Syncing clocks…")
            if (s.lastError.isNotEmpty() && !st.connected) append(s.lastError)
        }
        v<TextView>(R.id.statusNuvio).text = when {
            !s.player.accessGranted -> "Nuvio: needs notification access (see below)"
            !st.localPlayerFound -> "Nuvio: nothing playing on this device"
            else -> "Nuvio: playing \"${st.localTitle.ifBlank { "video" }}\"" + if (st.connected && !st.peerPlayerFound) " · nothing playing on ${st.peerName}" else ""
        }
        v<TextView>(R.id.statusDrift).text = st.driftMs?.takeIf { st.connected && st.localPlayerFound && st.peerPlayerFound }?.let {
            val who = if (st.role == Role.FOLLOWER) "This device" else st.peerName
            "Timing: ${if (abs(it) < 60) "in sync" else "$who ${if (it > 0) "ahead" else "behind"} by ${abs(it)} ms"} · ${st.corrections} corrections"
        } ?: ""
        v<TextView>(R.id.statusAction).text = st.lastAction

        // access
        val needAccess = !s.player.accessGranted
        v<View>(R.id.accessCard).visibility = if (needAccess) View.VISIBLE else View.GONE
        if (needAccess) {
            v<TextView>(R.id.accessText).text =
                if (isTv) getString(R.string.access_tv, SessionAccessService.adbCommand(this)) else getString(R.string.access_phone)
            v<Button>(R.id.accessButton).visibility = if (isTv) View.GONE else View.VISIBLE
        }

        // role
        v<TextView>(R.id.roleText).text = when {
            st.settings.masterId.isEmpty() -> getString(R.string.role_none)
            st.role == Role.MASTER -> getString(R.string.role_master)
            else -> getString(R.string.role_follower, st.peerName.ifBlank { "the other device" })
        }
        v<Button>(R.id.roleButton).visibility = if (st.role == Role.MASTER) View.GONE else View.VISIBLE

        // offset
        val off = e.localOffsetMs()
        val secs = "%.1f s".format(abs(off) / 1000.0)
        v<TextView>(R.id.offsetText).text = when {
            off == 0L -> getString(R.string.offset_zero)
            off > 0 -> getString(R.string.offset_ahead, secs)
            else -> getString(R.string.offset_behind, secs)
        }
        if (!seekBarUserTouch) v<SeekBar>(R.id.offsetSeek).progress = ((off / 100.0).roundToLong() + 600).toInt().coerceIn(0, 1200)

        // pairing
        val peers = s.prefs.all()
        v<TextView>(R.id.pairedList).text =
            if (peers.isEmpty()) getString(R.string.no_paired) else "Paired with: " + peers.joinToString { it.name }
        v<Button>(R.id.forget).visibility = if (peers.isEmpty()) View.GONE else View.VISIBLE
        if (st.connected) v<View>(R.id.codeBox).visibility = View.GONE

        // options
        v<CheckBox>(R.id.optPause).isChecked = st.settings.pauseMasterWhileFollowerBuffers
        v<CheckBox>(R.id.optRemote).isChecked = st.settings.followerCanControl
        v<TextView>(R.id.thresholdText).text = "Correct drift bigger than ${st.settings.driftThresholdMs} ms"
    }

    // ---------------- pairing ----------------

    private fun showPairingCode() {
        val node = svc?.node ?: return toast("Start sync first")
        val code = node.startPairing()
        val uri = node.pairingUri(code)
        v<View>(R.id.codeBox).visibility = View.VISIBLE
        v<TextView>(R.id.codeText).text = code
        v<TextView>(R.id.codeHelp).text = getString(R.string.code_help) + "\nTV address: ${DuoSyncNode.localIpv4() ?: "?"}"
        v<ImageView>(R.id.qr).setImageBitmap(qr(uri, 512))
    }

    private fun enterCode() {
        val node = svc?.node ?: return toast("Start sync first")
        val found = node.discovered().filter { !it.paired }.ifEmpty { node.discovered() }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 16, 48, 0) }
        val hostField = EditText(this).apply { hint = "TV address, e.g. 192.168.1.20"; inputType = InputType.TYPE_CLASS_TEXT }
        val codeField = EditText(this).apply { hint = "6-digit code"; inputType = InputType.TYPE_CLASS_NUMBER }
        if (found.isNotEmpty()) hostField.setText(found.first().host)
        box.addView(TextView(this).apply {
            text = if (found.isEmpty()) "No TV found automatically – type its address (shown under the code on the TV)."
            else "Found: " + found.joinToString { "${it.name} (${it.host})" }
        })
        box.addView(hostField); box.addView(codeField)
        AlertDialog.Builder(this).setTitle("Pair with TV").setView(box)
            .setPositiveButton("Pair") { _, _ ->
                val host = hostField.text.toString().trim()
                val port = found.firstOrNull { it.host == host }?.port ?: DuoSyncNode.DEFAULT_TCP_PORT
                pair(host, port, codeField.text.toString().trim())
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun pair(host: String, port: Int, code: String) {
        val node = svc?.node ?: return toast("Start sync first")
        Thread {
            val result = runCatching { node.pair(host, port, code) }
            main.post {
                result.onSuccess { peer ->
                    // The phone usually holds the headphones and the remote in hand: start as controller.
                    if (!isTv) node.engine.becomeMaster()
                    toast("Paired with ${peer.name}")
                }.onFailure { toast("Pairing failed: ${it.message}") }
                render()
            }
        }.start()
    }

    private fun forget() {
        val s = svc ?: return
        val peers = s.prefs.all()
        if (peers.isEmpty()) return
        AlertDialog.Builder(this).setTitle("Forget a paired device")
            .setItems(peers.map { it.name }.toTypedArray()) { _, i -> s.node.forget(peers[i].deviceId); render() }
            .setNegativeButton("Cancel", null).show()
    }

    // ---------------- helpers ----------------

    private fun qr(text: String, size: Int): Bitmap {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
        val px = IntArray(size * size) { i -> if (m[i % size, i / size]) Color.BLACK else Color.WHITE }
        return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun <T : View> v(id: Int): T = findViewById(id)

}
