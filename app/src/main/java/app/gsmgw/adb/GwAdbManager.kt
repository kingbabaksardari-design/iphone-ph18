package app.gsmgw.adb

import android.content.Context
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.TimeUnit

/**
 * Our own ADB client identity (RSA key + self-signed cert), stored in app-private storage.
 * adbd remembers it after the one-time Wireless-debugging pairing, so later connections
 * (including after reboot) need no user interaction.
 */
class GwAdbManager private constructor(
    private val key: PrivateKey,
    private val cert: Certificate
) : AbsAdbConnectionManager() {

    init {
        setApi(Build.VERSION.SDK_INT)
        setTimeout(20, TimeUnit.SECONDS)
    }

    override fun getPrivateKey(): PrivateKey = key
    override fun getCertificate(): Certificate = cert
    override fun getDeviceName(): String = "gsmgw"

    companion object {
        @Volatile private var instance: GwAdbManager? = null

        fun get(ctx: Context): GwAdbManager =
            instance ?: synchronized(this) { instance ?: create(ctx.applicationContext).also { instance = it } }

        private fun create(ctx: Context): GwAdbManager {
            val dir = File(ctx.filesDir, "adb").apply { mkdirs() }
            val keyFile = File(dir, "key.pk8")
            val certFile = File(dir, "cert.der")
            if (keyFile.isFile && certFile.isFile) {
                try {
                    val k = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                    val c = certFile.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
                    return GwAdbManager(k, c)
                } catch (_: Throwable) {
                    // corrupted -> regenerate (the user will have to pair again)
                }
            }
            val kpg = KeyPairGenerator.getInstance("RSA")
            kpg.initialize(2048)
            val kp = kpg.generateKeyPair()
            val now = System.currentTimeMillis()
            val c = SelfSignedCert.create(kp.public, kp.private, "gsmgw",
                Date(now - 24L * 3600 * 1000), Date(now + 30L * 365 * 24 * 3600 * 1000))
            writeAtomic(keyFile, kp.private.encoded)
            writeAtomic(certFile, c.encoded)
            return GwAdbManager(kp.private, c)
        }

        private fun writeAtomic(f: File, data: ByteArray) {
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeBytes(data)
            if (!tmp.renameTo(f)) { f.writeBytes(data); tmp.delete() }
        }
    }
}
