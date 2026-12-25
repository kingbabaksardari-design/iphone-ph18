package app.gsmgw

import app.gsmgw.ctl.Ctl

/**
 * Starts the engine daemon from a shell-uid shell and proves that it is up.
 * [sh] runs one shell command and returns its output, [isUp] asks the control port.
 * Has no Android dependency, so the whole launch sequence can be tested off-device.
 */
class EngineLauncher(
    private val sh: (String) -> String,
    private val isUp: () -> Boolean,
    private val log: (String) -> Unit,
    private val appProcess: String = "/system/bin/app_process",
    private val dir: String = "/data/local/tmp",
    private val upSeconds: Int = 15,
    private val settleMs: Long = 3000
) {
    private val logFile = "$dir/gsmgw_engine.log"

    /** @return null when the engine is running, otherwise a full diagnostic report */
    fun launch(apk: String, token: String, version: Int): String? {
        val report = StringBuilder()

        // 1) Can this phone run our code as the shell user at all? Output comes straight back over ADB.
        val check = sh("CLASSPATH=$apk $appProcess /system/bin ${Ctl.MAIN_CLASS} --check 2>&1; echo \"rc=\$?\"").trim()
        if (check.contains(CHECK_OK)) log("engine self-test passed")
        else { log("engine self-test failed: ${check.take(300)}"); report.append("--- self-test ---\n$check\n") }

        // 2) Start it detached, falling back from the cleanest method to the simplest one.
        for (method in listOf("setsid", "nohup", "")) {
            if (method.isNotEmpty() && sh("command -v $method").isBlank()) continue
            val name = method.ifEmpty { "plain" }
            log("starting engine ($name)…")
            // unique per attempt: the wrapper of an engine we are replacing also reports its exit
            val id = java.lang.Long.toString(System.nanoTime(), 36)
            val started = System.currentTimeMillis()
            val output = sh(startCommand(apk, token, version, method, id)).trim()   // returns once it is up or has exited
            val took = System.currentTimeMillis() - started
            if (staysUp()) { log("engine running ✓"); return null }
            val exited = output.contains("$EXIT_MARK-$id")
            val ready = output.contains(READY_MARK)
            report.append("--- start ($name): " + when {
                exited -> "engine exited"
                ready -> "engine came up but was stopped when the shell closed"
                else -> "no answer"
            } + ", ${took} ms ---\n").append(output.ifEmpty { "(no output)" }).append('\n')
        }

        // 3) everything needed to find the reason
        for ((title, cmd) in listOf(
            "process" to "ps -A -o PID,USER,NAME 2>/dev/null | grep -i gsmgw || echo none",
            "apk" to "ls -lL $apk 2>&1",
            "id" to "id 2>&1; getenforce 2>&1; getprop ro.build.version.release; getprop ro.build.version.oneui",
            "logcat" to "logcat -d -v brief -t 800 2>&1 | grep -iE 'gsmgw|ShellMain|AndroidRuntime|app_process|avc: +denied.*shell|DEFEX' | tail -n 40"
        )) report.append("--- $title ---\n").append(sh(cmd).trim().ifEmpty { "(empty)" }).append('\n')
        return report.toString()
    }

    /** the shell that started it is gone now: the engine must answer, and still answer a moment later */
    private fun staysUp(): Boolean {
        val end = System.currentTimeMillis() + settleMs
        while (!isUp()) { if (System.currentTimeMillis() > end) return false; Thread.sleep(200) }
        Thread.sleep(1500)
        return isUp()
    }

    /**
     * adbd kills what is left of a command's process group when its shell exits, so this shell stays in the
     * foreground until the engine has reported that it is up, by which time it runs in a session of its own.
     * A small wrapper shell around the engine records its exit code. Prints the engine log.
     */
    fun startCommand(apk: String, token: String, version: Int, method: String, id: String): String {
        val inner = "echo detached; " +
            "CLASSPATH=$apk $appProcess /system/bin --nice-name=${Ctl.NICE_NAME} ${Ctl.MAIN_CLASS} $token $version 2>&1; " +
            "echo \"$EXIT_MARK-$id rc=\$?\""
        return "umask 077; trap '' HUP; rm -f $logFile; echo \"start \$(date)\" >$logFile; " +
            "$method sh -c '$inner' </dev/null >>$logFile 2>&1 & " +
            "i=0; while [ \$i -lt ${upSeconds * 4} ]; do " +
            "grep -q -e '$READY_MARK' -e '$EXIT_MARK-$id' $logFile && break; sleep 0.25; i=\$((i+1)); done; cat $logFile"
    }

    companion object {
        const val CHECK_OK = "GSMGW-CHECK-OK"
        const val READY_MARK = "GSMGW-ENGINE-UP"
        private const val EXIT_MARK = "engine-exit"
    }
}
