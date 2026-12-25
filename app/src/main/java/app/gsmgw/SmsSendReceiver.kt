package app.gsmgw

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.SmsManager
import android.util.Base64
import android.util.Log
import app.gsmgw.ctl.Ctl

/**
 * Sends one SMS on behalf of the engine. Exported because the engine runs as the shell user;
 * every request must carry the per-install secret token.
 */
class SmsSendReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION = "app.gsmgw.SEND_SMS"
        const val EXTRA_TOKEN = "t"
        const val EXTRA_TO = "to"
        const val EXTRA_BODY = "body"
        const val RESULT_SENT = 7
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION || !Ctl.tokenEquals(Prefs.token(context), intent.getStringExtra(EXTRA_TOKEN))) return
        val error = try {
            val to = decode(intent, EXTRA_TO); val body = decode(intent, EXTRA_BODY)
            val sm = context.getSystemService(SmsManager::class.java)
            val parts = sm.divideMessage(body)
            if (parts.size > 1) sm.sendMultipartTextMessage(to, null, parts, null, null)
            else sm.sendTextMessage(to, null, body, null, null)
            null
        } catch (t: Throwable) { Log.w("GSMGW", "SMS send failed", t); t.message ?: t.toString() }
        if (isOrderedBroadcast) setResult(if (error == null) RESULT_SENT else Activity.RESULT_CANCELED, error, null)
    }

    private fun decode(i: Intent, key: String) =
        String(Base64.decode(i.getStringExtra(key).orEmpty(), Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
}
