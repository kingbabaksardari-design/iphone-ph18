package app.gsmgw

import kotlin.math.PI
import kotlin.math.sin

/** Keypad tones as audio, so phone menus ("press 1 for ...") work through the GSM uplink. */
object Dtmf {
    private val rows = intArrayOf(697, 770, 852, 941)
    private val cols = intArrayOf(1209, 1336, 1477, 1633)
    private const val KEYS = "123A456B789C*0#D"

    /** 160 ms tone + 60 ms pause as 20 ms frames @ 8 kHz; empty for unknown keys */
    fun frames(key: Char): List<ShortArray> {
        val i = KEYS.indexOf(key.uppercaseChar())
        if (i < 0) return emptyList()
        val f1 = rows[i / 4]; val f2 = cols[i % 4]
        return List(11) { fr ->
            ShortArray(160) { s ->
                if (fr >= 8) 0 else {
                    val t = (fr * 160 + s) / 8000.0
                    (8000 * sin(2 * PI * f1 * t) + 8000 * sin(2 * PI * f2 * t)).toInt().toShort()
                }
            }
        }
    }
}
