package app.gsmgw

/** Places / answers / ends GSM calls and reads call state, from the shell-uid engine daemon. */
object CallControl {

    fun dial(number: String, log: (String) -> Unit) {
        val n = number.filter { it in '0'..'9' || it == '+' || it == '*' || it == '#' }
        if (n.isEmpty()) { log("nothing to dial in \"$number\""); return }
        try {
            val p = ProcessBuilder("am", "start", "-a", "android.intent.action.CALL", "-d", "tel:" + n.replace("#", "%23"))
                .redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText().trim(); p.waitFor()
            log("dial $n -> ${if (out.isEmpty()) "(ok)" else out}")
        } catch (t: Throwable) { log("dial err: $t") }
    }

    fun answer(log: (String) -> Unit) {
        var ok = false
        try {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "phone")
            val stub = Class.forName("com.android.internal.telephony.ITelephony\$Stub")
            val tel = stub.getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
            tel.javaClass.getMethod("answerRingingCall").invoke(tel)
            ok = true; log("answered via ITelephony.answerRingingCall()")
        } catch (t: Throwable) { log("answerRingingCall failed: ${t.message}") }
        if (!ok) {
            try { ProcessBuilder("sh", "-c", "input keyevent 5").start().waitFor(); log("answered via KEYCODE_CALL") }
            catch (t: Throwable) { log("answer fallback err: $t") }
        }
    }

    fun hangup(log: (String) -> Unit) {
        var ok = false
        try {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "phone")
            val stub = Class.forName("com.android.internal.telephony.ITelephony\$Stub")
            val tel = stub.getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
            tel.javaClass.getMethod("endCall").invoke(tel)
            ok = true; log("hangup via ITelephony.endCall()")
        } catch (t: Throwable) { log("endCall failed: ${t.message}") }
        if (!ok) {
            try { ProcessBuilder("sh", "-c", "input keyevent 6").start().waitFor(); log("hangup via KEYCODE_ENDCALL") }
            catch (t: Throwable) { log("hangup fallback err: $t") }
        }
    }

    /** returns (callState, incomingNumber). state: 0=IDLE 1=RINGING 2=OFFHOOK, -1=error */
    fun callState(): Pair<Int, String> = try {
        val p = ProcessBuilder("sh", "-c", "dumpsys telephony.registry").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText(); p.waitFor()
        var state = 0
        Regex("mCallState=(\\d+)").findAll(out).forEach { val s = it.groupValues[1].toIntOrNull() ?: 0; if (s > state) state = s }
        val num = Regex("mCallIncomingNumber=(\\S*)").find(out)?.groupValues?.get(1) ?: ""
        Pair(state, num)
    } catch (t: Throwable) { Pair(-1, "") }
}
