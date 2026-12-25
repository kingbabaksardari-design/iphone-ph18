package app.gsmgw

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import app.gsmgw.Bootstrap.Status
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity(), EngineLink.Listener {

    private lateinit var out: TextView
    private lateinit var scroll: ScrollView
    @Volatile private var busy = false
    @Volatile private var visible = false

    private fun text(id: Int) = findViewById<TextView>(id)
    private fun show(id: Int, on: Boolean) { findViewById<View>(id).visibility = if (on) View.VISIBLE else View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        out = text(R.id.out); scroll = findViewById(R.id.scroll)
        Notif.ensureChannels(this)

        val need = mutableListOf(Manifest.permission.SEND_SMS)
        if (android.os.Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
        need.removeAll { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 2)

        findViewById<Button>(R.id.start).setOnClickListener { start() }
        findViewById<Button>(R.id.stop).setOnClickListener { stop() }
        findViewById<Button>(R.id.copy).setOnClickListener { copyLog() }
        findViewById<Button>(R.id.submit).setOnClickListener {
            val f = findViewById<EditText>(R.id.code)
            PairingService.submitCode(this, f.text.toString()); f.setText("")
        }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        out.text = EngineLink.recentLines().joinToString("") { it + "\n" }
        EngineLink.addListener(this)
        PairingService.ui = { s, done -> runOnUiThread {
            text(R.id.stepStatus).text = s; show(R.id.stepStatus, true)
            if (done) show(R.id.stepCard, false)
            refresh()
        } }
        if (PairingService.active) { showStep(Status.NEED_PAIRING); text(R.id.stepStatus).text = PairingService.status; show(R.id.stepStatus, true) }
        // addresses change whenever Wi-Fi or the hotspot is switched, so keep them live while visible
        thread(name = "ui-refresh", isDaemon = true) {
            while (visible) {
                if (!busy) EngineLink.attach(this)
                runOnUiThread { refresh() }
                Thread.sleep(3000)
            }
        }
    }

    override fun onStop() {
        visible = false
        EngineLink.removeListener(this)
        PairingService.ui = null
        super.onStop()
    }

    // ---------------------------------------------------------------- actions

    private fun start() {
        if (busy) return
        busy = true
        Prefs.setEnabled(this, true)
        show(R.id.stepCard, false)
        EngineLink.note("— start (app v${BuildConfig.VERSION_NAME}) —")
        refresh()
        thread(name = "ui-start") {
            val r = try {
                Bootstrap.ensureEngine(this) { EngineLink.note(it) }
            } catch (t: Throwable) { Bootstrap.Result(Status.FAILED, t.stackTraceToString()) }
            if (r.detail.isNotBlank()) EngineLink.note(r.detail)
            val status = when {
                r.status != Status.RUNNING -> r.status
                EngineLink.attach(this) && EngineLink.startGateway(NetUtil.bestIp()) -> Status.RUNNING
                else -> Status.FAILED
            }
            if (status != Status.RUNNING) EngineLink.note("→ $status")
            busy = false
            runOnUiThread {
                if (status != Status.RUNNING) {
                    if (status == Status.NEED_PAIRING) try { PairingService.start(this) } catch (t: Throwable) { EngineLink.note("pairing service: $t") }
                    showStep(status)
                }
                refresh()
            }
        }
    }

    private fun stop() {
        Prefs.setEnabled(this, false)
        thread(name = "ui-stop") { if (EngineLink.attach(this)) EngineLink.stopGateway(); runOnUiThread { refresh() } }
    }

    private fun copyLog() {
        val header = "GSMGW ${BuildConfig.VERSION_NAME} · Android ${android.os.Build.VERSION.RELEASE} · ${android.os.Build.MODEL}\n" +
            "wifi=${Bootstrap.wifiConnected(this)} dev=${Bootstrap.devOptionsEnabled(this)} usbdbg=${Bootstrap.usbDebuggingEnabled(this)} " +
            "wd=${Bootstrap.wirelessDebuggingEnabled(this)} paired=${Prefs.paired(this)} auto=${Bootstrap.hasWriteSecureSettings(this)}\n" +
            NetUtil.lan().joinToString { "${it.name}=${it.ip}/${it.prefix}" } + "\n\n"
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("gsmgw", header + EngineLink.recentLines().joinToString("\n")))
        Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
    }

    // ---------------------------------------------------------------- the one thing the user has to do next

    private fun showStep(s: Status) {
        class Step(val title: Int, val body: Int, val button: Int, val action: String?)
        val step = when (s) {
            Status.NEED_WIFI -> Step(R.string.step_wifi_title, R.string.step_wifi, R.string.open_wifi, Settings.ACTION_WIFI_SETTINGS)
            Status.NEED_DEVELOPER_OPTIONS -> Step(R.string.step_dev_title, R.string.step_dev, R.string.open_about, Settings.ACTION_DEVICE_INFO_SETTINGS)
            Status.NEED_WIRELESS_DEBUGGING -> Step(R.string.step_wd_title, R.string.step_wd, R.string.open_dev, Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            Status.NEED_PAIRING -> Step(R.string.step_pair_title, R.string.step_pair, R.string.open_dev, Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            Status.FAILED -> Step(R.string.step_failed_title, R.string.step_failed, R.string.copy_log, null)
            Status.RUNNING -> return
        }
        text(R.id.stepTitle).setText(step.title)
        text(R.id.stepText).setText(step.body)
        show(R.id.stepStatus, false)
        show(R.id.codeRow, s == Status.NEED_PAIRING)
        val b = findViewById<Button>(R.id.stepButton)
        b.setText(step.button)
        b.setOnClickListener {
            if (step.action == null) copyLog()
            else try { startActivity(Intent(step.action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            catch (_: Throwable) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }
        show(R.id.stepCard, true)
        scroll.post { scroll.scrollTo(0, 0) }
    }

    private fun refresh() {
        val on = EngineLink.connected && EngineLink.running
        text(R.id.state).setText(if (busy) R.string.gw_working else if (on) R.string.gw_running else R.string.gw_stopped)
        text(R.id.engine).setText(if (EngineLink.connected) R.string.engine_ready else R.string.engine_off)
        val ip = NetUtil.bestIp()
        text(R.id.domain).text = if (ip == "0.0.0.0") getString(R.string.no_network) else ip
        findViewById<View>(R.id.start).isEnabled = !busy && !on
        findViewById<View>(R.id.stop).isEnabled = !busy && on
        if (on) show(R.id.stepCard, false)
    }

    // ---------------------------------------------------------------- EngineLink.Listener

    override fun onState() { runOnUiThread { refresh() } }

    override fun onLog(line: String) = runOnUiThread {
        out.append(line + "\n")
        if (findViewById<View>(R.id.stepCard).visibility == View.GONE) scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }
}
