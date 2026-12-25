package app.gsmgw

import android.os.Looper
import android.os.Process
import android.system.Os
import android.util.Base64
import android.util.Log
import app.gsmgw.ctl.ControlServer
import app.gsmgw.ctl.Ctl
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream

/**
 * Entry point of the engine daemon, started by [EngineLauncher] through the app's own ADB connection:
 *   CLASSPATH=<base.apk> app_process /system/bin --nice-name=gsmgw_engine app.gsmgw.ShellMain <token> <version>
 * Runs as the shell user, independent of the app process and of Wi-Fi, and talks to the app over 127.0.0.1.
 */
object ShellMain {

    const val SIP_PORT = 5060
    const val RTP_PORT = 40000

    /** written straight to the process' stdout (the engine log): some ROMs redirect System.out */
    private val out = PrintStream(FileOutputStream(FileDescriptor.out), true)

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            if (args.firstOrNull() == "--check") {
                out.println("${EngineLauncher.CHECK_OK} uid=${Process.myUid()}")
                exit(0)
            }
            run(args)
        } catch (t: Throwable) {
            out.println("FATAL: ${t.stackTraceToString()}")
            exit(1)
        }
    }

    private fun exit(code: Int): Nothing { out.flush(); Runtime.getRuntime().halt(code); throw IllegalStateException() }

    private fun run(args: Array<String>) {
        val token = args.getOrNull(0).orEmpty()
        val version = args.getOrNull(1)?.toIntOrNull() ?: 0
        if (token.length < 16) { out.println("usage: ShellMain <token> <version>"); exit(2) }

        // leave the launching shell's session/process group, or adbd takes us down together with it
        try { Os.setsid() } catch (_: Throwable) {}      // EPERM = we already lead our own
        // a failure in one worker thread must not take the whole gateway down
        Thread.setDefaultUncaughtExceptionHandler { t, e -> out.println("error in thread ${t.name}: ${e.stackTraceToString()}") }
        out.println("engine v$version uid=${Process.myUid()} pid=${Process.myPid()}")

        @Suppress("DEPRECATION")
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
        killOldEngines()
        val notes = ArrayList<String>()
        ShellCtx.prepare(BuildConfig.APPLICATION_ID) { out.println(it); notes.add(it) }     // main thread only

        val engine = GatewayEngine()
        lateinit var ctl: ControlServer
        ctl = ControlServer(token, version, Ctl.PORT, object : ControlServer.Engine {
            override fun start(ip: String?) = engine.start(if (ip.isNullOrBlank()) NetUtil.bestIp() else ip, SIP_PORT, RTP_PORT)
            override fun stop() = engine.stop()
            override fun isRunning(): Boolean = engine.isRunning()
            override fun upgrade(apk: String?, version: String?) = upgrade(apk.orEmpty(), token, version.orEmpty()) { ctl.log(it) }
        }, Runnable { out.println("quit requested"); exit(0) })
        engine.logSink = { ctl.log(it) }
        engine.smsSender = { to, body -> sendSmsViaApp(token, to, body) { ctl.log(it) } }

        ctl.start()
        out.println("${EngineLauncher.READY_MARK} port=${Ctl.PORT}")
        ctl.log("engine ready (v$version, uid ${Process.myUid()})")
        notes.forEach { ctl.log(it) }
        Looper.loop()
    }

    /** an older engine (also the one the Shizuku version used) would still hold the ports */
    private fun killOldEngines() {
        val me = Process.myPid()
        var killed = 0
        for (d in File("/proc").listFiles().orEmpty()) {
            val pid = d.name.toIntOrNull() ?: continue
            if (pid == me) continue
            val name = try { File(d, "cmdline").readText().substringBefore('\u0000') } catch (_: Throwable) { continue }
            if (name == Ctl.NICE_NAME || name == "app.gsmgw:engine") { Process.killProcess(pid); killed++; out.println("replaced old engine pid=$pid") }
        }
        if (killed > 0) Thread.sleep(600)
    }

    /** We already are the shell user, so an app update can swap the engine without Wi-Fi or ADB. */
    private fun upgrade(apk: String, token: String, version: String, log: (String) -> Unit) {
        val v = version.toIntOrNull()
        if (v == null || !Regex("/data/app/[A-Za-z0-9_.=~/-]+\\.apk").matches(apk) || !File(apk).canRead()) { log("upgrade refused: $apk"); return }
        log("replacing engine with app version $v…")
        val launcher = EngineLauncher(sh = { "" }, isUp = { false }, log = {})
        ProcessBuilder("sh", "-c", launcher.startCommand(apk, token, v, "setsid", "upgrade")).start().waitFor()
    }

    /**
     * SMS must be sent by the app itself (its package is the one holding SEND_SMS). The app may be
     * frozen or not running at all, so wake it with an explicit broadcast; the ordered-broadcast
     * result tells us whether the SMS was really accepted.
     */
    private fun sendSmsViaApp(token: String, to: String, body: String, log: (String) -> Unit): Boolean {
        fun b64(s: String) = Base64.encodeToString(s.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP)
        return try {
            val p = ProcessBuilder(
                "am", "broadcast", "--user", "0", "--include-stopped-packages", "--receiver-foreground",
                "-n", "${BuildConfig.APPLICATION_ID}/app.gsmgw.SmsSendReceiver", "-a", SmsSendReceiver.ACTION,
                "--es", SmsSendReceiver.EXTRA_TOKEN, token,
                "--es", SmsSendReceiver.EXTRA_TO, b64(to),
                "--es", SmsSendReceiver.EXTRA_BODY, b64(body)
            ).redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText().trim(); p.waitFor()
            val ok = Regex("result=${SmsSendReceiver.RESULT_SENT}\\b").containsMatchIn(text)
            if (!ok) log("SMS hand-off failed: ${text.lines().lastOrNull().orEmpty().take(200)}")
            ok
        } catch (t: Throwable) { log("SMS hand-off error: $t"); Log.w("GSMGW", t); false }
    }
}
