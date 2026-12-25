package app.gsmgw

import android.app.Application
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Process
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * The Android context the engine works with, attributed to com.android.shell so that audio capture is
 * not silenced as "unauthorised background app".
 *
 * [prepare] must run on the main thread, after Looper.prepareMainLooper(): ActivityThread owns a Handler,
 * and creating it on a thread without a Looper fails. (Shizuku used to do this step for us.)
 */
object ShellCtx {
    const val SHELL_PKG = "com.android.shell"

    @Volatile private var ready: Context? = null
    @Volatile private var error = "not prepared"

    class Ctx(b: Context) : ContextWrapper(b) {
        override fun getAttributionSource(): AttributionSource =
            AttributionSource.Builder(Process.myUid()).setPackageName(SHELL_PKG).build()
        override fun getOpPackageName() = SHELL_PKG
        override fun getPackageName() = SHELL_PKG
        override fun getApplicationContext(): Context = this
        override fun getApplicationInfo(): ApplicationInfo {
            val ai = ApplicationInfo(super.getApplicationInfo()); ai.targetSdkVersion = Build.VERSION.SDK_INT; return ai
        }
    }

    fun get(): Context = ready ?: throw IllegalStateException("no Android context: $error")

    fun prepare(appPackage: String, log: (String) -> Unit) {
        if (ready != null) return
        try { HiddenApiBypass.addHiddenApiExemptions("") } catch (_: Throwable) {}
        val errors = StringBuilder()
        for ((name, build) in listOf<Pair<String, () -> Context>>("system" to { systemMain(appPackage) }, "bare" to { bareThread() })) {
            try {
                val c = Ctx(build())
                checkNotNull(c.getSystemService(Context.AUDIO_SERVICE)) { "no audio service" }
                ready = c
                log("Android context ready ($name)")
                return
            } catch (t: Throwable) {
                val r = rootCause(t)
                errors.append("$name: $r at ${r.stackTrace.take(3).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }}; ")
            }
        }
        error = errors.toString()
        log("!!! Android context failed: $error")
    }

    fun rootCause(t: Throwable): Throwable { var c = t; while (true) { val n = c.cause; if (n == null || n === c) return c; c = n } }

    /** exactly what Shizuku's UserService does: ActivityThread.systemMain() + a context of our own package */
    private fun systemMain(pkg: String): Context {
        val at = Class.forName("android.app.ActivityThread")
        val thread = at.getDeclaredMethod("systemMain").apply { isAccessible = true }.invoke(null)
        val system = at.getDeclaredMethod("getSystemContext").apply { isAccessible = true }.invoke(thread) as Context
        return try { system.createPackageContext(pkg, Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY) } catch (_: Throwable) { system }
    }

    /** fallback, as scrcpy does it; the order matters (Samsung needs the ConfigurationController first) */
    private fun bareThread(): Context {
        val at = Class.forName("android.app.ActivityThread")
        fun field(name: String) = at.getDeclaredField(name).apply { isAccessible = true }
        val thread = at.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        field("sCurrentActivityThread").set(null, thread)
        try { field("mSystemThread").setBoolean(thread, true) } catch (_: Throwable) {}
        try {
            val cc = Class.forName("android.app.ConfigurationController")
            val owner = Class.forName("android.app.ActivityThreadInternal")
            field("mConfigurationController").set(thread, cc.getDeclaredConstructor(owner).apply { isAccessible = true }.newInstance(thread))
        } catch (_: Throwable) {}
        try {
            val abd = Class.forName("android.app.ActivityThread\$AppBindData")
            val data = abd.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            abd.getDeclaredField("appInfo").apply { isAccessible = true }.set(data, ApplicationInfo().apply { packageName = SHELL_PKG; uid = Process.myUid() })
            field("mBoundApplication").set(thread, data)
        } catch (_: Throwable) {}
        val system = at.getDeclaredMethod("getSystemContext").apply { isAccessible = true }.invoke(thread) as Context
        try {
            val app = Application()
            ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java).apply { isAccessible = true }.invoke(app, Ctx(system))
            field("mInitialApplication").set(thread, app)
        } catch (_: Throwable) {}
        return system
    }
}
