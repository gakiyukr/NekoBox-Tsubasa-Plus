package io.nekohasekai.sagernet.bg

import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import com.tsubasa.android.engine.Engine
import com.tsubasa.android.engine.Events
import com.tsubasa.android.engine.Protector
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.fmt.tsubasa.TsubasaBean
import io.nekohasekai.sagernet.fmt.tsubasa.TsubasaPortInput
import io.nekohasekai.sagernet.fmt.tsubasa.engineConfigJson
import io.nekohasekai.sagernet.fmt.tsubasa.extraServers
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class TsubasaVpnService : VpnService() {
    companion object {
        const val CONTROL = "io.nekohasekai.sagernet.TSUBASA_BIND"
        const val START = 1
        const val STOP = 2
        const val EVENT = 3
        const val SID = "session"
        const val KIND = "kind"
        const val VALUE = "value"
        const val LOG_LEVEL = "logLevel"

        private const val TAG = "TsubasaVpnService"
        private const val STOP_BUDGET_MS = 1500L
        private const val REPORT_MS = 30_000L
        // Ordered by priority; keep independent budgets for lifecycle events.
        private val topics = arrayOf(
            "error" to arrayOf("error", "fail", "fatal", "denied", "unreachable", "timeout"),
            "disconnect" to arrayOf("disconnect", "closed", "lost connection"),
            "handshake" to arrayOf("handshake", "handshaking"),
            "tunnel" to arrayOf("tunnel", "established", "connected"),
            "transport" to arrayOf("pmtu", "calibrat", "reorder", "harq", "fec", "loss", "rtt", "path")
        )
        private const val OTHER_TOPIC = "activity"

        private fun topicIndex(line: String): Int {
            val prefix = line.take(512)
            for ((index, topic) in topics.withIndex()) {
                if (topic.second.any { prefix.contains(it, ignoreCase = true) }) return index
            }
            return topics.size
        }

        private val numberKeys = arrayOf(
            "fecGen", "fecMin", "fecTarget", "paths", "wireMtu", "tunMtu",
            "keepaliveSeconds", "hopSeconds", "portHopSeconds"
        )
        private val boolKeys = arrayOf(
            "obfs", "fec", "harq", "blockIPv6", "calibrate", "pmtu", "reorder"
        )

        private val portRangeLogPattern = Regex("[0-9]+-[0-9]+")

        private fun effectivePortRange(c: JSONObject): String {
            if (!c.has("portRange")) return "absent"
            val value = c.opt("portRange")
            if (value !is String) return "other"
            if (value.isEmpty()) return "empty"
            if (!portRangeLogPattern.matches(value)) return "invalid"
            val separator = value.indexOf('-')
            val first = value.substring(0, separator).toIntOrNull() ?: return "invalid"
            val last = value.substring(separator + 1).toIntOrNull() ?: return "invalid"
            if (first !in 1..65535 || last !in 1..65535 || last <= first) {
                return "invalid"
            }
            return value
        }

        private fun effective(c: JSONObject): String = buildString {
            for (key in boolKeys) {
                append("$key=${c.opt(key) as? Boolean ?: "absent/nonboolean"} ")
            }
            for (key in numberKeys) {
                append("$key=${c.opt(key) as? Number ?: "absent/nonnumeric"} ")
            }
            append("portRange=")
            append(effectivePortRange(c))
            append(' ')
            // Unknown free-form strings, including a custom prefix, stay private.
            append("transport=")
            append(when (c.optString("transport")) {
                "udp" -> "udp"
                "tcp" -> "tcp"
                "" -> "absent"
                else -> "other"
            })
            append(" obfsPrefix=")
            append(when (c.optString("obfsPrefix")) {
                "none" -> "none"
                "" -> "empty/absent"
                else -> "custom"
            })
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val control = Messenger(Handler(Looper.getMainLooper()) { msg ->
        if (msg.sendingUid == Process.myUid()) {
            val id = msg.data.getString(SID)
            if (!id.isNullOrEmpty()) {
                when (msg.what) {
                    START -> msg.replyTo?.let { start(id, msg.data, it) }
                    STOP -> if (id == session) finish(null)
                }
            }
        }
        true
    })

    private var session: String? = null
    private var client: Messenger? = null
    private val stopping = AtomicBoolean(false)
    private var engineDone: CountDownLatch? = null
    private val ownerDeath = IBinder.DeathRecipient {
        Process.killProcess(Process.myPid())
    }

    private val protectErrors = AtomicLong()
    private val sampledLines = AtomicLong()
    private val suppressedLines = AtomicLong()
    private val nextSample = Array(topics.size + 1) { AtomicLong() }
    private var logLevel = 2

    private fun counters(): String =
        "protectFailures=${protectErrors.get()} sampled=${sampledLines.get()} " +
            "suppressed=${suppressedLines.get()}"

    private val report = object : Runnable {
        override fun run() {
            if (!stopping.get()) {
                Log.i(TAG, "stats session=$session ${counters()}")
                main.postDelayed(this, REPORT_MS)
            }
        }
    }

    override fun onBind(intent: Intent): IBinder? =
        if (intent.action == CONTROL) control.binder else super.onBind(intent)

    override fun onRevoke() {
        // Android does not guarantee the main thread for onRevoke().
        main.post { finish("VPN revoked") }
        super.onRevoke()
    }

    override fun onDestroy() {
        if (session != null) finish(null)
        super.onDestroy()
    }

    private fun start(id: String, data: Bundle, peer: Messenger) {
        if (session != null || stopping.get()) {
            send(peer, id, "busy", "previous engine host still alive")
            return
        }

        session = id
        client = peer
        logLevel = data.getInt(LOG_LEVEL, 2).coerceIn(0, 4)
        try {
            peer.binder.linkToDeath(ownerDeath, 0)
            val bean = TsubasaBean().apply {
                name = data.getString("name").orEmpty()
                serverAddress = data.getString("serverAddress").orEmpty()
                serverPort = data.getInt("serverPort", 15300)
                password = data.getString("password").orEmpty()
                fec = data.getBoolean("fec", true)
                obfs = data.getBoolean("obfs", false)
                paths = data.getInt("paths", 4)
                extra = data.getString("extra").orEmpty()
                portRange = TsubasaPortInput.range(data.getString("portRange")).orEmpty()
                portHopSeconds = TsubasaPortInput.hopSeconds(data.getInt("portHopSeconds", 0).toString())
                initializeDefaultValues()
            }
            Log.i(TAG, "resolve session=$id pid=${Process.myPid()}")
            thread(name = "tsubasa-resolve") {
                try {
                    val endpoints = resolve(bean)
                    val config = JSONObject(bean.engineConfigJson(endpoints))
                    main.post {
                        if (!stopping.get()) {
                            try {
                                establishAndRun(config, data, endpoints)
                            } catch (e: Throwable) {
                                fail(e)
                            }
                        }
                    }
                } catch (e: Throwable) {
                    main.post { fail(e) }
                }
            }
        } catch (e: Throwable) {
            fail(e)
        }
    }

    private fun establishAndRun(config: JSONObject, data: Bundle, endpoints: List<String>) {
        val id = checkNotNull(session)
        val peer = checkNotNull(client)
        val dns = config.getJSONArray("dns")
        val mtu = config.getInt("tunMtu")
        val v4 = config.getString("tunAddr")
        val v6 = config.getString("tunAddr6")
        val builder = Builder()
            .setSession(getString(R.string.app_name))
            .setMtu(mtu)
            .setBlocking(false)

        packageManager.getLaunchIntentForPackage(packageName)?.let {
            builder.setConfigureIntent(
                PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE)
            )
        }

        fun addCidr(cidr: String) {
            val slash = cidr.lastIndexOf('/')
            require(slash > 0) { "invalid TUN CIDR" }
            builder.addAddress(cidr.substring(0, slash), cidr.substring(slash + 1).toInt())
        }

        addCidr(v4)
        builder.addRoute("0.0.0.0", 0)
        if (v6.isNotBlank()) {
            addCidr(v6)
            builder.addRoute("::", 0)
        }
        var dns4 = 0
        var dns6 = 0
        for (i in 0 until dns.length()) {
            try {
                val literal = dns.getString(i)
                builder.addDnsServer(literal)
                if (':' in literal) dns6++ else dns4++
            } catch (_: IllegalArgumentException) {
                Log.w(TAG, "session=$id ignoring invalid DNS index=$i")
            }
        }
        val metered = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        if (metered) builder.setMetered(false)

        val split = data.getBoolean("proxyApps")
        val bypass = data.getBoolean("bypass")
        var listed = 0
        var missing = 0
        if (split) {
            if (!bypass) {
                builder.addAllowedApplication(packageName)
                listed++
            }
            for (pkg in data.getString("individual").orEmpty().lineSequence()
                .map { it.trim() }.filter { it.isNotEmpty() && it != packageName }.distinct()) {
                try {
                    if (bypass) builder.addDisallowedApplication(pkg)
                    else builder.addAllowedApplication(pkg)
                    listed++
                } catch (_: PackageManager.NameNotFoundException) {
                    missing++
                }
            }
        }

        val mode = if (!split) "all" else if (bypass) "denylist" else "allowlist"
        Log.i(TAG, "config session=$id ${effective(config)}")
        // TUN interface addresses are local, not remote server addresses.
        Log.i(TAG, "builder session=$id tun4=$v4 tun6=${v6.ifBlank { "none" }} " +
            "default4=true default6=${v6.isNotBlank()} dns4=$dns4 dns6=$dns6 " +
            "dnsRequested=${dns.length()} blocking=false allowBypass=false " +
            "allowFamily=implicit underlying=system metered=${if (metered) "false" else "default"} " +
            "apps=$mode entries=$listed missing=$missing " +
            "endpoints4=${endpoints.count { !it.startsWith("[") }} " +
            "endpoints6=${endpoints.count { it.startsWith("[") }}")

        val text = config.toString()
        val protector = object : Protector {
            override fun protect(fd: Long): Boolean {
                val ok = this@TsubasaVpnService.protect(fd.toInt())
                if (!ok && protectErrors.incrementAndGet() == 1L) {
                    Log.w(TAG, "session=$id first socket protect failure")
                    send(peer, id, "log", "session=$id socket protect failed")
                }
                return ok
            }
        }
        val events = object : Events {
            override fun onLog(line: String) {
                if (stopping.get()) return
                val index = topicIndex(line)
                val topic = topics.getOrNull(index)?.first ?: OTHER_TOPIC
                if (logLevel <= 1 && topic != "error" && topic != "disconnect") {
                    suppressedLines.incrementAndGet()
                    return
                }
                val interval = when (topic) {
                    "error", "disconnect", "handshake", "tunnel" -> 250L
                    else -> if (logLevel >= 3) 1500L else 5000L
                }
                val now = SystemClock.elapsedRealtime()
                val gate = nextSample[index]
                val prev = gate.get()
                if (now < prev || !gate.compareAndSet(prev, now + interval)) {
                    suppressedLines.incrementAndGet()
                    return
                }
                val summary = "engine topic=$topic ${TsubasaLogScrubber.scrub(line)}"
                sampledLines.incrementAndGet()
                if (topic == "error") Log.w(TAG, "session=$id $summary")
                else Log.i(TAG, "session=$id $summary")
                send(peer, id, "log", summary)
            }

            override fun onState(state: String) {
                if (!stopping.get()) send(peer, id, "state", state)
            }
        }

        val done = CountDownLatch(1)
        val fd = (builder.establish() ?: error("VPN establish failed")).use { it.detachFd() }
        engineDone = done
        main.postDelayed(report, REPORT_MS)
        thread(name = "tsubasa-engine") {
            var reason = "tsubasa engine exited"
            try {
                if (!stopping.get()) Engine.start(text, fd.toLong(), protector, events)
            } catch (e: Throwable) {
                reason = "Engine.start: ${e.javaClass.simpleName}"
                Log.e(TAG, "engine session=$id $reason")
            } finally {
                done.countDown()
                main.post { finish(reason) }
            }
        }
    }

    private fun fail(e: Throwable) {
        if (!stopping.get()) {
            val reason = "startup: ${e.javaClass.simpleName}"
            Log.e(TAG, "session=$session $reason")
            finish(reason)
        }
    }

    private fun finish(reason: String?) {
        if (!stopping.compareAndSet(false, true)) return
        main.removeCallbacks(report)
        val done = engineDone
        Log.i(TAG, "retire session=$session pid=${Process.myPid()} ${counters()}")
        if (reason != null) {
            val peer = client
            val id = session
            if (peer != null && id != null) send(peer, id, "error", reason)
        }
        thread(name = "tsubasa-retire") {
            try {
                if (done != null && !done.await(STOP_BUDGET_MS, TimeUnit.MILLISECONDS)) {
                    Log.w(TAG, "stop watchdog session=$session")
                }
            } finally {
                Process.killProcess(Process.myPid())
            }
        }
        if (done != null && done.count != 0L) {
            thread(name = "tsubasa-stop") {
                runCatching { Engine.stop() }
                    .onFailure { Log.w(TAG, "Engine.stop: ${it.javaClass.simpleName}") }
            }
        }
    }

    private fun send(peer: Messenger, id: String, kind: String, value: String) {
        try {
            peer.send(Message.obtain(null, EVENT).apply {
                data = Bundle().apply {
                    putString(SID, id)
                    putString(KIND, kind)
                    putString(VALUE, value.take(4096))
                }
            })
        } catch (_: RemoteException) {
            // For the active peer, ownerDeath handles client process loss.
        }
    }

    private fun resolve(bean: TsubasaBean): List<String> {
        val hosts = mutableListOf("${bean.serverAddress}:${bean.serverPort}")
        hosts.addAll(bean.extraServers())
        val result = LinkedHashSet<String>()
        for (server in hosts) {
            val colon = server.lastIndexOf(':')
            require(colon > 0) { "bad tsubasa server" }
            val host = server.substring(0, colon).trim('[', ']')
            val port = server.substring(colon + 1).toInt()
            val all = InetAddress.getAllByName(host)
            val selected = all.filterIsInstance<Inet4Address>().ifEmpty { all.toList() }
            for (address in selected) {
                val literal = address.hostAddress ?: continue
                result.add(if (address is Inet6Address) "[$literal]:$port" else "$literal:$port")
            }
        }
        require(result.isNotEmpty()) { "no tsubasa server resolved" }
        return result.toList()
    }
}
