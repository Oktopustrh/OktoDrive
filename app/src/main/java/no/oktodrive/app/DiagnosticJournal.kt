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
    private const val LIMIT = 2_000_000L
    fun write(context: Context, message: String) {
        val app = context.applicationContext
        val line = "${Instant.now()} v${BuildConfig.VERSION_NAME} " + message.replace(Regex("[\\r\\n]"), " ").take(1000) + "\n"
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
    fun read(context: Context): String = listOf("ts-diagnostics.previous.log", "ts-diagnostics.log")
        .joinToString("\n") { name -> runCatching { File(context.noBackupFilesDir, name).readText() }.getOrDefault("") }
}
