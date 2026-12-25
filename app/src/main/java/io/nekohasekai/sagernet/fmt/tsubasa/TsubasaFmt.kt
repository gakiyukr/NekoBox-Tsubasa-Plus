package io.nekohasekai.sagernet.fmt.tsubasa

import android.util.Base64
import moe.matsuri.nb4a.proxy.config.ConfigBean
import org.json.JSONArray
import org.json.JSONObject

/** tsubasa://import/v1/<base64url JSON> parsing / generation and the
 *  ConfigBean-column persistence shim (Room schema unchanged). */

fun parseTsubasa(link: String): TsubasaBean {
    val trimmed = link.trim()
    val importPrefix = "tsubasa://import/v1/"
    if (trimmed.startsWith(importPrefix)) {
        var payload = trimmed.removePrefix(importPrefix).filter { !it.isWhitespace() }
        payload = payload.substringBefore('#').substringBefore('?')
        while (payload.length % 4 != 0) payload += "="
        val decoded = try {
            java.util.Base64.getUrlDecoder().decode(payload)
        } catch (e: IllegalArgumentException) {
            // fall back to standard alphabet just in case
            java.util.Base64.getDecoder().decode(payload)
        }
        return tsubasaBeanFromJson(JSONObject(String(decoded, Charsets.UTF_8)))
    }
    // yamabiko-native share link: tsubasa://PASSWORD@host:15300?obfs=tls&ip=10.9.0.2/24#name
    val uri = android.net.Uri.parse(trimmed)
    require(uri.scheme == "tsubasa") { "not a tsubasa link" }
    val password = uri.userInfo.orEmpty()
    require(password.isNotEmpty()) { "tsubasa link missing password" }
    val host = uri.host ?: throw IllegalArgumentException("tsubasa link missing host")
    val port = if (uri.port > 0) uri.port else 15300
    val bean = TsubasaBean().apply {
        serverAddress = host
        serverPort = port
        this.password = password
        fec = true
        obfs = uri.getQueryParameter("obfs")?.let { it.isNotBlank() && it != "none" } ?: false
        paths = 4
        name = uri.fragment?.takeIf { it.isNotBlank() } ?: host
    }
    val extra = JSONObject()
    uri.getQueryParameter("ip")?.takeIf { it.isNotBlank() }?.let { extra.put("ip", it) }
    if (extra.length() > 0) bean.extra = extra.toString()
    bean.initializeDefaultValues()
    return bean
}

private fun JSONObject.extraObject(): JSONObject = when (val value = opt("extra")) {
    is JSONObject -> JSONObject(value.toString())
    is String -> if (value.isBlank()) JSONObject() else JSONObject(value)
    else -> JSONObject()
}

private fun JSONObject.portHopValue(key: String): String? =
    opt(key)?.takeUnless { it === JSONObject.NULL }?.toString()

private fun TsubasaBean.readPortHop(
    json: JSONObject,
    legacy: JSONObject,
    inlineRange: String? = null,
    rejectInvalidRange: Boolean = false,
) {
    // Resolve each field independently. An explicit empty/null top-level range
    // disables hopping rather than falling back to an older representation.
    val rawRange = when {
        json.has("portRange") -> json.portHopValue("portRange")
        legacy.has("portRange") -> legacy.portHopValue("portRange")
        else -> inlineRange
    }
    val range = TsubasaPortInput.range(rawRange)
    if (rejectInvalidRange) require(range != null) { "tsubasa link bad portRange" }
    portRange = range.orEmpty()

    val rawSeconds = if (json.has("portHopSeconds")) json.portHopValue("portHopSeconds")
        else legacy.portHopValue("portHopSeconds")
    portHopSeconds = TsubasaPortInput.hopSeconds(rawSeconds)
    legacy.remove("portRange")
    legacy.remove("portHopSeconds")
}

private fun TsubasaBean.writePortHop(json: JSONObject) {
    json.put("portRange", TsubasaPortInput.range(portRange).orEmpty())
    json.put("portHopSeconds", TsubasaPortInput.hopSeconds(portHopSeconds?.toString()))
}

private fun TsubasaBean.cleanExtra(): String {
    val raw = extra.orEmpty()
    if (raw.isBlank()) return raw
    val obj = JSONObject(raw)
    if (!obj.has("portRange") && !obj.has("portHopSeconds")) return raw
    obj.remove("portRange")
    obj.remove("portHopSeconds")
    return obj.toString()
}

fun tsubasaBeanFromJson(json: JSONObject): TsubasaBean {
    val bean = TsubasaBean()
    bean.name = json.optString("name", "")
    val servers = json.optJSONArray("servers")
    val first = if (servers != null && servers.length() > 0) servers.optString(0) else ""
    val colon = first.lastIndexOf(':')
    require(colon > 0) { "tsubasa link has no server" }
    bean.serverAddress = first.substring(0, colon).trim('[', ']')
    val endpoint = TsubasaPortInput.endpoint(first.substring(colon + 1))
        ?: throw IllegalArgumentException("tsubasa link bad port")
    bean.serverPort = endpoint.port
    bean.password = json.optString("password", "")
    bean.fec = json.optBoolean("fec", true)
    bean.obfs = json.optBoolean("obfs", false)
    bean.paths = json.optInt("paths", 4).coerceIn(1, 16)
    // keep every other engine field verbatim for connect time
    val extra = json.extraObject()
    bean.readPortHop(json, extra, inlineRange = endpoint.range, rejectInvalidRange = true)
    val skip = setOf("v", "name", "servers", "password", "fec", "obfs", "paths",
        "extra", "portRange", "portHopSeconds")
    for (k in json.keys()) if (k !in skip) extra.put(k, json.get(k))
    // extra servers beyond the first ride along too
    if (servers != null && servers.length() > 1) {
        val rest = JSONArray()
        for (i in 1 until servers.length()) rest.put(servers.get(i))
        extra.put("extraServers", rest)
    }
    bean.extra = extra.toString()
    bean.initializeDefaultValues()
    return bean
}

/** Full engine config JSON for Engine.start, servers already resolved to IPs. */
fun TsubasaBean.engineConfigJson(resolvedServers: List<String>): String {
    val json = if (extra.isNullOrBlank()) JSONObject() else JSONObject(extra)
    json.remove("extraServers")
    json.put("name", name ?: "")
    json.put("servers", JSONArray(resolvedServers))
    json.put("password", password ?: "")
    json.put("fec", fec ?: true)
    json.put("obfs", obfs ?: false)
    json.put("paths", paths ?: 4)
    writePortHop(json)
    if (!json.has("fecGen")) json.put("fecGen", 16)
    if (!json.has("fecMin")) json.put("fecMin", 0)
    if (!json.has("fecTarget")) json.put("fecTarget", 0.001)
    if (!json.has("harq")) json.put("harq", true)
    if (!json.has("obfsPrefix")) json.put("obfsPrefix", "none")
    if (!json.has("transport")) json.put("transport", "udp")
    if (!json.has("wireMtu")) json.put("wireMtu", 1452)
    if (!json.has("tunMtu")) json.put("tunMtu", 1380)
    if (!json.has("tunAddr")) json.put("tunAddr", "10.9.0.2/24")
    if (!json.has("tunAddr6")) json.put("tunAddr6", "fd09::2/64")
    if (!json.has("dns")) json.put("dns", JSONArray(listOf("1.1.1.1")))
    if (!json.has("blockIPv6")) json.put("blockIPv6", true)
    if (!json.has("calibrate")) json.put("calibrate", true)
    if (!json.has("pmtu")) json.put("pmtu", true)
    if (!json.has("reorder")) json.put("reorder", true)
    if (!json.has("keepaliveSeconds")) json.put("keepaliveSeconds", 15)
    if (!json.has("hopSeconds")) json.put("hopSeconds", 0)
    return json.toString()
}

fun TsubasaBean.extraServers(): List<String> {
    if (extra.isNullOrBlank()) return emptyList()
    val arr = JSONObject(extra).optJSONArray("extraServers") ?: return emptyList()
    return (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
}

fun TsubasaBean.toUri(): String {
    val json = if (extra.isNullOrBlank()) JSONObject() else JSONObject(extra)
    val servers = JSONArray()
    val host = if (serverAddress?.contains(':') == true) "[$serverAddress]" else serverAddress
    servers.put("$host:$serverPort")
    extraServers().forEach { servers.put(it) }
    json.remove("extraServers")
    json.put("v", 1)
    json.put("name", name ?: "")
    json.put("servers", servers)
    json.put("password", password ?: "")
    json.put("fec", fec ?: true)
    json.put("obfs", obfs ?: false)
    json.put("paths", paths ?: 4)
    writePortHop(json)
    val b64 = Base64.encodeToString(
        json.toString().toByteArray(Charsets.UTF_8),
        Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
    )
    return "tsubasa://import/v1/$b64"
}

/** Persist into the existing configBean column: type=2 marks tsubasa. */
fun TsubasaBean.toConfigBean(): ConfigBean {
    val json = JSONObject()
    json.put("serverAddress", serverAddress ?: "")
    json.put("serverPort", serverPort ?: 15300)
    json.put("password", password ?: "")
    json.put("fec", fec ?: true)
    json.put("obfs", obfs ?: false)
    json.put("paths", paths ?: 4)
    writePortHop(json)
    json.put("extra", cleanExtra())
    return ConfigBean().apply {
        initializeDefaultValues()
        type = 2
        config = json.toString()
        name = this@toConfigBean.name
    }
}

fun tsubasaBeanFromConfigBean(cb: ConfigBean): TsubasaBean {
    val json = JSONObject(cb.config ?: "{}")
    return TsubasaBean().apply {
        name = cb.name
        serverAddress = json.optString("serverAddress", "127.0.0.1")
        serverPort = json.optInt("serverPort", 15300)
        password = json.optString("password", "")
        fec = json.optBoolean("fec", true)
        obfs = json.optBoolean("obfs", false)
        paths = json.optInt("paths", 4)
        val legacy = json.extraObject()
        val needsCleanup = legacy.has("portRange") || legacy.has("portHopSeconds")
        readPortHop(json, legacy)
        extra = if (needsCleanup) legacy.toString() else when (val raw = json.opt("extra")) {
            is String -> raw
            is JSONObject -> raw.toString()
            else -> ""
        }
        initializeDefaultValues()
    }
}
