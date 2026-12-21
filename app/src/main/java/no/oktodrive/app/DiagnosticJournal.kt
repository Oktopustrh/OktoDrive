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
    private const val ISSUE_LIMIT = 8_000_000L
    private const val ISSUE_FILES = 8
    private val lineBreaks = Regex("[\\r\\n]")
    // Owned exclusively by the journal worker. No audio buffers or PCM are retained.
    private data class History(val at: Long, val line: String)
    private val history = java.util.ArrayDeque<History>()
    private const val HISTORY_CHARS = 262144
    private const val HISTORY_MS = 150000L
    private var historyChars = 0
    private var historyDropped = 0L
    private var lastAutomaticCapture = -300000L
    private fun remember(at: Long, line: String) {
        history.addLast(History(at, line))
        historyChars += line.length
        while (history.isNotEmpty() &&
            (historyChars > HISTORY_CHARS || at - history.peekFirst().at > HISTORY_MS)) {
            historyChars -= history.removeFirst().line.length
            historyDropped++
        }
    }
    private fun routine(message: String): Boolean {
        // The connection adds a session prefix to audio diagnostic messages.
        val body = if (message.startsWith("session=")) message.substringAfter(": ", message) else message
        return listOf("RX packet=", "TX Opus frames handed", "RX_TIMING ", "TX_TIMING ",
            "TX_STAGES ", "TX level ", "RX level ",
            "RX stats ", "RX simultaneousSpeakers=").any { body.startsWith(it) } ||
            (body.startsWith("RX_STREAM ") && body.contains("reason=periodic") && body.contains("decodeErrors=0"))
    }
    private fun automaticTrigger(message: String): Boolean =
        message.contains("queue overflow", ignoreCase = true) ||
        message.contains("PTT rejected") || message.contains("RX AudioTrack stalled") ||
        message.contains("UI_STALL delayMs=") || message.contains("TX_ENCODER_ASSERTION") ||
        message.contains("TX_ENCODER_FATAL")
    fun write(context: Context, message: String) {
        val app = context.applicationContext
        val utc = System.currentTimeMillis()
        val mono = android.os.SystemClock.elapsedRealtime()
        worker.execute {
            runCatching {
                val line = "${Instant.ofEpochMilli(utc)} v${BuildConfig.VERSION_NAME} build=${BuildConfig.VERSION_CODE} appSession=$processSession monoMs=$mono " + message.take(1000).replace(lineBreaks, " ") + "\n"
                remember(utc, line)
                if (automaticTrigger(message) && mono - lastAutomaticCapture >= 300000L) {
                    lastAutomaticCapture = mono
                    captureIssue(app, java.util.UUID.randomUUID().toString(), utc, "", "automatic", false) {}
                }
                if (routine(message)) return@execute
                val file = File(app.noBackupFilesDir, "ts-diagnostics.log")
                val previous = File(app.noBackupFilesDir, "ts-diagnostics.previous.log")
                if (file.length() >= LIMIT) {
                    previous.delete()
                    if (!file.renameTo(previous)) file.delete()
                }
                file.appendText(line, Charsets.UTF_8)
                val critical = message.contains("TX_ENCODER_ASSERTION") || message.contains("TX_ENCODER_FATAL") ||
                    message.contains("TX_ENCODER_RECOVERED") || message.contains("LOG_EXPORT_UNAVAILABLE")
                runCatching { RemoteDiagnostics.append(app, line, critical = critical) }.onFailure { failures.incrementAndGet() }
            }.onFailure { failures.incrementAndGet() }
        }
    }
    private val markerTimer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
    private val scheduledIssueWindows = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    fun markIssue(context: Context, name: String, complete: (Boolean) -> Unit) {
        val app = context.applicationContext
        val at = System.currentTimeMillis()
        val id = java.util.UUID.randomUUID().toString()
        val safeName = name.replace(Regex("[\\r\\n]"), " ").take(80)
        RadioService.session?.client?.logIssueSpeaker()
        captureIssue(app, id, at, safeName, "origin", coordinate = true, complete = complete)
    }
    fun markPeerIssue(context: Context, id: String, at: Long, complete: (Boolean) -> Unit) {
        val now = System.currentTimeMillis()
        if (!Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}").matches(id) ||
            at !in (now - 120000L)..(now + 5000L) || scheduledIssueWindows.size >= 32) {
            complete(false)
            return
        }
        captureIssue(context.applicationContext, id, at, "", "receiver", false, complete)
    }
    private fun captureIssue(app: Context, id: String, at: Long, safeName: String,
                             role: String, coordinate: Boolean, complete: (Boolean) -> Unit) {
        markerTimer.execute {
            val marker = File(app.noBackupFilesDir, "issue-marker-$id.log")
            val existing = marker.exists()
            if (existing) {
                complete(true)
                val text = runCatching { marker.readText() }.getOrNull()
                val storedAt = text?.substringBefore(' ')?.let {
                    runCatching { Instant.parse(it).toEpochMilli() }.getOrNull()
                }
                if (storedAt != null) scheduleIssueWindow(app, id, storedAt,
                    text.orEmpty().substringAfter(" role=", role).substringBefore(' '))
                return@execute
            }
            val mono = android.os.SystemClock.elapsedRealtime()
            val line = "${Instant.ofEpochMilli(at)} v${BuildConfig.VERSION_NAME} build=${BuildConfig.VERSION_CODE} appSession=$processSession monoMs=$mono ISSUE_MARK id=$id role=$role${if (safeName.isEmpty()) "" else " name=$safeName"} model=${android.os.Build.MODEL} windowBeforeMs=60000 windowAfterMs=60000\n"
            val saved = runCatching {
                FileOutputStream(marker).use { it.write(line.toByteArray(Charsets.UTF_8)); it.fd.sync() }
                pruneIssueStorage(app)
                true
            }.getOrDefault(false)
            complete(saved)
            if (saved) {
                runCatching { RemoteDiagnostics.append(app, line, critical = true) }
                write(app, "ISSUE_MARK id=$id role=$role markedUtc=${Instant.ofEpochMilli(at)} markedMonoMs=$mono")
                if (coordinate) RadioService.session?.client?.coordinateDiagnosticIssue(id, at)
                requestUpload(app)
                scheduleIssueWindow(app, id, at, role)
            }
        }
    }
    private fun scheduleIssueWindow(app: Context, id: String, at: Long, role: String) {
        if (File(app.noBackupFilesDir, "issue-window-$id.log").exists() || !scheduledIssueWindows.add(id)) return
        val delay = (at + 60000L - System.currentTimeMillis()).coerceIn(0L, 120000L)
        markerTimer.schedule({
            worker.execute {
                try {
                    saveIssueWindow(app, id, at)
                    write(app, "ISSUE_WINDOW_END id=$id role=$role markedUtc=${Instant.ofEpochMilli(at)}")
                    requestUpload(app)
                } finally {
                    scheduledIssueWindows.remove(id)
                }
            }
        }, delay, TimeUnit.MILLISECONDS)
    }
    // Capture the actual rolling journal window independently of ordinary remote upload.
    private fun saveIssueWindow(app: Context, id: String, at: Long) {
        val first = at - 60000L
        val last = at + 60000L
        val destination = File(app.noBackupFilesDir, "issue-window-$id.log")
        val temporary = File(app.noBackupFilesDir, "issue-window-$id.tmp")
        runCatching {
            val diskLines = readDisk(app).lineSequence().filter { line ->
                val time = runCatching { Instant.parse(line.substringBefore(' ')).toEpochMilli() }.getOrNull()
                time != null && time in first..last
            }.toList()
            val memoryLines = history.filter { it.at in first..last }.map { it.line.trimEnd('\n') }
            val snapshot = (diskLines + memoryLines).distinct().sortedBy { it.substringBefore(' ') }
                .joinToString("\n", postfix = "\n")
            FileOutputStream(temporary).use {
                it.write(snapshot.toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            check(temporary.renameTo(destination))
            pruneIssueStorage(app)
            write(app, "ISSUE_WINDOW_SAVED id=$id bytes=${destination.length()} from=${Instant.ofEpochMilli(first)} to=${Instant.ofEpochMilli(last)}")
        }.onFailure {
            temporary.delete()
            write(app, "ISSUE_WINDOW_FAILED id=$id type=${it.javaClass.simpleName}")
        }
    }
    private fun pruneIssueStorage(app: Context) {
        fun prune(prefix: String, suffix: String) {
            val files = app.noBackupFilesDir.listFiles { file ->
                file.name.startsWith(prefix) && file.name.endsWith(suffix)
            }?.toList().orEmpty()
            DiagnosticIssueRetention.prune(files, ISSUE_FILES, ISSUE_LIMIT)
        }
        prune("issue-marker-", ".log")
        prune("issue-window-", ".log")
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
        recoverIssueWindows(app)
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
    private fun recoverIssueWindows(app: Context) {
        app.noBackupFilesDir.listFiles { file ->
            file.name.startsWith("issue-marker-") && file.name.endsWith(".log")
        }?.forEach { marker ->
            val text = runCatching { marker.readText() }.getOrNull() ?: return@forEach
            val id = marker.name.removePrefix("issue-marker-").removeSuffix(".log")
            val role = text.substringAfter(" role=", "recovered ").substringBefore(' ')
            val at = runCatching { Instant.parse(text.substringBefore(' ')).toEpochMilli() }.getOrNull()
            if (at != null) scheduleIssueWindow(app, id, at, role)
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
    private fun readDisk(context: Context): String = listOf("ts-diagnostics.previous.log", "ts-diagnostics.log")
        .joinToString("\n") { name -> runCatching { File(context.noBackupFilesDir, name).readText() }.getOrDefault("") }
    // Retained for crash-recovery instrumentation; never use the unbounded read on the UI thread.
    fun read(context: Context): String {
        check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper())
        return readDisk(context.applicationContext)
    }

    // Keep disk I/O, decoding and filtering off the activity thread. Never use
    // the journal writer here: a slow UI read must not hold up incoming events.
    val uiIo = java.util.concurrent.Executors.newSingleThreadExecutor()
    fun readPreview(context: Context, filter: String, complete: (String) -> Unit) {
        val app = context.applicationContext
        uiIo.execute {
            val start = android.os.SystemClock.elapsedRealtime()
            val (log, bytesRead) = runCatching {
                val result = StringBuilder()
                var bytes = 0
                for (name in listOf("ts-diagnostics.previous.log", "ts-diagnostics.log")) {
                    val file = File(app.noBackupFilesDir, name)
                    if (!file.isFile) continue
                    java.io.RandomAccessFile(file, "r").use { input ->
                        val size = input.length()
                        val startAt = (size - 65536L).coerceAtLeast(0L)
                        val buffer = ByteArray((size - startAt).toInt())
                        input.seek(startAt)
                        input.readFully(buffer)
                        bytes += buffer.size
                        val part = String(buffer, Charsets.UTF_8)
                        result.append(if (startAt > 0) part.substringAfter('\n', "") else part)
                        result.append('\n')
                    }
                }
                val filtered = result.lineSequence()
                    .filter { filter.isBlank() || it.contains(filter, ignoreCase = true) }
                    .joinToString("\n").trim()
                filtered.takeLast(28000) to bytes
            }.getOrDefault("" to 0)
            write(app, "LOG_PREVIEW bytesRead=$bytesRead chars=${log.length} elapsedMs=${android.os.SystemClock.elapsedRealtime() - start}")
            complete(log)
        }
    }

    // Called off the UI thread; preserve full retained export without reading it into memory.
    fun exportRetained(context: Context, filter: String, out: java.io.Writer) {
        for (name in listOf("ts-diagnostics.previous.log", "ts-diagnostics.log")) {
            val file = File(context.noBackupFilesDir, name)
            if (!file.isFile) continue
            file.useLines(Charsets.UTF_8) { lines ->
                lines.filter { filter.isBlank() || it.contains(filter, ignoreCase = true) }
                    .forEach { out.write(it); out.write("\n") }
            }
        }
    }

    fun reportHardware(context: Context) {
        val app = context.applicationContext
        uiIo.execute {
            val memory = android.app.ActivityManager.MemoryInfo()
            app.getSystemService(android.app.ActivityManager::class.java)?.getMemoryInfo(memory)
            val storage = android.os.StatFs(app.noBackupFilesDir.path)
            val hardware = android.os.Build.HARDWARE
            val soc = if (android.os.Build.VERSION.SDK_INT >= 31) android.os.Build.SOC_MODEL else hardware
            write(app, "DEVICE_DIAGNOSTIC maker=${android.os.Build.MANUFACTURER} model=${android.os.Build.MODEL} " +
                "android=${android.os.Build.VERSION.RELEASE} sdk=${android.os.Build.VERSION.SDK_INT} " +
                "brand=${android.os.Build.BRAND} board=${android.os.Build.BOARD} product=${android.os.Build.PRODUCT} device=${android.os.Build.DEVICE} fingerprint=${android.os.Build.FINGERPRINT} " +
                "firmware=${android.os.Build.DISPLAY} cpu=$soc abi=${android.os.Build.SUPPORTED_ABIS.firstOrNull()} " +
                "cores=${Runtime.getRuntime().availableProcessors()} ramMiB=${memory.totalMem / 1048576L} " +
                "storageMiB=${storage.totalBytes / 1048576L} freeMiB=${storage.availableBytes / 1048576L}")
        }
    }
}
