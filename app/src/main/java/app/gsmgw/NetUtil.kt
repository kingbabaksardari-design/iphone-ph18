package app.gsmgw

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

object NetUtil {
    data class Ifc(val name: String, val ip: String, val prefix: Int)

    private val NOT_LAN = listOf("rmnet", "ccmni", "v4-", "clat", "tun", "ppp", "ipsec", "dummy", "r_rmnet", "pdp", "seth")

    /** local networks an iPhone can be on (Wi-Fi, hotspot, USB/Bluetooth tethering) — never mobile data or VPN */
    fun lan(): List<Ifc> {
        val out = ArrayList<Ifc>()
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback || NOT_LAN.any { ni.name.startsWith(it) }) continue
                for (ia in ni.interfaceAddresses) {
                    val a = ia.address
                    if (a is Inet4Address) out.add(Ifc(ni.name, a.hostAddress ?: continue, ia.networkPrefixLength.toInt()))
                }
            }
        } catch (_: Throwable) {}
        return out
    }

    /** the address to enter as "Domain" in Groundwire: our own hotspot first, then Wi-Fi */
    fun bestIp(): String {
        val all = lan()
        return (all.firstOrNull { it.ip.endsWith(".1") && it.ip.startsWith("192.168.") } ?: all.firstOrNull { it.name.startsWith("wlan") } ?: all.firstOrNull())
            ?.ip ?: "0.0.0.0"
    }

    @Volatile private var cache: List<Ifc> = emptyList()
    @Volatile private var cacheAt = 0L

    /**
     * SIP/RTP guard: only devices on the same local network may use the gateway. Without this,
     * anyone who can reach the phone over mobile data could place calls on the SIM.
     */
    fun isLocalPeer(a: InetAddress): Boolean {
        if (a.isLoopbackAddress) return true
        if (match(cache, a) && System.currentTimeMillis() - cacheAt < 10_000) return true
        cache = lan(); cacheAt = System.currentTimeMillis()
        return if (cache.isEmpty()) a.isSiteLocalAddress else match(cache, a)
    }

    private fun match(list: List<Ifc>, a: InetAddress): Boolean {
        if (a !is Inet4Address) return false
        val x = bits(a.address)
        return list.any { val m = if (it.prefix <= 0) 0 else -1 shl (32 - it.prefix); (bits(InetAddress.getByName(it.ip).address) and m) == (x and m) }
    }

    private fun bits(b: ByteArray) = b.fold(0) { acc, v -> (acc shl 8) or (v.toInt() and 0xFF) }
}
