package app.gsmgw

import android.content.Context
import androidx.annotation.WorkerThread
import app.gsmgw.ctl.ControlClient
import java.util.concurrent.CopyOnWriteArraySet

/** App-wide connection to the engine daemon: state and log. */
object EngineLink {

    interface Listener {
        fun onLog(line: String)
        fun onState()
    }

    private val client = ControlClient()
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val recent = ArrayDeque<String>()
    @Volatile private var app: Context? = null
    @Volatile var running = false; private set
    @Volatile var engineVersion = 0; private set

    val connected: Boolean get() = client.isConnected

    fun addListener(l: Listener) { listeners.add(l) }
    fun removeListener(l: Listener) { listeners.remove(l) }
    fun recentLines(): List<String> = synchronized(recent) { recent.toList() }

    /** app-side message in the same log */
    fun note(line: String) = push(line)

    private fun push(line: String) {
        synchronized(recent) {
            recent.addLast(line)
            while (recent.size > 600) recent.removeFirst()
        }
        for (l in listeners) l.onLog(line)
    }

    private fun state() { for (l in listeners) l.onState() }

    private val clientListener = object : ControlClient.Listener {
        override fun onLog(line: String) = push(line)
        override fun onState(r: Boolean) { running = r; state() }
        override fun onDisconnected() {
            running = false; state()
            val c = app ?: return
            // the engine went away on its own (e.g. debugging was switched off): bring it back when possible
            if (Prefs.enabled(c)) { push("engine connection lost — it will be restarted when Wi-Fi is available"); AutoStartJob.schedule(c) }
        }
    }

    /** connect to a running engine; false if there is none */
    @WorkerThread
    @Synchronized
    fun attach(ctx: Context): Boolean {
        app = ctx.applicationContext
        if (client.isConnected) return true
        val info = client.connect(Prefs.token(ctx), BuildConfig.VERSION_CODE, clientListener) ?: run { running = false; state(); return false }
        engineVersion = info.version
        running = info.running
        state()
        return true
    }

    /** ask an engine from an older app version to replace itself (needs neither Wi-Fi nor ADB) */
    @WorkerThread
    @Synchronized
    fun requestUpgrade(ctx: Context, apk: String, version: Int): Boolean {
        if (!attach(ctx)) return false
        val sent = client.upgrade(apk, version)
        Thread.sleep(300)
        client.close()
        return sent
    }

    /** @return true once the gateway really runs (the engine explains a failure in the log) */
    @WorkerThread
    fun startGateway(ip: String): Boolean {
        if (!client.start(ip)) return false
        val end = System.currentTimeMillis() + 12000
        while (System.currentTimeMillis() < end) { if (running) return true; Thread.sleep(200) }
        return false
    }
    fun stopGateway() = client.stop()
}
