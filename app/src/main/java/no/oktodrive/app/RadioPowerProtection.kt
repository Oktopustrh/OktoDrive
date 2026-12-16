package no.oktodrive.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock

/** Only the active foreground radio owns these locks; no screen lock or microphone recording. */
internal class RadioPowerProtection(context: Context, private val log: (String) -> Unit) : AutoCloseable {
    private val power = context.applicationContext.getSystemService(PowerManager::class.java)
    private val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    private var cpu: PowerManager.WakeLock? = null
    private var network: WifiManager.WifiLock? = null
    private var renewedAt = 0L
    private var lastSummary = ""
    private var previousElapsed = SystemClock.elapsedRealtime()
    private var previousUptime = SystemClock.uptimeMillis()
    internal val cpuHeld: Boolean get() = cpu?.isHeld == true

    @Suppress("DEPRECATION")
    fun update(connected: Boolean, enabled: Boolean) {
        val elapsed = SystemClock.elapsedRealtime()
        val uptime = SystemClock.uptimeMillis()
        val suspended = (elapsed - previousElapsed) - (uptime - previousUptime)
        if (connected && suspended > 200) log("RADIO_POWER cpuSuspendDetectedMs=$suspended")
        previousElapsed = elapsed; previousUptime = uptime
        val wanted = connected && enabled
        val wifiConnected = connectivity.activeNetwork?.let { connectivity.getNetworkCapabilities(it) }
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        runCatching {
            if (wanted) {
                val lock = cpu ?: power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OktoDrive:RadioCpu")
                    .apply { setReferenceCounted(false) }.also { cpu = it }
                if (!lock.isHeld || elapsed - renewedAt >= 300000L) {
                    lock.acquire(600000L)
                    renewedAt = elapsed
                }
                if (wifiConnected) {
                    val wifiLock = network ?: wifi.createWifiLock(
                        if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        else WifiManager.WIFI_MODE_FULL_HIGH_PERF, "OktoDrive:RadioWifi")
                        .apply { setReferenceCounted(false) }.also { network = it }
                    if (!wifiLock.isHeld) wifiLock.acquire()
                } else releaseWifi()
            } else releaseLocks()
        }.onFailure { log("RADIO_POWER protectionFailed=${it.javaClass.simpleName}") }
        val summary = "requested=$wanted cpuHeld=$cpuHeld wifiRequested=${network?.isHeld == true} " +
            "wifiConnected=$wifiConnected interactive=${power.isInteractive} powerSave=${power.isPowerSaveMode} " +
            "deviceIdle=${power.isDeviceIdleMode} android=${Build.VERSION.SDK_INT}"
        if (summary != lastSummary) { lastSummary = summary; log("RADIO_POWER $summary") }
    }
    private fun releaseWifi() { network?.let { if (it.isHeld) it.release() } }
    private fun releaseLocks() {
        try { releaseWifi() } finally { cpu?.let { if (it.isHeld) it.release() } }
    }
    override fun close() {
        runCatching { releaseLocks() }.onFailure { log("RADIO_POWER releaseFailed=${it.javaClass.simpleName}") }
        log("RADIO_POWER stopped cpuHeld=$cpuHeld wifiRequested=${network?.isHeld == true}")
    }
}
