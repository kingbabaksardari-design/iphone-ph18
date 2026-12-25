package app.gsmgw

import android.content.Context
import java.security.SecureRandom

object Prefs {
    private fun sp(c: Context) = c.applicationContext.getSharedPreferences("gsmgw", Context.MODE_PRIVATE)

    /** per-install secret shared with the engine daemon; authenticates the control channel */
    @Synchronized
    fun token(c: Context): String {
        val s = sp(c)
        s.getString("token", null)?.let { return it }
        val b = ByteArray(24).also { SecureRandom().nextBytes(it) }
        val t = b.joinToString("") { "%02x".format(it) }
        s.edit().putString("token", t).commit()
        return t
    }

    /** this app has completed Wireless-debugging pairing at least once */
    fun paired(c: Context) = sp(c).getBoolean("paired", false)
    fun setPaired(c: Context, v: Boolean) { sp(c).edit().putBoolean("paired", v).apply() }

    /** user wants the gateway running (START pressed, not STOPped) — drives auto-start after reboot */
    fun enabled(c: Context) = sp(c).getBoolean("enabled", false)
    fun setEnabled(c: Context, v: Boolean) { sp(c).edit().putBoolean("enabled", v).apply() }
}
