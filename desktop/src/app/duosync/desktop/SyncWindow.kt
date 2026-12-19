package app.duosync.desktop

import app.duosync.core.DuoSyncNode
import app.duosync.core.Role
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.GridLayout
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.image.BufferedImage
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.WindowConstants
import kotlin.math.abs

/**
 * Small DuoSync window for Nuvio Desktop. Opened from the tray icon or Nuvio's Ctrl+Shift+D.
 * Plain Swing so it works on top of Nuvio's player without touching Nuvio's Compose UI.
 * Every control is keyboard-focusable (Tab / arrows / Enter / Space).
 */
object SyncWindow {
    private var frame: JFrame? = null

    fun installTray() {
        if (!SystemTray.isSupported()) return
        SwingUtilities.invokeLater {
            runCatching {
                val icon = TrayIcon(trayImage(), "DuoSync – two-device sync")
                icon.isImageAutoSize = true
                icon.addActionListener { show() }
                SystemTray.getSystemTray().add(icon)
            }
        }
    }

    fun show() = SwingUtilities.invokeLater {
        val f = frame ?: build().also { frame = it }
        f.isVisible = true
        f.toFront()
        f.requestFocus()
    }

    private val bg = Color(0x10, 0x14, 0x18)
    private val card = Color(0x1C, 0x23, 0x2B)
    private val fg = Color(0xEC, 0xEF, 0xF1)
    private val dim = Color(0x90, 0xA4, 0xAE)
    private val accent = Color(0x4F, 0xC3, 0xF7)

    private fun build(): JFrame {
        val f = JFrame("DuoSync")
        f.defaultCloseOperation = WindowConstants.HIDE_ON_CLOSE
        f.isAlwaysOnTop = true
        val root = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); background = bg; border = BorderFactory.createEmptyBorder(14, 14, 14, 14) }

        val status = label("", 18f, bold = true)
        val detail = label("", 13f)
        val nuvio = label("", 13f)
        val drift = label("", 13f)
        val action = label("", 12f, color = dim)
        root.add(section(status, detail, nuvio, drift, action))

        val role = label("", 13f)
        val roleBtn = button("Control from this PC") { DuoSyncDesktop.node?.engine?.becomeMaster() }
        root.add(section(label("Who controls playback", 15f, bold = true), role, roleBtn))

        val offset = label("", 13f)
        fun adj(d: Long) { DuoSyncDesktop.node?.engine?.let { it.adjustOffset(d); it.resyncNow() } }
        val offBtns = JPanel(GridLayout(1, 6, 6, 0)).apply {
            isOpaque = false
            add(button("−1 s") { adj(-1000) }); add(button("−0.1 s") { adj(-100) })
            add(button("+0.1 s") { adj(100) }); add(button("+1 s") { adj(1000) })
            add(button("Reset") { DuoSyncDesktop.node?.engine?.let { it.setLocalOffset(0); it.resyncNow() } })
            add(button("Resync") { DuoSyncDesktop.node?.engine?.resyncNow() })
        }
        root.add(section(label("Timing offset", 15f, bold = true), offset, offBtns,
            label("Use when the two versions don't line up (longer intro, logo, ads).", 12f, color = dim)))

        val code = label(" ", 40f, bold = true, color = accent)
        val codeHelp = label(" ", 12f, color = dim)
        val paired = label("", 13f)
        val pairBtn = button("Show pairing code") {
            val n = DuoSyncDesktop.node ?: return@button
            code.text = n.startPairing()
            codeHelp.text = "<html>On your phone: DuoSync → \"Enter the code instead\".<br>PC address: ${DuoSyncNode.localIpv4() ?: "?"} · valid 5 minutes</html>"
        }
        val forgetBtn = button("Forget paired device") {
            val n = DuoSyncDesktop.node ?: return@button
            val peers = DuoSyncDesktop.store.all()
            if (peers.isEmpty()) return@button
            val pick = JOptionPane.showInputDialog(f, "Forget which device?", "DuoSync", JOptionPane.QUESTION_MESSAGE, null,
                peers.map { it.name }.toTypedArray(), peers.last().name) ?: return@button
            peers.firstOrNull { it.name == pick }?.let { n.forget(it.deviceId) }
        }
        root.add(section(label("Pairing", 15f, bold = true), paired, pairBtn, code, codeHelp, forgetBtn))

        val optPause = JCheckBox("Pause the controlling device while the other one buffers").also { style(it) }
        val optRemote = JCheckBox("Let the following device's remote control both").also { style(it) }
        optPause.addActionListener { DuoSyncDesktop.node?.engine?.let { e -> e.updateSettings(e.settings.copy(pauseMasterWhileFollowerBuffers = optPause.isSelected)) } }
        optRemote.addActionListener { DuoSyncDesktop.node?.engine?.let { e -> e.updateSettings(e.settings.copy(followerCanControl = optRemote.isSelected)) } }
        root.add(section(label("Options", 15f, bold = true), optPause, optRemote))

        fun render() {
            val n = DuoSyncDesktop.node ?: return
            val st = n.engine.status()
            val peers = DuoSyncDesktop.store.all()
            status.text = when {
                st.connected -> "Connected to ${st.peerName}"
                peers.isEmpty() -> "Not paired yet"
                else -> "Looking for ${peers.last().name}…"
            }
            detail.text = if (st.connected) (if (st.timeSynced) "Clocks synced (round trip ${st.rttMs} ms)" else "Syncing clocks…") else ""
            nuvio.text = if (st.localPlayerFound) "Nuvio: playing ${st.localTitle.ifBlank { "video" }}" else "Nuvio: start a video to sync"
            drift.text = st.driftMs?.takeIf { st.connected && st.localPlayerFound && st.peerPlayerFound }?.let {
                val who = if (st.role == Role.FOLLOWER) "This PC" else st.peerName
                "Timing: " + (if (abs(it) < 60) "in sync" else "$who ${if (it > 0) "ahead" else "behind"} by ${abs(it)} ms") + " · ${st.corrections} corrections"
            } ?: " "
            action.text = st.lastAction.ifBlank { " " }
            role.text = when {
                st.settings.masterId.isEmpty() -> "Nobody is in control yet."
                st.role == Role.MASTER -> "This PC is in control; the other device follows."
                else -> "This PC follows ${st.peerName.ifBlank { "the other device" }}."
            }
            roleBtn.isVisible = st.role != Role.MASTER
            val off = n.engine.localOffsetMs()
            offset.text = when {
                off == 0L -> "No offset"
                off > 0 -> "This PC's video runs %.1f s ahead".format(off / 1000.0)
                else -> "This PC's video runs %.1f s behind".format(-off / 1000.0)
            }
            paired.text = if (peers.isEmpty()) "Not paired with anything yet." else "Paired with: " + peers.joinToString { it.name }
            if (st.connected) { code.text = " "; codeHelp.text = " " }
            optPause.isSelected = st.settings.pauseMasterWhileFollowerBuffers
            optRemote.isSelected = st.settings.followerCanControl
        }
        Timer(500) { if (f.isVisible) render() }.start()
        render()

        f.contentPane = javax.swing.JScrollPane(root).apply { border = null; viewport.background = bg }
        f.size = Dimension(560, 760)
        f.setLocationRelativeTo(null)
        return f
    }

    private fun section(vararg c: JComponent) = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        background = card
        border = BorderFactory.createEmptyBorder(10, 12, 10, 12)
        alignmentX = 0f
        c.forEach { it.alignmentX = 0f; add(it); add(Box.createVerticalStrut(4)) }
    }.let { p -> JPanel(BorderLayout()).apply { isOpaque = false; border = BorderFactory.createEmptyBorder(0, 0, 10, 0); add(p); alignmentX = 0f } }

    private fun label(t: String, size: Float, bold: Boolean = false, color: Color = fg) = JLabel(t).apply {
        foreground = color
        font = font.deriveFont(if (bold) Font.BOLD else Font.PLAIN, size)
    }

    private fun button(t: String, onClick: () -> Unit) = JButton(t).apply {
        isFocusable = true
        addActionListener { onClick() }
    }

    private fun style(c: JCheckBox) { c.isOpaque = false; c.foreground = fg; c.isFocusable = true }

    private fun trayImage(): BufferedImage {
        val img = BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.color = accent; g.fillRect(2, 6, 18, 12)
        g.color = fg; g.fillRect(16, 14, 14, 16)
        g.color = bg; g.fillRect(18, 16, 10, 12)
        g.dispose()
        return img
    }
}
