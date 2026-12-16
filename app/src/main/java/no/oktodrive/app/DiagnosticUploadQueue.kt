package no.oktodrive.app

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPOutputStream

internal class DiagnosticUploadQueue(
    private val context: Context,
    private val prefs: SharedPreferences
) {

    data class Status(
        val pendingCount: Int,
        val pendingBytes: Long,
        val lastSuccessMs: Long,
        val lastHttpCode: Int,
        val lastFailure: String,
        val stageWriteMs: Long,
        val stageCompressMs: Long,
        val stageUploadMs: Long
    )

    private val queueDir = File(context.filesDir, "diag_queue").apply { mkdirs() }
    private val uploading = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)

    @Volatile
    private var activeConnection: HttpURLConnection? = null

    @Volatile
    private var nextRetryAtMs: Long = prefs.getLong(KEY_NEXT_RETRY_AT, 0L)

    fun enqueueAsync(type: String, payload: JSONObject) {
        Thread {
            enqueue(type, payload)
            kickUpload()
        }.start()
    }

    fun enqueue(type: String, payload: JSONObject) {
        val startWrite = System.currentTimeMillis()
        val content = JSONObject().apply {
            put("type", type)
            put("created_at_ms", System.currentTimeMillis())
            put("payload", payload)
        }.toString()

        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_SINGLE_LOG_BYTES) {
            updateFailure("payload_too_large")
            return
        }
        if (!hasQueueCapacity(bytes.size.toLong())) {
            updateFailure("queue_full")
            return
        }

        val file = File(queueDir, "${System.currentTimeMillis()}-${UUID.randomUUID()}.json")
        try {
            FileOutputStream(file).use { it.write(bytes) }
            prefs.edit().putLong(KEY_STAGE_WRITE_MS, System.currentTimeMillis() - startWrite).apply()
        } catch (_: Exception) {
            updateFailure("queue_write_failed")
        }
    }

    fun cancelCurrentUpload() {
        cancelRequested.set(true)
        activeConnection?.disconnect()
    }

    fun kickUpload() {
        if (System.currentTimeMillis() < nextRetryAtMs) return
        if (!uploading.compareAndSet(false, true)) return

        Thread {
            var attempt = prefs.getInt(KEY_RETRY_ATTEMPT, 0)
            try {
                val uploadUrl = prefs.getString(KEY_UPLOAD_URL, "")?.trim().orEmpty()
                if (uploadUrl.isBlank()) return@Thread

                while (true) {
                    if (cancelRequested.get()) {
                        updateFailure("cancelled")
                        break
                    }
                    val entry = nextEntry() ?: break
                    val uploadResult = uploadFile(uploadUrl, entry)
                    if (uploadResult in 200..299) {
                        entry.delete()
                        attempt = 0
                        nextRetryAtMs = 0L
                        prefs.edit()
                            .putLong(KEY_LAST_SUCCESS_MS, System.currentTimeMillis())
                            .putInt(KEY_LAST_HTTP_CODE, uploadResult)
                            .putString(KEY_LAST_FAILURE, "")
                            .putInt(KEY_RETRY_ATTEMPT, 0)
                            .putLong(KEY_NEXT_RETRY_AT, 0L)
                            .apply()
                        continue
                    }

                    attempt += 1
                    val backoffMs = (5_000L shl (attempt - 1)).coerceAtMost(15 * 60_000L)
                    nextRetryAtMs = System.currentTimeMillis() + backoffMs
                    prefs.edit()
                        .putInt(KEY_LAST_HTTP_CODE, uploadResult)
                        .putString(KEY_LAST_FAILURE, "http_$uploadResult")
                        .putInt(KEY_RETRY_ATTEMPT, attempt)
                        .putLong(KEY_NEXT_RETRY_AT, nextRetryAtMs)
                        .apply()
                    break
                }
            } finally {
                activeConnection = null
                cancelRequested.set(false)
                uploading.set(false)
            }
        }.start()
    }

    fun status(): Status {
        val files = queueFiles()
        val pendingBytes = files.sumOf { it.length() }
        return Status(
            pendingCount = files.size,
            pendingBytes = pendingBytes,
            lastSuccessMs = prefs.getLong(KEY_LAST_SUCCESS_MS, 0L),
            lastHttpCode = prefs.getInt(KEY_LAST_HTTP_CODE, 0),
            lastFailure = prefs.getString(KEY_LAST_FAILURE, "") ?: "",
            stageWriteMs = prefs.getLong(KEY_STAGE_WRITE_MS, 0L),
            stageCompressMs = prefs.getLong(KEY_STAGE_COMPRESS_MS, 0L),
            stageUploadMs = prefs.getLong(KEY_STAGE_UPLOAD_MS, 0L)
        )
    }

    private fun queueFiles(): List<File> =
        queueDir.listFiles { file -> file.isFile && file.name.endsWith(".json") }
            ?.sortedBy { it.name }
            .orEmpty()

    private fun nextEntry(): File? = queueFiles().firstOrNull()

    private fun hasQueueCapacity(newBytes: Long): Boolean {
        val files = queueFiles()
        val currentBytes = files.sumOf { it.length() }
        if (files.size >= MAX_QUEUED_FILES) return false
        if (currentBytes + newBytes > MAX_QUEUED_BYTES) return false
        return true
    }

    private fun uploadFile(uploadUrl: String, file: File): Int {
        val rawBytes = try {
            FileInputStream(file).use { it.readBytes() }
        } catch (_: Exception) {
            updateFailure("queue_read_failed")
            return 0
        }

        val compressStart = System.currentTimeMillis()
        val compressed = gzip(rawBytes)
        prefs.edit().putLong(KEY_STAGE_COMPRESS_MS, System.currentTimeMillis() - compressStart).apply()

        return try {
            val uploadStart = System.currentTimeMillis()
            val connection = (URL(uploadUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 12_000
                readTimeout = 12_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Content-Encoding", "gzip")
                setRequestProperty("User-Agent", "OktoDrive-Diagnostics")
            }
            activeConnection = connection
            connection.outputStream.use { it.write(compressed) }
            val code = connection.responseCode
            connection.inputStream?.close()
            connection.errorStream?.close()
            connection.disconnect()
            prefs.edit().putLong(KEY_STAGE_UPLOAD_MS, System.currentTimeMillis() - uploadStart).apply()
            code
        } catch (e: Exception) {
            updateFailure(e.javaClass.simpleName)
            0
        } finally {
            activeConnection = null
        }
    }

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private fun updateFailure(message: String) {
        prefs.edit().putString(KEY_LAST_FAILURE, message).apply()
    }

    companion object {
        private const val KEY_UPLOAD_URL = "diag_upload_url"
        private const val KEY_LAST_SUCCESS_MS = "diag_last_success_ms"
        private const val KEY_LAST_HTTP_CODE = "diag_last_http_code"
        private const val KEY_LAST_FAILURE = "diag_last_failure"
        private const val KEY_RETRY_ATTEMPT = "diag_retry_attempt"
        private const val KEY_NEXT_RETRY_AT = "diag_next_retry_at"
        private const val KEY_STAGE_WRITE_MS = "diag_stage_write_ms"
        private const val KEY_STAGE_COMPRESS_MS = "diag_stage_compress_ms"
        private const val KEY_STAGE_UPLOAD_MS = "diag_stage_upload_ms"

        private const val MAX_SINGLE_LOG_BYTES = 256 * 1024
        private const val MAX_QUEUED_FILES = 64
        private const val MAX_QUEUED_BYTES = 8L * 1024 * 1024
    }
}
