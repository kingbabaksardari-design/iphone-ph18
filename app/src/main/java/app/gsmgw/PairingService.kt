package app.gsmgw

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import app.gsmgw.adb.GwAdbManager
import io.github.muntashirakon.adb.android.AdbMdns
import java.net.ConnectException
import java.util.concurrent.Executors

/**
 * One-time Wireless-debugging pairing. Android shows a 6-digit code in Settings and cancels it as soon
 * as that screen is left, so the code is typed into this service's notification (or into the app in
 * split-screen). Afterwards the gateway is started right away.
 */
class PairingService : Service() {

    companion object {
        const val ACTION_START = "app.gsmgw.PAIR_START"
        const val ACTION_CODE = "app.gsmgw.PAIR_CODE"
        const val ACTION_STOP = "app.gsmgw.PAIR_STOP"
        const val EXTRA_CODE = "code"
        private const val KEY_REPLY = "pair_code"

        /** last status line, for the activity */
        @Volatile var status: String = ""
            private set
        @Volatile var active = false
            private set
        /** live pairing status for the UI: (text, finished-successfully) */
        @Volatile var ui: ((String, Boolean) -> Unit)? = null

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, PairingService::class.java).setAction(ACTION_START))
        }

        fun submitCode(ctx: Context, code: String) {
            ctx.startForegroundService(Intent(ctx, PairingService::class.java).setAction(ACTION_CODE).putExtra(EXTRA_CODE, code))
        }
    }

    private val exec = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var mdns: AdbMdns? = null
    @Volatile private var pairPort = -1
    @Volatile private var pairHost: String? = null
    @Volatile private var busy = false
    private var foreground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // every start must promote to foreground quickly (startForegroundService contract)
        goForeground(getString(if (pairPort > 0) R.string.pair_found else R.string.pair_wait), withReply = pairPort > 0)
        when (intent?.action) {
            ACTION_START -> startDiscovery()
            ACTION_CODE -> {
                startDiscovery()
                val code = intent.getStringExtra(EXTRA_CODE)
                    ?: RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_REPLY)?.toString()
                if (code != null) pair(code)
            }
            ACTION_STOP -> finish(0)
        }
        return START_NOT_STICKY
    }

    private fun startDiscovery() {
        if (mdns != null) return
        active = true
        mdns = AdbMdns(this, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { host, port ->
            if (port > 0) {
                pairPort = port
                pairHost = host?.hostAddress
                update(getString(R.string.pair_found), withReply = true)
            } else if (!busy) {
                pairPort = -1
                update(getString(R.string.pair_wait), withReply = false)
            }
        }.also { it.start() }
    }

    private fun pair(raw: String) {
        val code = raw.filter { it.isDigit() }
        if (code.length != 6) { update(getString(R.string.pair_len), withReply = pairPort > 0); return }
        if (busy) return
        val port = pairPort
        if (port <= 0) {
            update(getString(R.string.pair_no_dialog), withReply = false)
            return
        }
        busy = true
        update(getString(R.string.pair_busy), withReply = false)
        exec.execute {
            try {
                val mgr = GwAdbManager.get(this)
                try {
                    mgr.pair("127.0.0.1", port, code)
                } catch (e: ConnectException) {
                    val h = pairHost ?: throw e
                    mgr.pair(h, port, code)
                }
                Prefs.setPaired(this, true)
                EngineLink.note("paired ✓")
                update(getString(R.string.pair_ok), withReply = false)
                val r = Bootstrap.ensureEngine(this) { EngineLink.note(it) }
                if (r.status == Bootstrap.Status.RUNNING && EngineLink.attach(this) && EngineLink.startGateway(NetUtil.bestIp())) {
                    Prefs.setEnabled(this, true)
                    update(getString(R.string.pair_done), withReply = false, finished = true)
                } else {
                    EngineLink.note("→ ${r.status} ${r.detail}")
                    update(getString(R.string.pair_continue), withReply = false)
                }
                finish(5000)
            } catch (t: Throwable) {
                EngineLink.note("pairing failed: $t ${t.cause ?: ""}")
                update(getString(R.string.pair_wrong), withReply = true)
            } finally {
                busy = false
            }
        }
    }

    private fun buildNotification(text: String, withReply: Boolean): Notification {
        Notif.ensureChannels(this)
        val b = Notification.Builder(this, Notif.CH_SETUP)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(getString(R.string.pair_notif_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(Notif.openAppIntent(this))
            .setOnlyAlertOnce(!withReply)
            .setOngoing(true)
        if (withReply) {
            val ri = RemoteInput.Builder(KEY_REPLY).setLabel(getString(R.string.code_hint)).build()
            val pi = PendingIntent.getService(this, 1,
                Intent(this, PairingService::class.java).setAction(ACTION_CODE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
            b.addAction(Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_menu_edit), getString(R.string.pair_enter), pi)
                .addRemoteInput(ri).build())
        }
        val stop = PendingIntent.getService(this, 2,
            Intent(this, PairingService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        b.addAction(Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), getString(R.string.pair_cancel), stop).build())
        return b.build()
    }

    private fun goForeground(text: String, withReply: Boolean) {
        status = text
        val n = buildNotification(text, withReply)
        if (!foreground) {
            startForeground(Notif.ID_PAIRING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            foreground = true
        } else {
            getSystemService(NotificationManager::class.java)?.notify(Notif.ID_PAIRING, n)
        }
    }

    private fun update(text: String, withReply: Boolean, finished: Boolean = false) {
        try { ui?.invoke(text, finished) } catch (_: Throwable) {}
        main.post { if (foreground) goForeground(text, withReply) }
    }

    private fun finish(delayMs: Long) {
        main.postDelayed({
            try { mdns?.stop() } catch (_: Throwable) {}
            mdns = null
            active = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
            stopSelf()
        }, delayMs)
    }

    override fun onDestroy() {
        try { mdns?.stop() } catch (_: Throwable) {}
        mdns = null
        active = false
        exec.shutdown()
        super.onDestroy()
    }
}
