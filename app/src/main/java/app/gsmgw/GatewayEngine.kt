package app.gsmgw

import android.util.Log

/**
 * The whole gateway, inside the shell-uid daemon (started over our own in-app ADB, see ShellMain):
 * SIP (UAS + UAC) + RTP bridge + GSM audio engine + call control.
 *  - iPhone calls out  -> we dial the SIM
 *  - SIM rings in       -> we ring the iPhone, answer the SIM when iPhone picks up
 */
class GatewayEngine {

    /** where log lines go (the control server) */
    @Volatile var logSink: ((String) -> Unit)? = null
    /** ask the app process to send an SMS; returns false if it could not be handed over */
    @Volatile var smsSender: ((String, String) -> Boolean)? = null
    private var sip: SipServer? = null
    private var rtp: RtpBridge? = null
    private var audio: AudioEngine? = null
    private var sms: SmsBridge? = null
    @Volatile private var inCall = false
    @Volatile private var ringingOut = false   // we are ringing the iPhone for an incoming GSM call
    @Volatile private var callSeq = 0            // identifies the current call for its worker threads
    @Volatile private var alive = false
    @Volatile private var generation = 0       // a STOP+START bumps it so old poller threads exit

    private fun log(s: String) { Log.i("GSMGW", s); try { logSink?.invoke(s) } catch (_: Throwable) {} }

    fun isRunning(): Boolean = alive

    private fun <T> step(name: String, block: () -> T): T? = try { block() } catch (t: Throwable) {
        val r = ShellCtx.rootCause(t)
        log("!!! $name FAILED: $r"); null
    }

    @Synchronized
    fun start(localIp: String, sipPort: Int, rtpPort: Int) {
        if (alive) { log("gateway already running"); return }
        log("=== gateway start === uid=${android.os.Process.myUid()} pid=${android.os.Process.myPid()} ip=$localIp")

        // 1) network FIRST — calls depend on it. Retry bind in case the old process is still dying.
        val r = RtpBridge(rtpPort) { log(it) }
        val s = SipServer(localIp, sipPort, rtpPort) { log(it) }
        // nothing is processed until every handler below is in place; then only peers on the local network
        s.allow = { alive && NetUtil.isLocalPeer(it) }; r.allow = NetUtil::isLocalPeer
        var bound = false
        for (i in 1..5) {
            try { r.start(); s.start(); bound = true; break }
            catch (t: Throwable) { log("bind attempt $i failed: ${t.message}"); try { r.stop(); s.stop() } catch (_: Throwable) {}; Thread.sleep(700) }
        }
        if (!bound) { log("!!! could not open ports $sipPort/$rtpPort — restart the phone"); return }
        rtp = r; sip = s

        // 2) audio (same path as the version you confirmed)
        val a = step("audio") { AudioEngine { log(it) }.also { it.prepare() } }
        if (a == null) {   // release the ports so a later START can retry cleanly
            try { s.stop() } catch (_: Throwable) {}; try { r.stop() } catch (_: Throwable) {}
            sip = null; rtp = null
            log("!!! gateway NOT started (audio unavailable)")
            return
        }
        audio = a
        val key: (Char) -> Unit = { k -> log("keypad $k"); Dtmf.frames(k).forEach { a.injectFrame(it, it.size) } }
        r.onDtmf = key; s.onDtmf = key                          // phone menus: play the tone into the call
        r.onRemotePcm = { pcm, n -> a.injectFrame(pcm, n) }     // iPhone -> GSM uplink
        s.onRemoteRtp = { ip, port -> r.setRemote(ip, port) }   // learn iPhone RTP addr from SDP
        s.isBusy = { inCall || ringingOut }
        s.onInvite = { num -> onOutgoing(num) }                  // iPhone -> SIM (outbound)
        s.onBye = { endCall("iPhone hung up") }
        s.onPhoneAnswered = { onIncomingAnswered() }             // iPhone picked up the incoming GSM call
        s.onPhoneEnded = { endCall("iPhone declined or hung up") }
        alive = true
        startIncomingPoller()
        log("=== gateway ready === register Groundwire to $localIp:$sipPort (UDP)")

        // 3) SMS last and isolated — a problem here can never stop calls
        step("sms") {
            val sm = SmsBridge { log(it) }.also { it.prepare() }
            sms = sm
            s.onMessage = { to, body ->
                // SMS must be sent by the app process (its uid/package pass the SMS permission checks)
                Thread({
                    val ok = try { smsSender?.invoke(to, body) ?: false } catch (_: Throwable) { false }
                    log(if (ok) "SMS to $to sent ✓" else "!!! SMS to $to was NOT sent")
                }, "sms-send").start()
            }
            sm.startPolling { from, body -> s.sendMessageToPhone(from, body) }
        }
    }

    // ---------- outbound: iPhone dials a number ----------
    private fun onOutgoing(number: String) {
        val call = synchronized(this) {
            if (inCall || ringingOut) return
            inCall = true; ++callSeq
        }
        Thread({
            CallControl.dial(number) { log(it) }
            if (!waitActive(call, 30000)) return@Thread
            log("GSM active — bridging")
            startBridge(call)
        }, "gsm-dial").start()
    }

    /** wait until the GSM call is up; gives up (and cleans up) if the call was ended meanwhile */
    private fun waitActive(call: Int, timeoutMs: Long): Boolean {
        val a = audio ?: return false
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && isCurrent(call) && a.mode() != 2) Thread.sleep(100)
        if (!isCurrent(call)) {
            // iPhone hung up while we were still dialling: the SIM call may only start seconds from now
            val end = System.currentTimeMillis() + 10000
            while (System.currentTimeMillis() < end && !inCall && !ringingOut && callSeq == call) {
                if (a.mode() == 2) { log("call was cancelled while dialling — hanging up"); CallControl.hangup { log(it) }; break }
                Thread.sleep(200)
            }
            return false
        }
        if (a.mode() == 2) return true
        endCall("the GSM call did not connect")
        return false
    }

    private fun isCurrent(call: Int) = inCall && call == callSeq

    // ---------- incoming: SIM rings -> ring iPhone ----------
    private fun startIncomingPoller() {
        val gen = ++generation
        Thread({
            while (alive && gen == generation) {
                try {
                    if (!inCall) {
                        val (state, num) = CallControl.callState()
                        synchronized(this) {
                            when {
                                inCall -> {}                                   // changed while we were reading the state
                                state == 1 && !ringingOut -> {
                                    ringingOut = true
                                    log("incoming GSM call (number=${num.ifBlank { "unknown" }}) — ringing iPhone")
                                    sip?.sendInviteToPhone(num)
                                }
                                ringingOut && (state == 0 || state == 2) -> {
                                    log(if (state == 0) "caller hung up before the iPhone answered" else "call was answered on the Android phone")
                                    ringingOut = false
                                    sip?.hangupPhone()
                                }
                            }
                        }
                    }
                } catch (t: Throwable) { log("incoming poll err: $t") }
                Thread.sleep(600)
            }
        }, "incoming-poll").start()
    }

    private fun onIncomingAnswered() {
        val call = synchronized(this) {
            if (inCall) return
            inCall = true; ringingOut = false; ++callSeq
        }
        Thread({
            CallControl.answer { log(it) }
            if (!waitActive(call, 10000)) return@Thread
            log("incoming GSM answered — bridging")
            startBridge(call)
        }, "gsm-answer").start()
    }

    // ---------- shared audio bridge ----------
    private fun startBridge(call: Int) {
        val a = audio ?: return
        synchronized(this) {
            if (!isCurrent(call)) return
            try {
                a.startInject()
                a.micMute(true)
                a.startCapture { pcm, n -> rtp?.sendPcm(pcm, n) }   // GSM downlink -> iPhone
            } catch (t: Throwable) { log("!!! audio bridge failed: $t") }
        }
        Thread({
            var idle = 0
            while (isCurrent(call)) {
                idle = if (a.mode() != 2) idle + 1 else 0
                if (idle >= 2) { endCall("GSM call ended"); break }
                Thread.sleep(250)
            }
        }, "gsm-watch").start()
    }

    /** end both legs; safe to call from any thread, any number of times */
    private fun endCall(why: String) {
        synchronized(this) {
            if (!inCall && !ringingOut) return
            inCall = false; ringingOut = false
        }
        log("end call: $why")
        try { sip?.hangupPhone() } catch (t: Throwable) { log("sip hangup err: $t") }
        try { CallControl.hangup { log(it) } } catch (t: Throwable) { log("hangup err: $t") }
        try { audio?.stop() } catch (t: Throwable) { log("audio stop err: $t") }
        try { rtp?.relatch() } catch (_: Throwable) {}
    }

    fun stop() {
        synchronized(this) {
            if (!alive && sip == null) { log("gateway already stopped"); return }
            alive = false
        }
        endCall("stop")
        try { sms?.stop() } catch (_: Throwable) {}
        try { sip?.stop() } catch (_: Throwable) {}
        try { rtp?.stop() } catch (_: Throwable) {}
        sms = null; sip = null; rtp = null; audio = null
        log("=== gateway stopped ===")
    }
}
