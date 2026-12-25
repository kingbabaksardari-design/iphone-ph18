package app.gsmgw

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.random.Random

/**
 * Minimal SIP endpoint for one Groundwire client, over UDP.
 *  - iPhone places a call (INVITE to us)  -> [onInvite], we dial the SIM
 *  - the SIM rings                        -> [sendInviteToPhone] rings the iPhone
 *  - SMS both ways as SIP MESSAGE
 * Pure JVM code (no Android classes) so the call flows can be tested off-device.
 */
class SipServer(
    localIp: String,
    private val sipPort: Int,
    private val rtpPort: Int,
    private val log: (String) -> Unit
) {
    // the IP the iPhone currently reaches us at; recomputed on every inbound packet
    @Volatile private var localIp: String = localIp
    private var sock: DatagramSocket? = null
    @Volatile private var running = false

    // ---- callbacks to the engine ----
    /** only packets from these sources are processed (LAN guard) */
    var allow: (InetAddress) -> Boolean = { true }
    /** true while a call is in progress: further INVITEs are answered 486 Busy Here */
    var isBusy: () -> Boolean = { false }
    var onInvite: ((String) -> Unit)? = null
    var onBye: (() -> Unit)? = null
    var onPhoneAnswered: (() -> Unit)? = null
    var onPhoneEnded: (() -> Unit)? = null
    var onMessage: ((String, String) -> Unit)? = null
    var onRemoteRtp: ((String, Int) -> Unit)? = null
    var onDtmf: ((Char) -> Unit)? = null

    // ---- last registration ----
    @Volatile private var regAddr: InetAddress? = null
    @Volatile private var regPort = 0
    @Volatile private var regContact: String? = null
    @Volatile var registered = false; private set

    /** call placed BY the iPhone */
    private class InDialog(
        val callId: String, val cseq: Int, val localHdr: String, val remoteHdr: String,
        @Volatile var remoteUri: String, @Volatile var addr: InetAddress, @Volatile var port: Int,
        val ok: ByteArray
    ) { @Volatile var acked = false }
    @Volatile private var ib: InDialog? = null

    /** call placed TO the iPhone (the SIM is ringing) */
    private class OutDialog(val callId: String, val fromTag: String, val number: String, val branch: String) {
        val startedAt = System.currentTimeMillis()
        @Volatile var addr: InetAddress? = null
        @Volatile var port = 0
        @Volatile var inviteUri = ""
        @Volatile var toHdr = ""             // To header of the final response (carries the iPhone's tag)
        @Volatile var remoteUri: String? = null
        @Volatile var provisional = false
        @Volatile var answered = false
        @Volatile var cancelled = false
    }
    @Volatile private var ob: OutDialog? = null
    /** dialogs we ended, kept so that late responses still get their ACK / BYE */
    private val closing = ConcurrentHashMap<String, OutDialog>()
    /** requests waiting for any final response, by Call-ID|method */
    private val pendingReq = ConcurrentHashMap.newKeySet<String>()

    // ------------------------------------------------------------------ lifecycle

    fun start() {
        if (running) return
        sock = DatagramSocket(sipPort)
        running = true
        thread("sip") { loop() }
        log("SIP on udp/$sipPort")
    }

    fun stop() { running = false; sock?.close() }

    private fun thread(name: String, block: () -> Unit) { Thread(block, name).apply { isDaemon = true }.start() }

    private fun loop() {
        val buf = ByteArray(65535)
        while (running) {
            try {
                val p = DatagramPacket(buf, buf.size)
                sock!!.receive(p)
                if (p.length < 12) continue                       // CRLF keep-alives
                if (!allow(p.address)) { rejected(p.address); continue }
                handle(Msg.parse(buf, p.length) ?: continue, p.address, p.port)
            } catch (e: Exception) { if (running) log("sip err: $e") }
        }
    }

    private var lastRejected: InetAddress? = null
    private fun rejected(a: InetAddress) {
        if (a != lastRejected) { lastRejected = a; log("ignored SIP packet from outside the local network (${a.hostAddress})") }
    }

    // ------------------------------------------------------------------ parsing

    private class Msg(val lines: List<String>, val body: ByteArray) {
        val first: String get() = lines[0]
        fun header(full: String, compact: String? = null): String? = lines.drop(1).firstOrNull {
            it.startsWith("$full:", true) || (compact != null && it.startsWith("$compact:", true))
        }
        fun value(full: String, compact: String? = null): String? = header(full, compact)?.substringAfter(':')?.trim()
        val callId: String get() = value("Call-ID", "i") ?: ""
        val cseqNum: Int get() = value("CSeq")?.substringBefore(' ')?.toIntOrNull() ?: 0
        val cseqMethod: String get() = value("CSeq")?.substringAfter(' ')?.trim()?.uppercase() ?: ""

        companion object {
            fun parse(buf: ByteArray, len: Int): Msg? {
                var split = -1
                for (i in 0..len - 4) if (buf[i] == CR && buf[i + 1] == LF && buf[i + 2] == CR && buf[i + 3] == LF) { split = i; break }
                val headEnd = if (split >= 0) split else len
                val head = String(buf, 0, headEnd, Charsets.UTF_8).trimStart()
                if (head.isEmpty()) return null
                val lines = head.replace("\r\n ", " ").replace("\r\n\t", " ").split("\r\n")
                val body = if (split >= 0) buf.copyOfRange(split + 4, len) else ByteArray(0)
                return Msg(lines, body)
            }
            private const val CR: Byte = 13
            private const val LF: Byte = 10
        }
    }

    private fun sdpTarget(m: Msg, from: InetAddress) {
        var ip: String? = null; var port: Int? = null
        for (l in String(m.body, Charsets.UTF_8).lines()) {
            val t = l.trim()
            if (t.startsWith("c=IN IP4 ")) { if (ip == null || port != null) ip = t.removePrefix("c=IN IP4 ").substringBefore('/').trim() }
            else if (t.startsWith("m=audio ") && port == null) port = t.removePrefix("m=audio ").substringBefore(' ').toIntOrNull()
        }
        val p = port ?: return
        if (p == 0) return
        val addr = if (ip == null || ip == "0.0.0.0") from.hostAddress ?: return else ip
        onRemoteRtp?.invoke(addr, p)
    }

    private fun uriOf(headerValue: String?): String? {
        val c = headerValue?.trim() ?: return null
        if (c.isEmpty() || c == "*") return null
        return if (c.contains('<')) c.substringAfter('<').substringBefore('>').trim() else c.substringBefore(';').trim()
    }

    private fun reqUser(first: String): String {
        val uri = first.split(" ").getOrNull(1) ?: return ""
        val user = uri.substringAfter(':').substringBefore('@').substringBefore(';')
        return try { java.net.URLDecoder.decode(user.replace("+", "%2B"), "UTF-8") } catch (_: Exception) { user }
    }

    // ------------------------------------------------------------------ requests from the iPhone

    private fun handle(m: Msg, from: InetAddress, port: Int) {
        updateLocalIp(from)
        if (ob != null) log("<< ${m.first.take(70)}  [${from.hostAddress}:$port]")
        if (m.first.startsWith("SIP/2.0")) { handleResponse(m, from, port); return }
        when (m.first.substringBefore(' ').uppercase()) {
            "REGISTER" -> onRegister(m, from, port)
            "INVITE" -> onInviteRequest(m, from, port)
            "ACK" -> ib?.let { if (it.callId == m.callId) it.acked = true }
            "BYE" -> {
                when (m.callId) {
                    ib?.callId -> { ib = null; send(resp(m, "200 OK"), from, port); log("BYE from iPhone"); onBye?.invoke() }
                    ob?.callId -> { ob = null; send(resp(m, "200 OK"), from, port); log("BYE from iPhone"); onPhoneEnded?.invoke() }
                    else -> send(resp(m, "481 Call/Transaction Does Not Exist"), from, port)   // e.g. a repeated BYE
                }
            }
            "CANCEL" -> {
                send(resp(m, "200 OK"), from, port)
                ib?.let { if (it.callId == m.callId && !it.acked) { ib = null; log("CANCEL from iPhone"); onBye?.invoke() } }
            }
            "MESSAGE" -> onMessageRequest(m, from, port)
            "INFO" -> {
                send(resp(m, "200 OK"), from, port)
                Regex("Signal\\s*=\\s*([0-9A-Da-d*#])").find(String(m.body, Charsets.UTF_8))?.let { onDtmf?.invoke(it.groupValues[1][0].uppercaseChar()) }
            }
            else -> send(resp(m, "200 OK"), from, port)     // OPTIONS, SUBSCRIBE, NOTIFY, ...
        }
    }

    private fun onRegister(m: Msg, from: InetAddress, port: Int) {
        val contact = m.value("Contact", "m")
        val expires = Regex("expires=(\\d+)", RegexOption.IGNORE_CASE).find(contact ?: "")?.groupValues?.get(1)?.toIntOrNull()
            ?: m.value("Expires")?.toIntOrNull() ?: 3600
        send(resp(m, "200 OK", extra = listOfNotNull(m.header("Contact", "m"), "Expires: $expires")), from, port)
        // An un-REGISTER (often the old app socket going away) must not replace the live registration.
        // The last known address is kept: Groundwire's push listener may still be reachable there.
        if (expires == 0) { log("un-REGISTER from ${from.hostAddress}:$port"); return }
        val changed = regAddr != from || regPort != port
        regAddr = from; regPort = port; registered = true
        uriOf(contact)?.let { regContact = it }
        if (changed) log("REGISTER from ${from.hostAddress}:$port ✓ contact=$regContact")
        // Push wake: Groundwire re-registers with its full SIP stack after a lock-screen ring and
        // needs the pending INVITE again on this registration.
        ob?.let { d -> if (!d.answered) { log("re-delivering pending INVITE to new registration"); transmitInvite(d) } }
        flushOutbox()
    }

    private fun onInviteRequest(m: Msg, from: InetAddress, port: Int) {
        ib?.let { d ->
            if (d.callId == m.callId) {
                d.addr = from; d.port = port
                if (m.cseqNum <= d.cseq) { send(d.ok, from, port); return }      // retransmission: never dial twice
                sdpTarget(m, from)                                              // re-INVITE (hold / network change)
                send(resp(m, "200 OK", withSdp = true), from, port); return
            }
        }
        ob?.let { d ->
            if (d.callId == m.callId) { sdpTarget(m, from); send(resp(m, "200 OK", withSdp = true), from, port); return }
        }
        if (ib != null || ob != null || isBusy()) { log("second call from iPhone rejected (busy)"); send(resp(m, "486 Busy Here", tag = newTag()), from, port); return }

        val num = reqUser(m.first)
        val tag = newTag()
        log("INVITE (iPhone calls \"$num\")")
        send(resp(m, "100 Trying"), from, port)
        val ok = resp(m, "200 OK", tag = tag, withSdp = true)
        val d = InDialog(m.callId, m.cseqNum, "${m.value("To", "t")};tag=$tag", m.value("From", "f") ?: "",
            uriOf(m.value("Contact", "m")) ?: "sip:100@${from.hostAddress}:$port", from, port, ok)
        ib = d
        sdpTarget(m, from)
        send(ok, from, port)
        thread("sip-200-retx") {      // RFC 3261 13.3.1.4: repeat the 200 until the ACK arrives
            var t = 500L; val end = System.currentTimeMillis() + 32000
            while (ib === d && !d.acked && System.currentTimeMillis() < end) {
                Thread.sleep(t); t = minOf(t * 2, 4000L)
                if (ib === d && !d.acked) send(d.ok, d.addr, d.port)
            }
        }
        onInvite?.invoke(num)
    }

    private val seenMessages = object : LinkedHashMap<String, Boolean>() {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Boolean>?) = size > 200
    }

    private fun onMessageRequest(m: Msg, from: InetAddress, port: Int) {
        send(resp(m, "200 OK"), from, port)
        if (seenMessages.put("${m.callId}|${m.cseqNum}", true) != null) return      // retransmission: never send the SMS twice
        val type = (m.value("Content-Type", "c") ?: "text/plain").lowercase()
        var text = String(m.body, Charsets.UTF_8)
        when {
            type.startsWith("message/cpim") -> {       // headers, blank, MIME headers, blank, text
                text = text.replace("\r\n", "\n").split("\n\n", limit = 3).lastOrNull() ?: ""
            }
            !type.startsWith("text/plain") -> return   // "is typing" and other non-text notifications
        }
        if (text.isBlank()) return
        val num = reqUser(m.first)
        log("SIP MESSAGE from iPhone to \"$num\" (${text.length} chars) -> SMS")
        onMessage?.invoke(num, text)
    }

    // ------------------------------------------------------------------ responses from the iPhone

    private fun handleResponse(m: Msg, from: InetAddress, port: Int) {
        val code = m.first.split(" ").getOrNull(1)?.toIntOrNull() ?: return
        val cid = m.callId
        when (m.cseqMethod) {
            "MESSAGE" -> { onMessageResponse(code, cid); return }
            "INVITE" -> {}
            else -> { if (code >= 200) pendingReq.remove("$cid|${m.cseqMethod}"); return }
        }
        val d = ob?.takeIf { it.callId == cid } ?: closing[cid] ?: return
        val live = ob === d
        when {
            code < 200 -> { if (!d.provisional) log("iPhone ringing ($code)"); d.provisional = true }
            code < 300 -> {
                d.toHdr = m.value("To", "t") ?: ""
                d.remoteUri = uriOf(m.value("Contact", "m"))
                d.addr = from; d.port = port
                sendAck(d)
                if (!live) { if (d.cancelled && !d.answered) { d.answered = true; sendBye(d) }; return }   // answered just as we cancelled
                if (d.answered) return                                            // 200 OK retransmission
                d.answered = true
                sdpTarget(m, from)
                log("iPhone answered → bridging")
                onPhoneAnswered?.invoke()
            }
            else -> {
                sendNon2xxAck(d, m, from, port)
                if (!live || d.answered) return
                when (code) {
                    486, 600, 603, 403 -> { log("iPhone declined ($code)"); ob = null; onPhoneEnded?.invoke() }
                    else -> log("iPhone replied $code — SIM keeps ringing, waiting for the iPhone")
                }
            }
        }
    }

    // ------------------------------------------------------------------ calls to the iPhone

    /** ring the iPhone for an incoming GSM call (delivered as soon as it registers if it is offline) */
    fun sendInviteToPhone(number: String) {
        val d = OutDialog("${newTag()}@$localIp", newTag(), number.ifBlank { "Unknown" }, newBranch())
        ob = d
        if (regAddr == null) { log("iPhone not registered yet — it will ring when it registers"); return }
        transmitInvite(d)
        log("ringing iPhone (INVITE to ${regAddr?.hostAddress}:$regPort, caller=${d.number})")
        thread("sip-invite-retx") {      // RFC 3261 Timer A/B
            var t = 500L
            while (ob === d && !d.answered && System.currentTimeMillis() - d.startedAt < 32000) {
                Thread.sleep(t)
                if (ob !== d || d.answered || d.provisional) break
                transmitInvite(d); t = minOf(t * 2, 4000L)
            }
        }
    }

    /** same Call-ID/branch/CSeq = same transaction, always to the CURRENT registration */
    private fun transmitInvite(d: OutDialog) {
        val a = regAddr ?: return; val p = regPort
        updateLocalIp(a)
        d.addr = a; d.port = p; d.inviteUri = reqUri(a, p)
        val m = request("INVITE", d.inviteUri, d.branch, fromHdr(d), "<sip:100@${a.hostAddress}>", d.callId, 1)
        m.append("Contact: <sip:gsmgw@$localIp:$sipPort>\r\nAllow: INVITE, ACK, CANCEL, BYE, OPTIONS, MESSAGE, INFO\r\n")
        send(finish(m, "application/sdp", sdp().toByteArray()), a, p)
    }

    private fun sendAck(d: OutDialog) {
        val a = d.addr ?: return
        send(finish(request("ACK", d.remoteUri ?: d.inviteUri, newBranch(), fromHdr(d), d.toHdr, d.callId, 1)), a, d.port)
    }

    /** ACK for a 3xx-6xx belongs to the INVITE transaction: same branch, To as received */
    private fun sendNon2xxAck(d: OutDialog, m: Msg, from: InetAddress, port: Int) {
        send(finish(request("ACK", d.inviteUri, d.branch, fromHdr(d), m.value("To", "t") ?: "", d.callId, 1)), from, port)
    }

    private fun sendBye(d: OutDialog) {
        val a = d.addr ?: return
        reliably(d.callId, "BYE", finish(request("BYE", d.remoteUri ?: d.inviteUri, newBranch(), fromHdr(d), d.toHdr, d.callId, 2)), a, d.port)
    }

    /** end whichever call leg to/from the iPhone is up: BYE when connected, CANCEL while still ringing */
    fun hangupPhone() {
        ib?.let { d ->
            ib = null
            reliably(d.callId, "BYE", finish(request("BYE", d.remoteUri, newBranch(), d.localHdr, d.remoteHdr, d.callId, 1)), d.addr, d.port)
            log("sent BYE to iPhone")
        }
        ob?.let { d ->
            ob = null
            closing[d.callId] = d
            thread("sip-linger") { Thread.sleep(40000); closing.remove(d.callId) }
            if (d.answered) { sendBye(d); log("sent BYE to iPhone") }
            else {
                d.cancelled = true
                val a = d.addr ?: return
                reliably(d.callId, "CANCEL", finish(request("CANCEL", d.inviteUri, d.branch, fromHdr(d), "<sip:100@${a.hostAddress}>", d.callId, 1)), a, d.port)
                log("stopped ringing the iPhone (CANCEL)")
            }
        }
    }

    /** send a non-INVITE request and repeat it (Timer E) until any final response */
    private fun reliably(callId: String, method: String, data: ByteArray, a: InetAddress, p: Int) {
        val key = "$callId|$method"
        pendingReq.add(key)
        send(data, a, p)
        thread("sip-$method") {
            var t = 500L; val end = System.currentTimeMillis() + 16000
            while (running && System.currentTimeMillis() < end) {
                Thread.sleep(t); t = minOf(t * 2, 4000L)
                if (!pendingReq.contains(key)) break
                send(data, a, p)
            }
            pendingReq.remove(key)
        }
    }

    // ------------------------------------------------------------------ SMS -> iPhone

    private class OutMsg(val from: String, val body: String) {
        val queuedAt = System.currentTimeMillis()
        @Volatile var callId = ""
        @Volatile var done = false
        @Volatile var failed = false
    }
    private val outbox = ConcurrentLinkedQueue<OutMsg>()
    private val inflight = ConcurrentHashMap<String, OutMsg>()

    /** deliver an incoming SMS as SIP MESSAGE: retransmitted, confirmed, queued while the iPhone is offline */
    fun sendMessageToPhone(from: String, body: String) {
        val m = OutMsg(from, body)
        if (regAddr == null) { outbox.add(m); log("iPhone not registered — SMS from $from queued (${outbox.size} waiting)"); return }
        deliver(m)
    }

    private fun deliver(m: OutMsg) {
        m.callId = "${newTag()}@$localIp"; m.done = false; m.failed = false
        inflight[m.callId] = m
        val tag = newTag(); val branch = newBranch()
        thread("sip-msg") {
            var t = 500L; var n = 0
            val end = System.currentTimeMillis() + 32000
            while (running && !m.done && !m.failed && System.currentTimeMillis() < end) {
                val a = regAddr ?: break; val p = regPort
                updateLocalIp(a)
                val req = request("MESSAGE", reqUri(a, p), branch, "${display(m.from)} <sip:${userPart(m.from)}@$localIp>;tag=$tag",
                    "<sip:100@${a.hostAddress}>", m.callId, 1)
                send(finish(req, "text/plain;charset=UTF-8", m.body.toByteArray(Charsets.UTF_8)), a, p); n++
                Thread.sleep(t); t = minOf(t * 2, 4000L)
            }
            inflight.remove(m.callId)
            if (!m.done && !m.failed) {
                outbox.add(m)
                log("SMS from ${m.from} NOT confirmed by iPhone after $n tries — kept, will retry on next REGISTER")
            }
        }
    }

    private fun flushOutbox() {
        val now = System.currentTimeMillis()
        val list = ArrayList<OutMsg>()
        while (true) { val m = outbox.poll() ?: break; if (now - m.queuedAt < 24 * 3600_000L) list.add(m) }
        if (list.isEmpty()) return
        log("iPhone registered — delivering ${list.size} queued SMS")
        list.forEach { deliver(it) }
    }

    private fun onMessageResponse(code: Int, cid: String) {
        val m = inflight[cid] ?: return
        when {
            code < 200 -> {}
            code < 300 -> if (!m.done) { m.done = true; log("SMS from ${m.from} delivered to iPhone ✓ ($code)") }
            else -> { m.failed = true; log("iPhone rejected SMS from ${m.from} ($code)") }
        }
    }

    // ------------------------------------------------------------------ building

    private fun newTag() = Random.nextLong().toULong().toString(16)
    private fun newBranch() = "z9hG4bK${newTag()}"
    private fun reqUri(a: InetAddress, p: Int): String = regContact ?: "sip:100@${a.hostAddress}:$p"
    private fun fromHdr(d: OutDialog) = "${display(d.number)} <sip:${userPart(d.number)}@$localIp>;tag=${d.fromTag}"
    private fun display(s: String) = "\"" + s.filter { it != '"' && it != '\\' && it >= ' ' } + "\""

    /** SMS senders can be names ("My Bank"): make them legal in a SIP URI */
    private fun userPart(s: String): String {
        val out = StringBuilder()
        for (b in s.trim().toByteArray(Charsets.UTF_8)) {
            val c = (b.toInt() and 0xFF).toChar()
            if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "+*-._") out.append(c)
            else out.append('%').append("%02X".format(b.toInt() and 0xFF))
        }
        return out.toString().ifEmpty { "unknown" }
    }

    private fun request(method: String, uri: String, branch: String, from: String, to: String, callId: String, cseq: Int) =
        StringBuilder("$method $uri SIP/2.0\r\n")
            .append("Via: SIP/2.0/UDP $localIp:$sipPort;branch=$branch;rport\r\nMax-Forwards: 70\r\n")
            .append("From: $from\r\nTo: $to\r\nCall-ID: $callId\r\nCSeq: $cseq $method\r\n")

    private fun finish(head: StringBuilder, type: String? = null, body: ByteArray = ByteArray(0)): ByteArray {
        if (type != null) head.append("Content-Type: $type\r\n")
        head.append("Content-Length: ${body.size}\r\n\r\n")
        return head.toString().toByteArray(Charsets.UTF_8) + body
    }

    private fun resp(req: Msg, status: String, tag: String? = null, withSdp: Boolean = false, extra: List<String> = emptyList()): ByteArray {
        val sb = StringBuilder("SIP/2.0 $status\r\n")
        req.lines.drop(1).filter { it.startsWith("Via:", true) || it.startsWith("v:", true) }.forEach { sb.append(it).append("\r\n") }
        var to = req.header("To", "t") ?: "To: <sip:gw>"
        if (tag != null && !to.contains("tag=")) to = "$to;tag=$tag"
        sb.append(req.header("From", "f") ?: "From: <sip:unknown>").append("\r\n").append(to).append("\r\n")
        sb.append("Call-ID: ${req.callId}\r\n").append(req.header("CSeq") ?: "CSeq: 1").append("\r\n")
        extra.forEach { sb.append(it).append("\r\n") }
        if (!withSdp) return finish(sb)
        sb.append("Contact: <sip:gsmgw@$localIp:$sipPort>\r\n")
        return finish(sb, "application/sdp", sdp().toByteArray())
    }

    private fun sdp(): String {
        val sid = Random.nextInt(100000, 999999)
        return "v=0\r\no=- $sid $sid IN IP4 $localIp\r\ns=gsmgw\r\nc=IN IP4 $localIp\r\nt=0 0\r\n" +
            "m=audio $rtpPort RTP/AVP 0 101\r\na=rtpmap:0 PCMU/8000\r\n" +
            "a=rtpmap:101 telephone-event/8000\r\na=fmtp:101 0-16\r\na=ptime:20\r\na=sendrecv\r\n"
    }

    private fun send(data: ByteArray, to: InetAddress, port: Int) {
        try { sock?.send(DatagramPacket(data, data.size, to, port)) } catch (e: Exception) { if (running) log("send err: ${e.message}") }
    }

    /** our own address as seen from [remote]'s network (follows hotspot / Wi-Fi switches) */
    private fun updateLocalIp(remote: InetAddress) {
        val ip = try { DatagramSocket().use { s -> s.connect(remote, 9); s.localAddress.hostAddress } } catch (_: Throwable) { null } ?: return
        if (ip != "0.0.0.0" && ip != localIp) { localIp = ip; log("local IP is now $ip (for ${remote.hostAddress})") }
    }
}
