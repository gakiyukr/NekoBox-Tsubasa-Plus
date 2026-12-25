package io.nekohasekai.sagernet.bg.proto

import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import io.nekohasekai.sagernet.aidl.SpeedDisplayData
import io.nekohasekai.sagernet.aidl.TrafficData
import io.nekohasekai.sagernet.database.DataStore

// Owned by ProxyInstance. Construct, sample and retire under its instance lock.
internal class TsubasaTrafficSession(private val id: Long) {
    private val uid = Process.myUid()
    private var tx = TrafficStats.getUidTxBytes(uid)
    private var rx = TrafficStats.getUidRxBytes(uid)
    private var time = SystemClock.elapsedRealtime()
    private var totalTx = 0L
    private var totalRx = 0L
    private var countedTx = 0L
    private var countedRx = 0L

    data class Sample(val speed: SpeedDisplayData, val delta: TrafficData?)

    private fun increment(before: Long, after: Long): Long =
        if (before >= 0 && after >= before) after - before else 0L

    fun sample(): Sample {
        val nextTx = TrafficStats.getUidTxBytes(uid)
        val nextRx = TrafficStats.getUidRxBytes(uid)
        val now = SystemClock.elapsedRealtime()
        val ms = (now - time).coerceAtLeast(1L)
        val dt = increment(tx, nextTx)
        val dr = increment(rx, nextRx)
        tx = nextTx
        rx = nextRx
        time = now
        totalTx += dt
        totalRx += dr

        val delta = if (DataStore.profileTrafficStatistics) {
            countedTx += dt
            countedRx += dr
            TrafficData(id = id, tx = countedTx, rx = countedRx)
        } else null

        return Sample(
            SpeedDisplayData(
                dt * 1000 / ms, dr * 1000 / ms,
                0L, 0L, totalTx, totalRx
            ), delta
        )
    }
}
