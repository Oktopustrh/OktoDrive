package no.oktodrive.app

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.util.AtomicFile
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import org.json.JSONObject
import xcrash.XCrash

/** Persist first; recover on next process start, then use the existing private upload queue. */
internal object CrashReports {
    private var previous: JSONObject? = null
    private var current: JSONObject? = null
    private fun marker(c: Context) = AtomicFile(File(c.noBackupFilesDir, "ts-process-state.json"))
    private fun nativeDir(c: Context) = File(c.noBackupFilesDir, "native-crashes")

    @Synchronized fun start(c: Context, session: String) {
        previous = runCatching { JSONObject(String(marker(c).readFully(), Charsets.UTF_8)) }.getOrNull()
        current = JSONObject().put("session", session).put("pid", Process.myPid())
            .put("started", System.currentTimeMillis()).put("version", BuildConfig.VERSION_NAME)
            .put("build", BuildConfig.VERSION_CODE).put("model", Build.MODEL).put("cleanExit", false)
        saveMarker(c)
        // xCrash 3.1 supports Android 7-era radios through Android 12. On newer phones
        // use platform exit reasons; do not install legacy signal handlers there.
        if (Build.VERSION.SDK_INT <= 32) {
            runCatching {
                val result = XCrash.init(c, XCrash.InitParameters()
                    .setAppVersion("${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                    .setLogDir(nativeDir(c).absolutePath)
                    .disableJavaCrashHandler().disableAnrCrashHandler()
                    .enableNativeCrashHandler().setNativeRethrow(true)
                    .setNativeLogCountMax(10).setPlaceholderCountMax(0)
                    .setNativeLogcatSystemLines(0).setNativeLogcatEventsLines(0).setNativeLogcatMainLines(0)
                    .setNativeDumpFds(false).setNativeDumpNetwork(false).setNativeDumpMap(false)
                    .setNativeDumpAllThreads(false))
                DiagnosticJournal.write(c, "CRASH_CAPTURE nativeInit=$result android=${Build.VERSION.SDK_INT}")
            }.onFailure { DiagnosticJournal.write(c, "CRASH_CAPTURE nativeInitFailed=${it.javaClass.simpleName}") }
        } else {
            DiagnosticJournal.write(c, "CRASH_CAPTURE nativeSource=AndroidProcessExitInfo")
        }
    }
    private fun saveMarker(c: Context) {
        val file = marker(c)
        var stream: FileOutputStream? = null
        try {
            stream = file.startWrite()
            stream.write(current.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            DiagnosticJournal.write(c, "CRASH_CAPTURE markerWriteFailed=${e.javaClass.simpleName}")
        }
    }
    @Synchronized fun active(c: Context) {
        if (current?.optBoolean("cleanExit") == true) {
            current?.put("cleanExit", false)
            saveMarker(c)
        }
    }
    @Synchronized fun cleanExit(c: Context) {
        current?.put("cleanExit", true)
        saveMarker(c)
    }
    fun recordJava(c: Context, thread: Thread, error: Throwable) {
        val meta = "${Instant.now()} v${BuildConfig.VERSION_NAME} build=${BuildConfig.VERSION_CODE} model=${Build.MODEL} appSession=${current?.optString("session")} "
        FileOutputStream(File(c.noBackupFilesDir, "ts-crash.pending"), true).use {
            it.write((meta + CrashReportText.java(thread.name, error)).toByteArray(Charsets.UTF_8))
            it.fd.sync()
        }
    }
    /** Called only by the journal's serial worker. A failed import leaves source files intact. */
    fun recover(c: Context) {
        var confirmed = false
        val javaPending = File(c.noBackupFilesDir, "ts-crash.pending")
        if (javaPending.exists()) {
            runCatching {
                val text = readBounded(javaPending, 48000)
                check(DiagnosticJournal.persistRecovered(c, text))
                check(javaPending.delete())
                confirmed = true
            }.onFailure { DiagnosticJournal.write(c, "CRASH_RECOVERY javaRetry=${it.javaClass.simpleName}") }
        }
        nativeDir(c).listFiles()?.filter { it.name.endsWith(".native.xcrash") }?.take(10)?.forEach { file ->
            runCatching {
                val text = readBounded(file, 128000)
                val id = java.security.MessageDigest.getInstance("SHA-256").digest(file.name.toByteArray())
                    .take(8).joinToString("") { "%02x".format(it.toInt() and 255) }
                check(DiagnosticJournal.persistRecovered(c, "CRASH_RECOVERED reportId=$id model=${Build.MODEL}\n" + CrashReportText.native(text)))
                check(file.delete())
                confirmed = true
            }.onFailure { DiagnosticJournal.write(c, "CRASH_RECOVERY nativeRetry=${it.javaClass.simpleName}") }
        }
        val old = previous ?: return
        if (old.optBoolean("cleanExit")) return
        val detail = "previousVersion=${old.optString("version")} previousBuild=${old.optInt("build")} previousSession=${old.optString("session")} previousPid=${old.optInt("pid")} started=${old.optLong("started")} model=${old.optString("model")}"
        val reason = if (Build.VERSION.SDK_INT >= 30) systemExit(c, old) else null
        if (reason != null) DiagnosticJournal.persistRecovered(c, "PROCESS_EXIT $detail $reason\n")
        else if (!confirmed) DiagnosticJournal.persistRecovered(c,
            "PROCESS_STOP_UNCONFIRMED $detail cause=unknown possible=system_stop,reboot,power_loss,crash\n")
        previous = null
    }
    private fun readBounded(file: File, limit: Int): String = file.bufferedReader().use { reader ->
        val chars = CharArray(limit)
        var length = 0
        while (length < chars.size) {
            val n = reader.read(chars, length, chars.size - length)
            if (n < 0) break
            length += n
        }
        String(chars, 0, length)
    }
    @android.annotation.TargetApi(30)
    private fun systemExit(c: Context, old: JSONObject): String? = runCatching {
        c.getSystemService(ActivityManager::class.java)
            .getHistoricalProcessExitReasons(c.packageName, old.optInt("pid"), 8)
            .firstOrNull { it.timestamp >= old.optLong("started") && it.processName == c.packageName }
            ?.let { "reason=${it.reason} status=${it.status} timestamp=${it.timestamp} importance=${it.importance}" }
    }.getOrNull()
}
