package io.nekohasekai.sagernet.bg.proto

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import io.nekohasekai.sagernet.bg.TsubasaVpnService as Host
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.fmt.tsubasa.TsubasaBean
import io.nekohasekai.sagernet.fmt.tsubasa.TsubasaPortInput
import io.nekohasekai.sagernet.ktx.Logs
import java.util.UUID

object TsubasaInstance {
    private val main = Handler(Looper.getMainLooper())

    // Controller state, ServiceConnection callbacks and incoming Messenger
    // messages all belong to the main looper. Public operations always post,
    // even from main, so callbacks cannot re-enter a partial transition.
    private class Request(
        val ctx: Context,
        val args: Bundle,
        val onState: (String) -> Unit,
        val onExit: ((String) -> Unit)?
    )

    private var current: Session? = null
    private var pending: Request? = null

    fun launch(
        bean: TsubasaBean,
        onState: (String) -> Unit = {},
        onExit: ((String) -> Unit)? = null
    ) {
        val ctx = DataStore.vpnService?.applicationContext
            ?: throw IllegalStateException("Tsubasa requires VPN mode")
        val req = Request(ctx, Bundle().apply {
            putInt(Host.LOG_LEVEL, DataStore.logLevel)
            putString("name", bean.name.orEmpty())
            putString("serverAddress", bean.serverAddress.orEmpty())
            putInt("serverPort", bean.serverPort ?: 15300)
            putString("password", bean.password.orEmpty())
            putBoolean("fec", bean.fec ?: true)
            putBoolean("obfs", bean.obfs ?: false)
            putInt("paths", bean.paths ?: 4)
            putString("extra", bean.extra.orEmpty())
            putString("portRange", TsubasaPortInput.range(bean.portRange).orEmpty())
            putInt("portHopSeconds", TsubasaPortInput.hopSeconds(bean.portHopSeconds?.toString()))
            putBoolean("proxyApps", DataStore.proxyApps)
            putBoolean("bypass", DataStore.bypass)
            putString("individual", DataStore.individual)
        }, onState, onExit)
        main.post {
            pending = req
            val s = current
            if (s == null) pump() else s.close()
        }
    }

    fun close() {
        main.post {
            pending = null
            current?.close()
        }
    }

    private fun pump() {
        if (current != null) return
        val req = pending ?: return
        pending = null
        val s = Session(req)
        current = s
        s.bind()
    }

    private class Session(val req: Request) : ServiceConnection {
        val id: String = UUID.randomUUID().toString()
        var bound = false
        var closing = false
        var binder: IBinder? = null
        var remote: Messenger? = null
        var failure: String? = null
        var startSent = false

        val death = IBinder.DeathRecipient { main.post { dead() } }

        val bindTimeout = Runnable {
            if (current === this && !startSent) finish("engine host bind timed out")
        }

        val slowStop = Runnable {
            if (current === this && closing) {
                Logs.w("[tsubasa] session=$id still waiting for host death")
            }
        }

        val inbox = Messenger(Handler(Looper.getMainLooper()) { msg ->
            if (current === this && msg.what == Host.EVENT &&
                msg.data.getString(Host.SID) == id && !closing
            ) {
                val value = msg.data.getString(Host.VALUE).orEmpty()
                when (msg.data.getString(Host.KIND)) {
                    "state" -> {
                        // State is also engine-supplied. Keep the callback intact,
                        // but don't persist arbitrary suffixes, endpoints or secrets.
                        val label = when (value.lowercase()) {
                            "starting", "connecting", "connected", "reconnecting",
                            "running", "ready", "stopping", "stopped", "disconnected",
                            "idle", "failed", "error" -> value.lowercase()
                            else -> "changed"
                        }
                        Logs.i("[tsubasa] session=$id state=$label")
                        req.onState(value)
                    }
                    "log" -> {
                        val message = "[tsubasa] session=$id $value"
                        if (value.startsWith("engine topic=error ") ||
                            value == "session=$id socket protect failed") {
                            Logs.w(message)
                        } else Logs.i(message)
                    }
                    "error" -> {
                        // Diagnostic only. Not an acknowledgement of teardown.
                        failure = value
                        Logs.e("[tsubasa] session=$id error=$value")
                    }
                    "busy" -> {
                        // The host explicitly rejected START: this request
                        // owns no remote engine. Never STOP another owner.
                        startSent = false
                        finish(value)
                    }
                }
            }
            true
        })

        fun bind() {
            try {
                bound = req.ctx.bindService(
                    Intent(req.ctx, Host::class.java).setAction(Host.CONTROL),
                    this,
                    // The remote process carries the FGS client's data plane.
                    Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
                )
                if (bound) main.postDelayed(bindTimeout, 10_000)
                else finish("engine host bind rejected")
            } catch (e: RuntimeException) {
                finish(e.message ?: "engine host bind failed")
            }
        }

        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            if (current !== this) return
            // BIND_AUTO_CREATE can deliver a replacement Binder. A session
            // must never send its original START twice.
            if (startSent) {
                if (binder !== service && binder?.isBinderAlive == false) dead()
                return
            }
            main.removeCallbacks(bindTimeout)
            binder = service
            val peer = Messenger(service)
            remote = peer
            try {
                service.linkToDeath(death, 0)
                val start = Message.obtain(null, Host.START).apply {
                    replyTo = inbox
                    data = Bundle(req.args).apply { putString(Host.SID, id) }
                }
                peer.send(start)
                startSent = true
                Logs.i("[tsubasa] START session=$id")
            } catch (e: RemoteException) {
                // linkToDeath failed, the Binder died, or the START parcel
                // was rejected (e.g. TransactionTooLargeException).
                finish(e.message ?: "engine host START failed")
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            if (current !== this) return
            if (!startSent || binder?.isBinderAlive == false) dead()
            // Otherwise the death recipient remains installed.
        }

        override fun onNullBinding(name: ComponentName) {
            if (current === this && !startSent) finish("engine host returned null Binder")
        }

        override fun onBindingDied(name: ComponentName) {
            if (current !== this) return
            if (!startSent || binder?.isBinderAlive == false) {
                dead()
            } else {
                failure = "engine service binding died"
                sendStop()
            }
        }

        fun close() {
            if (closing) return
            closing = true
            if (!startSent) {
                finish(null)
            } else {
                sendStop()
                main.postDelayed(slowStop, 4000)
            }
        }

        fun sendStop() {
            try {
                remote?.send(Message.obtain(null, Host.STOP).apply {
                    data = Bundle().apply { putString(Host.SID, id) }
                })
                Logs.i("[tsubasa] STOP session=$id")
            } catch (e: RemoteException) {
                Logs.w("[tsubasa] STOP session=$id: ${e.javaClass.simpleName}")
                if (binder?.isBinderAlive == false) dead()
            }
        }

        fun dead() {
            if (current !== this) return
            Logs.i("[tsubasa] host dead session=$id closing=$closing")
            finish(if (closing) null else failure ?: "tsubasa engine process exited")
        }

        fun finish(error: String?) {
            if (current !== this) return
            current = null
            main.removeCallbacks(bindTimeout)
            main.removeCallbacks(slowStop)
            binder?.let { runCatching { it.unlinkToDeath(death, 0) } }
            if (bound) runCatching { req.ctx.unbindService(this) }
            binder = null
            remote = null
            bound = false
            try {
                if (!closing && error != null) {
                    Logs.w("[tsubasa] session=$id: $error")
                    try {
                        req.onState("error: $error")
                    } finally {
                        req.onExit?.invoke(error)
                    }
                }
            } finally {
                pump()
            }
        }
    }
}
