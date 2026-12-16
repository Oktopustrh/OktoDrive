package no.oktodrive.app

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal object StartupDiagnostics {

    fun collect(context: Context): JSONObject {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo().also { info -> activityManager?.getMemoryInfo(info) }
        val storage = StatFs(context.filesDir.absolutePath)

        return JSONObject().apply {
            put("captured_at_ms", System.currentTimeMillis())
            put("device", JSONObject().apply {
                put("manufacturer", Build.MANUFACTURER.orUnknown())
                put("model", Build.MODEL.orUnknown())
                put("brand", Build.BRAND.orUnknown())
                put("device", Build.DEVICE.orUnknown())
                put("product", Build.PRODUCT.orUnknown())
                put("board", Build.BOARD.orUnknown())
                put("hardware", Build.HARDWARE.orUnknown())
                put("fingerprint", Build.FINGERPRINT.orUnknown())
            })
            put("android", JSONObject().apply {
                put("release", Build.VERSION.RELEASE.orUnknown())
                put("api", Build.VERSION.SDK_INT)
                put("abis", JSONArray(Build.SUPPORTED_ABIS.toList()))
                put("firmware", Build.DISPLAY.orUnknown())
            })
            put("soc", JSONObject().apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    put("model", Build.SOC_MODEL.orUnknown())
                    put("manufacturer", Build.SOC_MANUFACTURER.orUnknown())
                } else {
                    put("model", Build.HARDWARE.orUnknown())
                    put("manufacturer", "unknown")
                }
            })
            put("cpu", JSONObject().apply {
                val cores = Runtime.getRuntime().availableProcessors()
                put("cores", if (cores > 0) cores else "unknown")
                put("freq_hz", cpuFrequencies())
            })
            put("memory", JSONObject().apply {
                put("total_bytes", memoryInfo.totalMem)
                put("available_bytes", memoryInfo.availMem)
                put("low_memory", memoryInfo.lowMemory)
            })
            put("storage", JSONObject().apply {
                put("path", context.filesDir.absolutePath)
                put("total_bytes", storage.blockCountLong * storage.blockSizeLong)
                put("available_bytes", storage.availableBlocksLong * storage.blockSizeLong)
            })
        }
    }

    private fun cpuFrequencies(): JSONObject {
        val result = JSONObject()
        val cpuDir = File("/sys/devices/system/cpu")
        val entries = cpuDir.listFiles().orEmpty()
            .filter { it.isDirectory && it.name.startsWith("cpu") && it.name.drop(3).all(Char::isDigit) }
            .sortedBy { it.name }

        if (entries.isEmpty()) {
            result.put("unknown", "unknown")
            return result
        }

        entries.forEach { cpu ->
            val maxPath = File(cpu, "cpufreq/cpuinfo_max_freq")
            val minPath = File(cpu, "cpufreq/cpuinfo_min_freq")
            val max = maxPath.readTextSafe()?.trim()?.toLongOrNull()?.times(1000)
            val min = minPath.readTextSafe()?.trim()?.toLongOrNull()?.times(1000)
            result.put(cpu.name, JSONObject().apply {
                put("min_hz", min ?: "unknown")
                put("max_hz", max ?: "unknown")
            })
        }

        return result
    }

    private fun String?.orUnknown(): String = if (this.isNullOrBlank()) "unknown" else this

    private fun File.readTextSafe(): String? = try {
        if (!exists() || !canRead()) null else readText()
    } catch (_: Exception) {
        null
    }
}
