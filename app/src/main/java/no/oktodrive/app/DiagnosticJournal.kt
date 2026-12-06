package no.oktodrive.app

import android.content.Context
import java.io.File
import java.time.Instant
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

internal object DiagnosticJournal {
    private val worker = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(4096), ThreadPoolExecutor.DiscardOldestPolicy())
    private val processSession = java.util.UUID.randomUUID().toString()
    private const val LIMIT = 2_000_000L
    fun write(context: Context, message: String) {
        val app = context.applicationContext
        val line = "${Instant.now()} v${BuildConfig.VERSION_NAME} build=${BuildConfig.VERSION_CODE} appSession=$processSession " + message.replace(Regex("[\\r\\n]"), " ").take(1000) + "\n"
        worker.execute {
            runCatching {
                val file = File(app.noBackupFilesDir, "ts-diagnostics.log")
                val previous = File(app.noBackupFilesDir, "ts-diagnostics.previous.log")
                if (file.length() >= LIMIT) {
                    previous.delete()
                    if (!file.renameTo(previous)) file.delete()
                }
                file.appendText(line, Charsets.UTF_8)
                runCatching { RemoteDiagnostics.append(app, line) }
            }
        }
    }
    // Queue upload after all preceding journal writes, not before them.
    fun requestUpload(context: Context) {
        val app = context.applicationContext
        worker.execute { RemoteDiagnostics.request(app) }
    }
    @Synchronized fun installCrashHandler(context: Context) {
        if (crashInstalled) return
        crashInstalled = true
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val line = "${Instant.now()} v${BuildConfig.VERSION_NAME} CRASH type=${error.javaClass.name} stack=${error.stackTrace.take(12).joinToString(" | ")}\n"
                File(app.noBackupFilesDir, "ts-crash.pending").appendText(line)
            }
            previous?.uncaughtException(thread, error) ?: android.os.Process.killProcess(android.os.Process.myPid())
        }
        val pending = File(app.noBackupFilesDir, "ts-crash.pending")
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val tick = java.util.concurrent.atomic.AtomicLong(android.os.SystemClock.elapsedRealtime())
        main.post(object : Runnable { override fun run() { tick.set(android.os.SystemClock.elapsedRealtime()); main.postDelayed(this, 1000L) } })
        val watchdog = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
        val flagged = java.util.concurrent.atomic.AtomicBoolean(false)
        watchdog.scheduleWithFixedDelay({
            val delay = android.os.SystemClock.elapsedRealtime() - tick.get()
            if (delay > 15000L && flagged.compareAndSet(false, true)) {
                write(app, "UI_STALL delayMs=$delay")
                requestUpload(app)
            } else if (delay < 3000L && flagged.compareAndSet(true, false)) { write(app, "UI_STALL recovered"); requestUpload(app) }
        }, 10, 10, TimeUnit.SECONDS)
        if (pending.exists()) {
            worker.execute {
                runCatching {
                    val report = pending.readText()
                    File(app.noBackupFilesDir, "ts-diagnostics.log").appendText(report)
                    RemoteDiagnostics.append(app, report)
                    pending.delete()
                }
                RemoteDiagnostics.request(app)
            }
        }
    }
    private var crashInstalled = false
    fun read(context: Context): String = listOf("ts-diagnostics.previous.log", "ts-diagnostics.log")
        .joinToString("\n") { name -> runCatching { File(context.noBackupFilesDir, name).readText() }.getOrDefault("") }
}
