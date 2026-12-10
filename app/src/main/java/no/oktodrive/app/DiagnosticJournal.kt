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
    private val markerTimer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
    fun markIssue(context: Context, name: String, complete: (Boolean) -> Unit) {
        val app = context.applicationContext
        val at = System.currentTimeMillis()
        val mono = android.os.SystemClock.elapsedRealtime()
        val id = java.util.UUID.randomUUID().toString()
        val safeName = name.replace(Regex("[\\r\\n]"), " ").take(80)
        val line = "${Instant.ofEpochMilli(at)} v${BuildConfig.VERSION_NAME} build=${BuildConfig.VERSION_CODE} appSession=$processSession monoMs=$mono ISSUE_MARK id=$id name=$safeName model=${android.os.Build.MODEL} windowBeforeMs=60000 windowAfterMs=60000\n"
        markerTimer.execute {
            val saved = runCatching {
                val f = File(app.noBackupFilesDir, "issue-marker-$id.log")
                FileOutputStream(f).use { it.write(line.toByteArray(Charsets.UTF_8)); it.fd.sync() }
                true
            }.getOrDefault(false)
            complete(saved)
            if (saved) {
                runCatching { RemoteDiagnostics.append(app, line, critical = true) }
                write(app, "ISSUE_MARK id=$id markedUtc=${Instant.ofEpochMilli(at)} markedMonoMs=$mono")
                requestUpload(app)
                markerTimer.schedule({
                    saveIssueWindow(app, id, at)
                    write(app, "ISSUE_WINDOW_END id=$id markedUtc=${Instant.ofEpochMilli(at)}")
                    requestUpload(app)
                }, 60, TimeUnit.SECONDS)
            }
        }
    }
    // Capture the actual rolling journal window independently of ordinary remote upload.
    private fun saveIssueWindow(app: Context, id: String, at: Long) {
        val first = at - 60000L
        val last = at + 60000L
        val destination = File(app.noBackupFilesDir, "issue-window-$id.log")
        val temporary = File(app.noBackupFilesDir, "issue-window-$id.tmp")
        runCatching {
            val snapshot = read(app).lineSequence().filter { line ->
                val time = runCatching { Instant.parse(line.substringBefore(' ')).toEpochMilli() }.getOrNull()
                time != null && time in first..last
            }.joinToString("\n", postfix = "\n")
            FileOutputStream(temporary).use {
                it.write(snapshot.toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            check(temporary.renameTo(destination))
            write(app, "ISSUE_WINDOW_SAVED id=$id bytes=${destination.length()} from=${Instant.ofEpochMilli(first)} to=${Instant.ofEpochMilli(last)}")
        }.onFailure {
            temporary.delete()
            write(app, "ISSUE_WINDOW_FAILED id=$id type=${it.javaClass.simpleName}")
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
