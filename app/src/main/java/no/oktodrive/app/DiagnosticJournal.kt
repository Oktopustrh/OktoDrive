package no.oktodrive.app

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

internal object DiagnosticJournal {
    private val discarded = java.util.concurrent.atomic.AtomicLong()
    private val failures = java.util.concurrent.atomic.AtomicLong()
    private val worker = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(4096), java.util.concurrent.RejectedExecutionHandler { task, pool ->
            if (!pool.isShutdown) { if (pool.queue.poll()!=null) discarded.incrementAndGet(); if (!pool.queue.offer(task)) discarded.incrementAndGet() }
            else discarded.incrementAndGet()
        })
    private val processSession = java.util.UUID.randomUUID().toString()
    private const val LIMIT = 2_000_000L
    fun write(context: Context, message: String) {
        val app = context.applicationContext
        val line = "${Instant.now()} v${BuildConfig.VERSION_NAME} build=${BuildConfig.VERSION_CODE} appSession=$processSession monoMs=${android.os.SystemClock.elapsedRealtime()} " + message.replace(Regex("[\\r\\n]"), " ").take(1000) + "\n"
        worker.execute {
            runCatching {
                val file = File(app.noBackupFilesDir, "ts-diagnostics.log")
                val previous = File(app.noBackupFilesDir, "ts-diagnostics.previous.log")
                if (file.length() >= LIMIT) {
                    previous.delete()
                    if (!file.renameTo(previous)) file.delete()
                }
                file.appendText(line, Charsets.UTF_8)
                runCatching { RemoteDiagnostics.append(app, line) }.onFailure { failures.incrementAndGet() }
            }.onFailure { failures.incrementAndGet() }
        }
    }
    fun counters(): String = "journalQueue=${worker.queue.size} journalCapacity=4096 journalDiscarded=${discarded.get()} journalWriteFailures=${failures.get()}"
    // Queue upload after all preceding journal writes, not before them.
    fun requestUpload(context: Context) {
        val app = context.applicationContext
        worker.execute { RemoteDiagnostics.request(app) }
    }
    @Synchronized fun installCrashHandler(context: Context) {
        if (crashInstalled) return
        crashInstalled = true
        val app = context.applicationContext
        CrashReports.start(app, processSession)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { CrashReports.recordJava(app, thread, error) }
            previous?.uncaughtException(thread, error) ?: android.os.Process.killProcess(android.os.Process.myPid())
        }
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
        worker.execute {
            runCatching { CrashReports.recover(app) }
            RemoteDiagnostics.request(app)
        }
    }
    internal fun persistRecovered(context: Context, text: String): Boolean = runCatching {
        val app = context.applicationContext
        val id = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .take(8).joinToString("") { "%02x".format(it.toInt() and 255) }
        val report = text.lineSequence().filter { it.isNotBlank() }.joinToString("\n", postfix="\n") {
            "${Instant.now()} v${BuildConfig.VERSION_NAME} build=${BuildConfig.VERSION_CODE} recoveredReport=$id ${it.take(1000)}"
        }
        FileOutputStream(File(app.noBackupFilesDir, "ts-diagnostics.log"), true).use {
            it.write(report.toByteArray(Charsets.UTF_8)); it.fd.sync()
        }
        RemoteDiagnostics.append(app, report, critical = true)
        true
    }.getOrDefault(false)
    private var crashInstalled = false
    fun read(context: Context): String = listOf("ts-diagnostics.previous.log", "ts-diagnostics.log")
        .joinToString("\n") { name -> runCatching { File(context.noBackupFilesDir, name).readText() }.getOrDefault("") }
}
