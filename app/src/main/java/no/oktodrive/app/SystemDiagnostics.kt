package no.oktodrive.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Debug
import android.os.SystemClock
import android.os.PowerManager
import android.os.BatteryManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.telephony.TelephonyManager
import android.app.ActivityManager
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Low-rate technical snapshots, no location, identifiers, addresses or audio data. */
internal class SystemDiagnostics(private val context: Context) {
    private val worker=Executors.newSingleThreadScheduledExecutor()
    private var lastTime=0L; private var lastCpu=0L; private var lastTx=-1L; private var lastRx=-1L
    private var lastNetwork=""
    private var lastReport = -300000L
    private var lastLowMemory = false
    private var lastThermal = "unavailable"
    private var peakCpu = 0
    private var minAvailableMemory = Long.MAX_VALUE
    private var peakBatteryTemp: Int? = null
    private fun safe(block: () -> Any?): String = runCatching { block()?.toString() ?: "unavailable" }.getOrDefault("unavailable")
    fun start() { worker.scheduleWithFixedDelay({ runCatching { sample() }.onFailure { DiagnosticJournal.write(context,"SYSTEM_DIAG error=${it.javaClass.simpleName}") } },0,10,TimeUnit.SECONDS) }
    fun close() { worker.shutdownNow() }
    // Called only after a runtime permission check; safe() also handles revoked permission.
    @android.annotation.SuppressLint("MissingPermission")
    private fun readDataNetworkType(tm: TelephonyManager): Int = tm.dataNetworkType
    private fun sample() {
        val t=SystemClock.elapsedRealtime(); val cpu=android.os.Process.getElapsedCpuTime()
        val uid=android.os.Process.myUid(); val tx=TrafficStats.getUidTxBytes(uid); val rx=TrafficStats.getUidRxBytes(uid)
        val dt=t-lastTime
        fun rate(cur:Long,prev:Long):String=if(lastTime>0 && dt>0 && prev>=0 && cur>=prev) ((cur-prev)*8000.0/dt).toLong().toString() else "unavailable"
        val cpuPct=if(lastTime>0 && dt>0) ((cpu-lastCpu)*100.0/dt).toInt().toString() else "unavailable"
        val runtime=Runtime.getRuntime()
        val am=context.getSystemService(ActivityManager::class.java)
        val mem=ActivityManager.MemoryInfo(); am.getMemoryInfo(mem)
        val pm=context.getSystemService(PowerManager::class.java)
        val batt=context.registerReceiver(null,IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val temp=batt?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE,Int.MIN_VALUE)?.takeIf { it!=Int.MIN_VALUE }
        val level=batt?.getIntExtra(BatteryManager.EXTRA_LEVEL,-1)
        val thermal=if(Build.VERSION.SDK_INT>=29) safe { pm.currentThermalStatus } else "unavailable"
        peakCpu = maxOf(peakCpu, cpuPct.toIntOrNull() ?: 0)
        minAvailableMemory = minOf(minAvailableMemory, mem.availMem)
        if (temp != null) peakBatteryTemp = maxOf(peakBatteryTemp ?: temp, temp)
        val periodic = t - lastReport >= 300000L
        val abnormal = mem.lowMemory != lastLowMemory || thermal != lastThermal
        if (periodic || abnormal) {
        DiagnosticJournal.write(context,"SYSTEM_DIAG schema=2 peakCpuPctOneCore=$peakCpu minAvailableMemory=$minAvailableMemory peakBatteryTempTenthsC=$peakBatteryTemp cpuPctOneCore=$cpuPct cpuMs=$cpu cores=${runtime.availableProcessors()} heapUsed=${runtime.totalMemory()-runtime.freeMemory()} heapMax=${runtime.maxMemory()} nativeHeap=${Debug.getNativeHeapAllocatedSize()} availMem=${mem.availMem} lowMem=${mem.lowMemory} batteryLevel=$level batteryTempTenthsC=$temp thermalStatus=$thermal powerSave=${pm.isPowerSaveMode} idle=${pm.isDeviceIdleMode} ${DiagnosticJournal.counters()}")
        DiagnosticJournal.write(context,"UID_TRAFFIC scope=all_app_traffic_including_logs txBytes=$tx rxBytes=$rx txBitsPerSec=${rate(tx,lastTx)} rxBitsPerSec=${rate(rx,lastRx)} windowMs=$dt")
        if (periodic) {
            lastReport = t
            peakCpu = 0
            minAvailableMemory = Long.MAX_VALUE
            peakBatteryTemp = null
        }
        }
        lastLowMemory = mem.lowMemory
        lastThermal = thermal
        val cm=context.getSystemService(ConnectivityManager::class.java)
        val caps=cm.getNetworkCapabilities(cm.activeNetwork)
        val transport=when { caps==null -> "none"; caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)->"wifi"; caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)->"cellular"; caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)->"ethernet"; else->"other" }
        val tm=context.getSystemService(TelephonyManager::class.java)
        val phonePermission = context.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val basicPermission = Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission("android.permission.READ_BASIC_PHONE_STATE") == android.content.pm.PackageManager.PERMISSION_GRANTED
        val rat=safe { if(phonePermission || basicPermission) readDataNetworkType(tm) else null }
        val signal=if(Build.VERSION.SDK_INT>=28) safe { tm.signalStrength?.level } else "unavailable"
        val dbm=if(Build.VERSION.SDK_INT>=29) safe { tm.signalStrength?.cellSignalStrengths?.joinToString(",") { it.dbm.toString() } } else "unavailable"
        val capSignal=if(Build.VERSION.SDK_INT>=29) safe { caps?.signalStrength?.takeIf { it!=Int.MIN_VALUE } } else "unavailable"
        val state="transport=$transport rat=$rat validated=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)} metered=${cm.isActiveNetworkMetered}"
        if (periodic || state != lastNetwork) DiagnosticJournal.write(context,"NETWORK_DIAG $state signalLevel=$signal cellularDbm=$dbm capabilitySignal=$capSignal linkDownEstimateKbps=${caps?.linkDownstreamBandwidthKbps} linkUpEstimateKbps=${caps?.linkUpstreamBandwidthKbps} changed=${state!=lastNetwork}")
        lastNetwork=state; lastTime=t; lastCpu=cpu; lastTx=tx; lastRx=rx
    }
}
