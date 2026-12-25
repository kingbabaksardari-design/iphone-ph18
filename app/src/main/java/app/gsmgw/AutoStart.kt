package app.gsmgw

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import kotlin.concurrent.thread

/** After a reboot (or an app update) bring the gateway back by itself once Wi-Fi is available. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> if (Prefs.enabled(context)) AutoStartJob.schedule(context)
            // a running engine updates itself, which needs no Wi-Fi
            Intent.ACTION_MY_PACKAGE_REPLACED -> if (Prefs.enabled(context)) AutoStartJob.schedule(context, needWifi = false)
        }
    }
}

class AutoStartJob : JobService() {

    companion object {
        private const val JOB_ID = 4711

        fun schedule(ctx: Context, needWifi: Boolean = true) {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            val wifi = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)   // a hotspot without internet is fine too
                .build()
            val job = JobInfo.Builder(JOB_ID, ComponentName(ctx, AutoStartJob::class.java))
                .apply { if (needWifi) setRequiredNetwork(wifi) else setMinimumLatency(1000) }
                .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_LINEAR)
                .build()
            val r = js.schedule(job)
            Log.i("GSMGW", "auto-start job scheduled (result=$r)")
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        thread(name = "gsmgw-autostart") {
            var retry = false
            try {
                val r = Bootstrap.ensureEngine(this) { EngineLink.note(it) }
                when (r.status) {
                    Bootstrap.Status.RUNNING -> if (EngineLink.attach(this)) EngineLink.startGateway(NetUtil.bestIp())
                    Bootstrap.Status.NEED_WIFI -> schedule(this)       // continue as soon as Wi-Fi is there
                    Bootstrap.Status.FAILED -> { retry = true; Log.w("GSMGW", "autostart: ${r.detail}") }
                    Bootstrap.Status.NEED_PAIRING, Bootstrap.Status.NEED_WIRELESS_DEBUGGING, Bootstrap.Status.NEED_DEVELOPER_OPTIONS ->
                        Notif.attention(this, getString(R.string.notif_attention_title), getString(R.string.notif_attention_text))
                }
            } catch (t: Throwable) {
                Log.w("GSMGW", "autostart error", t)
                retry = true
            }
            jobFinished(params, retry)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = true
}
