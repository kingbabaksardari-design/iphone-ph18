package app.gsmgw

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.random.Random

/**
 * Bidirectional RTP: PCMU (payload 0, 8 kHz, 20 ms) and telephone-event (payload 101, keypad tones).
 * We send to the address from the iPhone's SDP until real audio arrives, then to the
 * actual source of that audio (symmetric RTP), which survives wrong SDP addresses and port changes.
 */
class RtpBridge(private val localPort: Int, private val log: (String) -> Unit) {

    private class Target(val addr: InetAddress, val port: Int)

    private var sock: DatagramSocket? = null
    @Volatile private var running = false
    @Volatile private var sdp: Target? = null
    @Volatile private var latch: Target? = null

    private var seq = Random.nextInt(0, 60000)
    private var ts = Random.nextInt()
    private val ssrc = Random.nextInt()

    var allow: (InetAddress) -> Boolean = { true }
    var onRemotePcm: ((ShortArray, Int) -> Unit)? = null
    var onDtmf: ((Char) -> Unit)? = null

    fun start() {
        if (running) return
        sock = DatagramSocket(localPort)
        running = true
        Thread({ rxLoop() }, "rtp-rx").apply { isDaemon = true }.start()
        log("RTP bridge on udp/$localPort")
    }

    fun stop() { running = false; sock?.close(); sdp = null; latch = null }

    /** forget both targets (call ended) */
    fun relatch() { latch = null; sdp = null }

    /** target announced in the SDP of the current call */
    fun setRemote(ip: String, port: Int) {
        try {
            sdp = Target(InetAddress.getByName(ip), port); latch = null
            log("RTP target (from SDP) = $ip:$port")
        } catch (t: Throwable) { log("RTP setRemote err: ${t.message}") }
    }

    private fun rxLoop() {
        val buf = ByteArray(2048)
        val pcm = ShortArray(2048)
        var lastEventTs = 0; var hadEvent = false
        while (running) {
            try {
                val p = DatagramPacket(buf, buf.size)
                sock!!.receive(p)
                val len = p.length
                if (len <= 12 || (buf[0].toInt() and 0xC0) != 0x80) continue     // RTP version 2 only
                if (sdp == null || !allow(p.address)) continue                    // no call in progress
                val pt = buf[1].toInt() and 0x7F
                var off = 12 + 4 * (buf[0].toInt() and 0x0F)                      // CSRC list
                if ((buf[0].toInt() and 0x10) != 0) {                             // header extension
                    if (off + 4 > len) continue
                    off += 4 + 4 * (((buf[off + 2].toInt() and 0xFF) shl 8) or (buf[off + 3].toInt() and 0xFF))
                }
                val pad = if ((buf[0].toInt() and 0x20) != 0) buf[len - 1].toInt() and 0xFF else 0
                val n = len - off - pad
                if (n <= 0) continue
                val l = latch
                if (l == null || l.addr != p.address || l.port != p.port) {
                    latch = Target(p.address, p.port); log("RTP latched to ${p.address.hostAddress}:${p.port}")
                }
                when (pt) {
                    0 -> { G711.decodeFrame(buf, off, n, pcm); onRemotePcm?.invoke(pcm, n) }
                    101 -> {     // RFC 4733: one key press = many packets with the same timestamp
                        val ets = ((buf[4].toInt() and 0xFF) shl 24) or ((buf[5].toInt() and 0xFF) shl 16) or
                            ((buf[6].toInt() and 0xFF) shl 8) or (buf[7].toInt() and 0xFF)
                        val ev = buf[off].toInt() and 0xFF
                        if ((!hadEvent || ets != lastEventTs) && ev < 16) { hadEvent = true; lastEventTs = ets; onDtmf?.invoke("0123456789*#ABCD"[ev]) }
                    }
                }
            } catch (e: Exception) { if (running) log("rtp rx err: $e") }
        }
    }

    private val txBuf = ByteArray(12 + 160)

    @Synchronized
    fun sendPcm(pcm: ShortArray, n: Int) {
        val t = latch ?: sdp ?: return
        val len = minOf(n, 160)
        txBuf[0] = 0x80.toByte(); txBuf[1] = 0x00
        txBuf[2] = (seq shr 8).toByte(); txBuf[3] = seq.toByte()
        txBuf[4] = (ts shr 24).toByte(); txBuf[5] = (ts shr 16).toByte()
        txBuf[6] = (ts shr 8).toByte(); txBuf[7] = ts.toByte()
        txBuf[8] = (ssrc shr 24).toByte(); txBuf[9] = (ssrc shr 16).toByte()
        txBuf[10] = (ssrc shr 8).toByte(); txBuf[11] = ssrc.toByte()
        for (i in 0 until len) txBuf[12 + i] = G711.encode(pcm[i].toInt())
        try { sock?.send(DatagramPacket(txBuf, 12 + len, t.addr, t.port)) }
        catch (e: Exception) { if (running) log("rtp tx err: ${e.message}") }
        seq = (seq + 1) and 0xFFFF
        ts += len
    }
}
