package app.duosync.core

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * One protocol message: a type plus flat string fields.
 * Wire format: one line of URL-encoded `key=value` pairs joined by `&`.
 * Kept dependency-free so the same code runs on Android and in Nuvio Desktop.
 */
class Msg(val type: String, val fields: Map<String, String> = emptyMap()) {

    operator fun get(key: String): String? = fields[key]
    fun long(key: String, default: Long = 0L): Long = fields[key]?.toLongOrNull() ?: default
    fun double(key: String, default: Double = 0.0): Double = fields[key]?.toDoubleOrNull() ?: default
    fun bool(key: String): Boolean = fields[key] == "1"

    fun encode(): String {
        val sb = StringBuilder("t=").append(enc(type))
        for ((k, v) in fields) sb.append('&').append(enc(k)).append('=').append(enc(v))
        return sb.toString()
    }

    override fun toString(): String = encode()

    companion object {
        fun of(type: String, vararg pairs: Pair<String, Any?>): Msg {
            val map = LinkedHashMap<String, String>()
            for ((k, v) in pairs) {
                if (v == null) continue
                map[k] = when (v) {
                    is Boolean -> if (v) "1" else "0"
                    else -> v.toString()
                }
            }
            return Msg(type, map)
        }

        fun decode(line: String): Msg? {
            if (line.isEmpty() || line.length > 16_384) return null
            var type: String? = null
            val map = LinkedHashMap<String, String>()
            for (part in line.split('&')) {
                val eq = part.indexOf('=')
                if (eq <= 0) return null
                val k = dec(part.substring(0, eq)) ?: return null
                val v = dec(part.substring(eq + 1)) ?: return null
                if (k == "t") type = v else map[k] = v
            }
            return type?.let { Msg(it, map) }
        }

        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        private fun dec(s: String) = try { URLDecoder.decode(s, "UTF-8") } catch (_: IllegalArgumentException) { null }
    }
}
