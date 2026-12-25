package io.nekohasekai.sagernet.bg

internal object TsubasaLogScrubber {
    private const val MASK = "<redacted>"
    private const val MAX_SCAN = 4096
    private const val MAX_TEXT = 512
    private val controls = Regex("""[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]+""")
    private val url = Regex("""(?i)\b[a-z][a-z0-9+.-]*://[^\s<>"']+""")

    // Match whole field names (including access_token, apiKey, authorization).
    // Quoted values may contain whitespace and escaped quotes. Consume an
    // unterminated quoted value through end-of-line, not just its first word.
    private val secret = Regex(
        """(?i)((?<![\w-])["']?[\w-]*?(?:password|passwd|pwd|secret|token|key|auth)[\w-]*["']?\s*[:=]\s*)""" +
            """(?:(?:bearer|basic)\s+)?(?:"(?:\\.|[^"\\]++)*(?:"|$)|'(?:\\.|[^'\\]++)*(?:'|$)|[^\s,;]+)"""
    )
    // Endpoint-bearing field names: mask the value whatever its shape
    // (bare hostname, host:port, IP), which the address patterns below
    // cannot recognise on their own. Metric names such as fecTarget
    // are deliberately not matched.
    private val hostField = Regex(
        """(?i)((?<![\w-])["']?(?:host|hostname|server|peer|remote|endpoint|addr|address|name)["']?\s*[:=]\s*)""" +
            """(?:"(?:\\.|[^"\\]++)*(?:"|$)|'(?:\\.|[^'\\]++)*(?:'|$)|[^\s,;]+)"""
    )
    private const val V4 = """(?:[0-9]{1,3}\.){3}[0-9]{1,3}"""
    // For logging, redact IPv6-shaped literals rather than resolving or
    // validating addresses. Include mapped IPv4 tails and scope identifiers.
    private const val V6 = """(?:[a-fA-F0-9]{0,4}:){2,8}(?:$V4|[a-fA-F0-9]{0,4})(?:%[\w.-]+)?"""
    private val endpoint = Regex(
        """\[(?:$V6|$V4)\](?::[0-9]+)?|$V6|(?<![0-9.])$V4(?![0-9.])(?::[0-9]+)?"""
    )
    private val host = Regex(
        """(?i)(?<![\p{L}\p{N}_-])(?:[\p{L}\p{N}_-]+\.)+[\p{L}][\p{L}\p{N}-]*\.?(?::[0-9]+)?"""
    )
    // '=' is padding only: don't consume "metric=" as part of its value.
    private val opaque = Regex("""[A-Za-z0-9+/_-]{32,}={0,2}""")
    private val decimal = Regex("""[0-9]+""")
    private val numericField = Regex(
        """(?i)\b(?:loss|rtt|path|fec|harq|pmtu|reorder|bytes|packets|count|total|throughput|rx|tx)[\w-]*\s*[:=]\s*$"""
    )

    fun scrub(line: String): String {
        // Cutting raw text can turn a hostname or token into an unmatchable
        // but identifying prefix. Fail closed above the scan budget instead.
        if (line.length > MAX_SCAN) return "<oversize>"
        val clean = controls.replace(line, " ")
        val fields = hostField.replace(secret.replace(clean) { it.groupValues[1] + MASK }) {
            it.groupValues[1] + MASK
        }
        val links = url.replace(fields, MASK)
        val tokens = opaque.replace(links) {
            if (decimal.matches(it.value) &&
                numericField.containsMatchIn(links.substring(0, it.range.first))
            ) it.value else MASK
        }
        val text = host.replace(endpoint.replace(tokens, MASK), MASK)
        return if (text.length <= MAX_TEXT) text else text.take(MAX_TEXT - 1) + "…"
    }
}
