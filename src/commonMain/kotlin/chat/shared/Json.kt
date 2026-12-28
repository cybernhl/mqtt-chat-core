package chat.shared

/** Minimal JSON encode/decode for protocol maps (no serialization dep). */
object Json {
    fun encode(v: Any?): String = Canon.ofValue(v)

    fun decode(text: String): Any? = Parser(text).parse()

    fun decodeObject(text: String): Map<String, Any?> =
        decode(text) as? Map<String, Any?> ?: emptyMap()

    private class Parser(private val s: String) {
        private var i = 0
        fun parse(): Any? { skip(); return value() }
        private fun skip() { while (i < s.length && s[i].isWhitespace()) i++ }
        private fun value(): Any? {
            skip(); if (i >= s.length) return null
            return when (s[i]) {
                '{' -> obj(); '[' -> arr(); '"' -> str()
                't' -> { i += 4; true }; 'f' -> { i += 5; false }
                'n' -> { i += 4; null }; else -> num()
            }
        }
        private fun obj(): Map<String, Any?> {
            i++; val out = mutableMapOf<String, Any?>(); skip()
            if (i < s.length && s[i] == '}') { i++; return out }
            while (true) {
                skip(); val k = str(); skip(); i++ // ':'
                out[k] = value(); skip()
                if (s[i] == ',') { i++; continue }
                i++; return out
            }
        }
        private fun arr(): List<Any?> {
            i++; val out = mutableListOf<Any?>(); skip()
            if (i < s.length && s[i] == ']') { i++; return out }
            while (true) {
                out.add(value()); skip()
                if (s[i] == ',') { i++; continue }
                i++; return out
            }
        }
        private fun str(): String {
            i++; val out = StringBuilder()
            while (i < s.length && s[i] != '"') {
                if (s[i] == '\\') {
                    i++
                    when (s[i]) {
                        'n' -> out.append('\n'); 't' -> out.append('\t'); 'r' -> out.append('\r')
                        'u' -> { out.append(s.substring(i + 1, i + 5).toInt(16).toChar()); i += 4 }
                        else -> out.append(s[i])
                    }
                    i++
                } else out.append(s[i++])
            }
            i++; return out.toString()
        }
        private fun num(): Number {
            val start = i
            while (i < s.length && s[i] in "-+0123456789.eE") i++
            val t = s.substring(start, i)
            return t.toLongOrNull() ?: t.toDouble()
        }
    }
}

fun Canon.ofValue(v: Any?): String = when (v) {
    null -> "null"
    is Map<*, *> -> of(v.entries.associate { it.key.toString() to it.value })
    is List<*> -> v.joinToString(",", "[", "]") { ofValue(it) }
    is String -> "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"")
        .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""
    else -> v.toString()
}
