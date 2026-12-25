package app.gsmgw

/**
 * Reads incoming SMS inside the shell-uid engine through the `content` shell command (it runs with
 * the shell's own package, so the provider accepts it). Sending is done by the app process.
 */
class SmsBridge(private val log: (String) -> Unit) {

    data class Sms(val id: Long, val from: String, val body: String)

    companion object {
        private val ROW = Regex("^Row: \\d+ _id=(\\d+), address=(.*?), body=(.*)$", setOf(RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL))

        /** `content query` prints one "Row: n ..." per SMS, but a body may itself span several lines */
        fun parseRows(out: String): List<Sms> =
            out.split(Regex("(?m)(?=^Row: \\d+ _id=\\d+, address=)")).mapNotNull { row ->
                val m = ROW.find(row.trimEnd('\n', '\r')) ?: return@mapNotNull null
                Sms(m.groupValues[1].toLong(), m.groupValues[2].trim().ifEmpty { "unknown" }, m.groupValues[3])
            }
    }

    @Volatile private var lastId = 0L
    @Volatile private var running = false

    fun prepare() {
        grant()
        lastId = maxId()
        log("SmsBridge ready (baseline id=$lastId)")
    }

    private fun grant() {
        for (p in listOf("RECEIVE_SMS", "READ_SMS", "SEND_SMS")) {
            try { ProcessBuilder("sh", "-c", "appops set ${ShellCtx.SHELL_PKG} $p allow").start().waitFor() } catch (_: Throwable) {}
            try { ProcessBuilder("sh", "-c", "pm grant ${ShellCtx.SHELL_PKG} android.permission.$p").start().waitFor() } catch (_: Throwable) {}
        }
    }

    private fun sh(cmd: String): String = try {
        val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText(); p.waitFor(); out
    } catch (t: Throwable) { log("sh err: $t"); "" }

    private fun maxId(): Long {
        val out = sh("content query --uri content://sms/inbox --projection _id --sort \"_id DESC\"")
        return Regex("_id=(\\d+)").find(out)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
    }

    fun startPolling(onIncoming: (String, String) -> Unit) {
        running = true
        Thread({
            while (running) {
                try {
                    // body is the last projected column, so everything after "body=" is the message
                    val out = sh("content query --uri content://sms/inbox --projection _id:address:body --where \"_id>$lastId\" --sort \"_id ASC\"")
                    for (sms in parseRows(out)) {
                        if (sms.id > lastId) lastId = sms.id
                        log("SMS in from ${sms.from} (${sms.body.length} chars) -> iPhone")
                        onIncoming(sms.from, sms.body)
                    }
                } catch (t: Throwable) { log("sms poll err: ${t.message}") }
                Thread.sleep(3000)
            }
        }, "sms-poll").start()
    }

    fun stop() { running = false }
}
