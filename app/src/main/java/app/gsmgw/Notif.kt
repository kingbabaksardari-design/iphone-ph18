package app.gsmgw

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

object Notif {
    const val CH_SETUP = "gsmgw_setup"
    const val ID_PAIRING = 42
    const val ID_ATTENTION = 43

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CH_SETUP) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CH_SETUP, ctx.getString(R.string.pair_channel), NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(null, null)
                }
            )
        }
    }

    fun openAppIntent(ctx: Context): PendingIntent =
        PendingIntent.getActivity(ctx, 0,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    /** a one-off message that needs the user (e.g. "pairing required" after reboot) */
    fun attention(ctx: Context, title: String, text: String) {
        ensureChannels(ctx)
        val n = Notification.Builder(ctx, CH_SETUP)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(openAppIntent(ctx))
            .setAutoCancel(true)
            .build()
        try { ctx.getSystemService(NotificationManager::class.java)?.notify(ID_ATTENTION, n) } catch (_: Throwable) {}
    }
}
