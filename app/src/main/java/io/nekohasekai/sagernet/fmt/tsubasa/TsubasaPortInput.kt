package io.nekohasekai.sagernet.fmt.tsubasa

/** Shared validation for editor input, imported links, and persisted hop fields. */
internal object TsubasaPortInput {
    data class Endpoint(val port: Int, val range: String? = null)

    private fun port(text: String): Int? {
        if (text.isEmpty() || text.any { it !in '0'..'9' }) return null
        return text.toIntOrNull()?.takeIf { it in 1..65535 }
    }

    /** A single port, or a range whose first port is the base server port. */
    fun endpoint(raw: String?): Endpoint? {
        val text = raw.orEmpty().trim(' ')
        val dash = text.indexOf('-')
        if (dash < 0) return port(text)?.let { Endpoint(it) }

        val startText = text.substring(0, dash).trim(' ')
        val endText = text.substring(dash + 1).trim(' ')
        val start = port(startText) ?: return null
        val end = port(endText) ?: return null
        if (end <= start) return null
        return Endpoint(start, "$startText-$endText")
    }

    /** Empty means disabled; null means invalid. A bare single port is not a range. */
    fun range(raw: String?): String? {
        val text = raw.orEmpty().trim(' ')
        if (text.isEmpty()) return ""
        return endpoint(text)?.range
    }

    /** Preserve the editor's existing overflow and minimum-interval rules. */
    fun hopSeconds(raw: String?): Int {
        val seconds = raw?.trim()?.toIntOrNull() ?: return 0
        return if (seconds <= 0) 0 else seconds.coerceAtLeast(5)
    }
}
