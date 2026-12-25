package app.gsmgw

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import androidx.annotation.WorkerThread
import app.gsmgw.adb.GwAdbManager
import app.gsmgw.ctl.ControlClient
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.android.AdbMdns
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Brings the engine daemon up. If it already runs, nothing else is needed (no Wi-Fi, no ADB).
 * Otherwise: Wireless debugging on -> connect with our paired key -> [EngineLauncher].
 *
 * Android rules this has to live with (AdbDebuggingManager / AdbService in AOSP):
 *  - Wireless debugging only turns on while the phone is a CLIENT of a Wi-Fi network; with only its own
 *    hotspot on, the system resets the setting to 0.
 *  - on every Wi-Fi it has not seen before, the system first asks "Allow wireless debugging on this network?".
 *  - when Wi-Fi goes away Wireless debugging goes off. If USB debugging is off too, adbd is stopped together
 *    with everything it started, so USB debugging must stay ON for the engine to survive in hotspot mode.
 */
object Bootstrap {

    enum class Status { RUNNING, NEED_WIFI, NEED_DEVELOPER_OPTIONS, NEED_WIRELESS_DEBUGGING, NEED_PAIRING, FAILED }
    data class Result(val status: Status, val detail: String = "")

    @WorkerThread
    @Synchronized
    fun ensureEngine(ctx: Context, log: (String) -> Unit): Result {
        val app = ctx.applicationContext
        val token = Prefs.token(app)
        val ver = BuildConfig.VERSION_CODE
        val apk = app.applicationInfo.sourceDir
        val isUp = { ControlClient.probe(token, ver, 1000)?.version == ver }

        val running = ControlClient.probe(token, ver, 1500)
        if (running?.version == ver) return Result(Status.RUNNING)
        if (running != null) {
            log("updating engine v${running.version} → v$ver")
            if (EngineLink.requestUpgrade(app, apk, ver)) {
                val end = System.currentTimeMillis() + 15000
                while (System.currentTimeMillis() < end) { if (isUp()) return Result(Status.RUNNING); Thread.sleep(400) }
            }
            log("in-place update did not work — starting it again over ADB")
        }

        if (!wifiConnected(app)) return Result(Status.NEED_WIFI)
        val mayChange = hasWriteSecureSettings(app)
        if (!devOptionsEnabled(app) && !mayChange) return Result(Status.NEED_DEVELOPER_OPTIONS)
        if (mayChange) prepareAdbSettings(app, log)
        if (!wirelessDebuggingEnabled(app) && !(mayChange && enableWirelessDebugging(app, log))) return Result(Status.NEED_WIRELESS_DEBUGGING)

        val mgr = GwAdbManager.get(app)
        try {
            connect(app, mgr, log)
            if (!mayChange) {
                shell(mgr, "pm grant ${app.packageName} ${Manifest.permission.WRITE_SECURE_SETTINGS}")
                if (hasWriteSecureSettings(app)) {
                    log("automatic start enabled ✓")
                    if (prepareAdbSettings(app, log)) connect(app, mgr, log)      // adbd may have restarted
                }
            }
            Prefs.setPaired(app, true)
        } catch (e: AdbPairingRequiredException) {
            Prefs.setPaired(app, false)
            close(mgr)
            return Result(Status.NEED_PAIRING)
        } catch (e: Throwable) {
            close(mgr)
            log("ADB: ${e.message ?: e}")
            return if (Prefs.paired(app)) Result(Status.FAILED, "ADB connection failed: ${rootMessage(e)}") else Result(Status.NEED_PAIRING)
        }
        log("connected to the system ✓")

        val report = try {
            EngineLauncher({ shell(mgr, it) }, isUp, log).launch(apk, token, ver)
        } catch (t: Throwable) { "launch error: ${rootMessage(t)}" } finally { close(mgr) }
        if (report != null) return Result(Status.FAILED, report)
        Thread.sleep(1500)
        return if (isUp()) Result(Status.RUNNING) else Result(Status.FAILED, "the engine started but was stopped when the ADB connection closed")
    }

    private fun rootMessage(t: Throwable): String { var c = t; while (c.cause != null && c.cause !== c) c = c.cause!!; return c.message ?: c.toString() }
    private fun close(mgr: AbsAdbConnectionManager) { try { mgr.disconnect() } catch (_: Throwable) {} }

    // ------------------------------------------------------------------ state

    /** connected to a Wi-Fi network as a client. The phone's own hotspot does not count (see class comment). */
    fun wifiConnected(ctx: Context): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
        @Suppress("DEPRECATION")
        return cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    }

    fun hasWriteSecureSettings(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    private fun global(ctx: Context, key: String) = try { Settings.Global.getInt(ctx.contentResolver, key, 0) } catch (_: Throwable) { 0 }
    fun devOptionsEnabled(ctx: Context) = global(ctx, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED) == 1
    fun usbDebuggingEnabled(ctx: Context) = global(ctx, Settings.Global.ADB_ENABLED) == 1
    fun wirelessDebuggingEnabled(ctx: Context) = global(ctx, ADB_WIFI) == 1

    private const val ADB_WIFI = "adb_wifi_enabled"

    /** @return true if USB debugging had to be switched on (this may restart adbd) */
    private fun prepareAdbSettings(ctx: Context, log: (String) -> Unit): Boolean {
        val cr = ctx.contentResolver
        try {
            if (!devOptionsEnabled(ctx)) Settings.Global.putInt(cr, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1)
            Settings.Global.putLong(cr, "adb_allowed_connection_time", 0L)     // otherwise Android forgets our pairing after 7 days
            if (!usbDebuggingEnabled(ctx)) {
                Settings.Global.putInt(cr, Settings.Global.ADB_ENABLED, 1)
                log("USB debugging turned on (keeps the engine alive without Wi-Fi)")
                Thread.sleep(3000)
                return true
            }
        } catch (t: Throwable) { log("could not change debugging settings: ${t.message}") }
        return false
    }

    /** The system may first show its "allow on this network?" dialog, during which the setting reads 0. */
    private fun enableWirelessDebugging(ctx: Context, log: (String) -> Unit): Boolean {
        try { Settings.Global.putInt(ctx.contentResolver, ADB_WIFI, 1) } catch (t: Throwable) { log("Wireless debugging: ${t.message}"); return false }
        val end = System.currentTimeMillis() + 30000
        var on = 0; var told = false
        while (System.currentTimeMillis() < end) {
            Thread.sleep(500)
            if (wirelessDebuggingEnabled(ctx)) { if (++on >= 3) return true }
            else {
                on = 0
                if (!told) { told = true; log("▶ If Android asks \"Allow wireless debugging on this network?\": tick \"Always allow\" and tap Allow") }
            }
        }
        return false
    }

    // ------------------------------------------------------------------ ADB

    /** find adbd's current TLS port (it changes every time) and connect to it over loopback */
    private fun connect(ctx: Context, mgr: AbsAdbConnectionManager, log: (String) -> Unit) {
        var last: Throwable = IOException("Wireless debugging port not found")
        for (attempt in 1..3) {
            close(mgr)
            val ports = LinkedBlockingQueue<Int>()
            val mdns = AdbMdns(ctx, AdbMdns.SERVICE_TYPE_TLS_CONNECT) { _, port -> if (port > 0) ports.offer(port) }
            try {
                mdns.start()
                val end = System.currentTimeMillis() + 8000
                val tried = HashSet<Int>()
                while (true) {      // stale announcements are possible: try every port we are told about
                    val port = ports.poll(maxOf(0, end - System.currentTimeMillis()), TimeUnit.MILLISECONDS) ?: break
                    if (!tried.add(port)) continue
                    try {
                        if (mgr.connect("127.0.0.1", port)) return
                    } catch (e: AdbPairingRequiredException) { throw e
                    } catch (e: Throwable) { last = e }
                    close(mgr)
                }
            } finally { try { mdns.stop() } catch (_: Throwable) {} }
            log("looking for Wireless debugging… ($attempt/3)")
            Thread.sleep(1000)
        }
        throw last
    }

    /** run one shell command over our ADB connection and return its output */
    private fun shell(mgr: AbsAdbConnectionManager, cmd: String, timeoutMs: Long = 25000): String {
        val stream = mgr.openStream("shell:$cmd")
        val out = ByteArrayOutputStream()
        val reader = thread(name = "adb-shell-read", isDaemon = true) {
            val buf = ByteArray(8192)
            try {
                val input = stream.openInputStream()
                while (true) { val n = input.read(buf); if (n < 0) break; synchronized(out) { out.write(buf, 0, n) } }
            } catch (_: Throwable) {}
        }
        reader.join(timeoutMs)
        try { stream.close() } catch (_: Throwable) {}
        return synchronized(out) { String(out.toByteArray(), Charsets.UTF_8) }
    }
}
