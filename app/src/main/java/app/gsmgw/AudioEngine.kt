package app.gsmgw

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder

/**
 * Proven Phase-0 engine: captures GSM call downlink and injects uplink, no root,
 * via a ShellContext (attribution faked to com.android.shell) so the mic isn't silenced.
 * Runs inside the shell-uid engine daemon.
 */
class AudioEngine(private val log: (String) -> Unit) {

    companion object {
        const val RATE = 8000
        const val FRAME = 160   // 20 ms @ 8 kHz
        const val PREBUF = 3    // 60 ms pre-buffer before draining
        const val MAXBUF = 30   // cap latency at ~600 ms
    }

    private lateinit var am: AudioManager
    private lateinit var ctx: Context
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    @Volatile private var running = false
    private var capThread: Thread? = null

    fun prepare() {
        ctx = ShellCtx.get()
        am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        try { ProcessBuilder("sh","-c","appops set ${ShellCtx.SHELL_PKG} RECORD_AUDIO allow").start().waitFor() } catch (_: Throwable) {}
        log("AudioEngine ready (mode=${am.mode})")
    }

    /** start capturing GSM downlink; each 160-sample frame goes to [onFrame] */
    fun startCapture(onFrame: (ShortArray, Int) -> Unit) {
        val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
        val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(3200)
        // VOICE_DOWNLINK = far party only (no echo of our own injected voice).
        // Fall back to VOICE_CALL only if downlink can't be created.
        fun build(src: Int) = AudioRecord.Builder()
            .setContext(ctx).setAudioSource(src)
            .setAudioFormat(fmt).setBufferSizeInBytes(minBuf * 2).build()
        var srcName = "VOICE_DOWNLINK"
        val rec = try {
            build(MediaRecorder.AudioSource.VOICE_DOWNLINK).also {
                if (it.state != AudioRecord.STATE_INITIALIZED) { it.release(); throw IllegalStateException("downlink not init") }
            }
        } catch (t: Throwable) {
            log("VOICE_DOWNLINK failed ($t) -> VOICE_CALL"); srcName = "VOICE_CALL"
            build(MediaRecorder.AudioSource.VOICE_CALL)
        }
        record = rec
        running = true
        rec.startRecording()
        log("capture started ($srcName, state=${rec.state})")
        capThread = Thread({
            val buf = ShortArray(FRAME)
            while (running) {
                val n = rec.read(buf, 0, FRAME)
                if (n > 0) onFrame(buf, n) else if (n < 0) { log("capture read err=$n"); break }
            }
        }, "gsm-capture").also { it.start() }
    }

    private var injTrack: AudioTrack? = null  // interception-API track (fallback)

    // ---- jitter buffer for the iPhone -> GSM uplink path ----
    private val jitter = java.util.concurrent.LinkedBlockingQueue<ShortArray>()
    @Volatile private var injRunning = false
    private val silence = ShortArray(FRAME)

    /**
     * Uplink injection, A52s (Qualcomm) path:
     *  - enable Qualcomm in-call music so AudioTrack audio is mixed into the uplink
     *  - route a normal AudioTrack to the TYPE_TELEPHONY output device
     *  - also keep the interception-API track as a second writer
     * Local mic is muted separately (micMute) so only our audio reaches the far party.
     */
    fun startInject() {
        try { am.setParameters("incall_music_enabled=true") } catch (_: Throwable) {}
        val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
        val minBuf = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(3200)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        val t = AudioTrack.Builder().setAudioAttributes(attrs).setAudioFormat(fmt)
            .setBufferSizeInBytes(minBuf * 2).setTransferMode(AudioTrack.MODE_STREAM).build()
        try {
            val telOut = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type == 18 }
            if (telOut != null) log("inject route TELEPHONY out = ${t.setPreferredDevice(telOut)}")
            else log("no TELEPHONY output device")
        } catch (e: Throwable) { log("inject route err: $e") }
        track = t
        t.play()
        // second writer: interception-API track (in case that one routes instead)
        try {
            @Suppress("UNCHECKED_CAST")
            val it2 = AudioManager::class.java
                .getMethod("getCallUplinkInjectionAudioTrack", AudioFormat::class.java)
                .invoke(am, fmt) as AudioTrack
            injTrack = it2; it2.play()
        } catch (e: Throwable) { log("intercept track n/a: ${e.message}") }
        // jitter-buffered drain: steady 20 ms writes, silence-fill on underrun
        jitter.clear()
        injRunning = true
        Thread({
            // small pre-buffer so network jitter doesn't start us underrunning
            val deadline = System.currentTimeMillis() + 300
            while (injRunning && jitter.size < PREBUF && System.currentTimeMillis() < deadline) Thread.sleep(5)
            while (injRunning) {
                val f = try { jitter.poll(25, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: Throwable) { null }
                val frame = f ?: silence
                try { track?.write(frame, 0, frame.size) } catch (_: Throwable) {}
                try { injTrack?.write(frame, 0, frame.size) } catch (_: Throwable) {}
            }
        }, "gsm-inject").start()
        log("inject started (incall_music + telephony route, state=${t.state})")
    }

    fun micMute(on: Boolean) {
        val v = if (on) "1" else "0"
        try { am.setParameters("l_voice_tx_control_mode=$v") } catch (_: Throwable) {}
        try { am.isMicrophoneMute = on } catch (_: Throwable) {}
        log("local mic mute=$on")
    }

    /** enqueue an iPhone frame for the jitter-buffered drain thread */
    fun injectFrame(pcm: ShortArray, n: Int) {
        if (!injRunning) return
        val f = ShortArray(n); System.arraycopy(pcm, 0, f, 0, n)
        while (jitter.size >= MAXBUF) jitter.poll()   // bound latency: drop oldest
        jitter.offer(f)
    }

    fun mode(): Int = if (::am.isInitialized) am.mode else -1

    fun stop() {
        running = false
        injRunning = false
        jitter.clear()
        try { record?.stop() } catch (_: Throwable) {}
        try { record?.release() } catch (_: Throwable) {}
        try { track?.stop() } catch (_: Throwable) {}
        try { track?.release() } catch (_: Throwable) {}
        try { injTrack?.stop() } catch (_: Throwable) {}
        try { injTrack?.release() } catch (_: Throwable) {}
        record = null; track = null; injTrack = null
        // reset vendor params / unmute
        try { am.setParameters("incall_music_enabled=false") } catch (_: Throwable) {}
        try { am.setParameters("l_voice_tx_control_mode=0") } catch (_: Throwable) {}
        try { am.isMicrophoneMute = false } catch (_: Throwable) {}
        log("AudioEngine stopped")
    }
}
