package no.oktodrive.app

import android.content.Context
import android.app.Activity
import android.app.AlertDialog
import android.widget.Toast
import android.util.Base64
import java.io.File
import java.net.URL
import java.net.HttpURLConnection
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject

/** Private, opt-in test telemetry. Never embeds a collector credential in the APK. */
internal object RemoteDiagnostics {
    private val lock = Any()
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private var started = false
    private val periodic = mutableListOf<java.util.concurrent.ScheduledFuture<*>>()
    private const val LIMIT = 2_000_000L
    private const val BATCH_LIMIT = 96000
    private const val UPLOAD_INTERVAL_MS = 300000L
    private val requestPending = java.util.concurrent.atomic.AtomicBoolean(false)
    // Accessed only by the single upload executor; elapsed time survives wall-clock changes.
    private var nextAttemptElapsed = 0L
    private var consecutiveFailures = 0
    private var lastManualElapsed = -60_000L
    private fun deferAfterFailure(c: Context) {
        consecutiveFailures = (consecutiveFailures + 1).coerceAtMost(4)
        val delay = UPLOAD_INTERVAL_MS * (1L shl consecutiveFailures)
        nextAttemptElapsed = android.os.SystemClock.elapsedRealtime() + delay
        prefs(c).edit().putLong("next_upload", System.currentTimeMillis() + delay).apply()
    }
    private fun prefs(c: Context) = c.getSharedPreferences("remote_diagnostics", Context.MODE_PRIVATE)
    private fun active(c: Context) = File(c.noBackupFilesDir, "remote-active.log")
    private fun staged(c: Context) = File(c.noBackupFilesDir, "remote-staged.log")
    private fun valid(url: String): Boolean = runCatching {
        val u = URL(url)
        u.protocol == "https" && u.host == "script.google.com" && u.port == -1 &&
            u.userInfo == null && u.query == null && u.ref == null &&
            u.path.matches(Regex("/macros/s/[A-Za-z0-9_-]+/exec"))
    }.getOrDefault(false)
    private fun allowed(c: Context): Boolean {
        val p = prefs(c)
        return DiagnosticUploadPolicy.enabled(
            if (p.contains("consent")) p.getBoolean("consent", false) else null,
            p.getString("url", "") == BuildConfig.LOG_ENDPOINT,
            p.contains("token")
        )
    }
    fun eligibleSynchronizedReceiver(c: Context): Boolean =
        DiagnosticUploadPolicy.eligibleReceiver(allowed(c), prefs(c).getBoolean("approved", false))
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("oktodrive-log-token", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("oktodrive-log-token",
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }
    private fun token(c: Context): String = runCatching {
        val b = Base64.decode(prefs(c).getString("token", ""), Base64.NO_WRAP)
        require(b.size > 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b.copyOfRange(0,12)))
        String(cipher.doFinal(b.copyOfRange(12,b.size)), Charsets.UTF_8)
    }.getOrDefault("")
    @Synchronized private fun device(c: Context): String {
        val p = prefs(c)
        return p.getString("device", null) ?: UUID.randomUUID().toString().also {
            p.edit().putString("device", it).commit()
        }
    }
    @Synchronized fun start(context: Context) {
        if (started) return
        started = true
        val c = context.applicationContext
        periodic += executor.scheduleWithFixedDelay({
            attempt(c)
        }, 0, 5, TimeUnit.MINUTES)
        periodic += executor.scheduleWithFixedDelay({ runCatching { heartbeat(c) } }, 0, 60, TimeUnit.MINUTES)
    }
    @Synchronized fun stop() {
        started = false
        periodic.forEach { it.cancel(false) }
        periodic.clear()
    }
    fun connected(c: Context) {
        val app = c.applicationContext
        val session = RadioService.session?.client
        executor.schedule({
            if (session != null && RadioService.session?.client === session && session.connected()) {
                DiagnosticJournal.write(app, "DIAGNOSTIC 30-minute checkpoint")
                DiagnosticJournal.requestUpload(app)
            }
        }, 30, TimeUnit.MINUTES)
    }
    fun status(c: Context): String {
        val p = prefs(c)
        fun time(key: String) = p.getLong(key, 0L).takeIf { it > 0 }?.let { java.time.Instant.ofEpochMilli(it).toString() } ?: "Ukjent"
        return "Loggmottak: " + (if (!allowed(c)) "Slått av" else if (p.getBoolean("approved", false)) "Godkjent av mottaker" else "Ikke bekreftet") +
            "\n" + p.getString("status", "Ingen bekreftet opplasting") +
            "\nSiste bekreftede mottak: " + time("last_ack") + "\nNeste automatiske forsøk: " + time("next_upload") +
            "\nVentende data: " + (active(c).length() + staged(c).length()) + " byte" +
            "\nKøoverløp: " + p.getInt("dropped", 0) + " linjer" +
            "\nEn radio er først verifisert når loggfilen også er kontrollert i Google Drive."
    }
    private fun heartbeat(c: Context) {
        if (!allowed(c)) return
        val session = RadioService.session
        val settings = c.getSharedPreferences("server_settings", Context.MODE_PRIVATE)
        val client = session?.client
        DiagnosticJournal.write(c, "HEARTBEAT device=${device(c)} manufacturer=${android.os.Build.MANUFACTURER} model=${android.os.Build.MODEL} build=${BuildConfig.VERSION_CODE} connected=${client?.connected() == true} channel=${session?.snapshot?.activeId} rxGain=${settings.getInt("rx_gain",100)} rxAgc=${settings.getBoolean("rx_agc",true)} txLowerLevel=${settings.getBoolean("tx_low_level",false)} pendingBytes=${active(c).length()+staged(c).length()}")
        DiagnosticJournal.requestUpload(c)
    }
    fun request(context: Context) {
        val c = context.applicationContext
        if (!requestPending.compareAndSet(false, true)) return
        executor.execute {
            try { attempt(c) } finally { requestPending.set(false) }
        }
    }
    private fun attempt(c: Context, manual: Boolean = false) {
        if (!allowed(c)) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (!manual && now < nextAttemptElapsed) return
        nextAttemptElapsed = now + UPLOAD_INTERVAL_MS
        prefs(c).edit().putLong("next_upload", System.currentTimeMillis() + UPLOAD_INTERVAL_MS).apply()
        runCatching {
            flush(c)
            // Drain a limited backlog after a confirmed upload without hammering the collector.
            // Keep normal periodic/manual uploads unchanged when the queue is small.
            if (!manual) repeat(2) {
                if (!allowed(c) || consecutiveFailures != 0 || staged(c).exists() ||
                    active(c).length() <= 2L * BATCH_LIMIT) return@runCatching
                flush(c)
            }
        }.onFailure { deferAfterFailure(c) }
    }
    private fun requestManual(context: Activity) {
        val app = context.applicationContext
        if (!requestPending.compareAndSet(false, true)) {
            Toast.makeText(context, "Et forsøk er allerede i kø eller pågår", Toast.LENGTH_SHORT).show()
            return
        }
        executor.execute {
            try {
                val now = android.os.SystemClock.elapsedRealtime()
                if (!allowed(app)) return@execute
                if (now - lastManualElapsed < 60_000L) {
                    context.runOnUiThread {
                        if (!context.isDestroyed) Toast.makeText(context, "Vent ett minutt mellom manuelle forsøk", Toast.LENGTH_SHORT).show()
                    }
                    return@execute
                }
                lastManualElapsed = now
                val previousAck = prefs(app).getLong("last_ack", 0L)
                attempt(app, manual = true)
                val newAck = prefs(app).getLong("last_ack", 0L) != previousAck
                context.runOnUiThread {
                    if (!context.isDestroyed) Toast.makeText(context,
                        if (newAck) "Mottaker bekreftet en loggpakke" else "Ingen ny bekreftelse. Se loggstatus.",
                        Toast.LENGTH_LONG).show()
                }
            } finally { requestPending.set(false) }
        }
    }

    // Preserve event categories and numeric diagnostics; remove free text likely to contain personal data.
    private fun scrub(line: String): String {
        var s = line.replace(Regex("(?i)\\b(?:password|passord|token|secret|authorization|access[_ -]?key)\\s*[:=]\\s*\\S+"), "[redacted]")
        s = s.replace(Regex("(?i)\\bname=.*?(?=\\slocked=|$)"), "name=[redacted]")
        s = s.replace(Regex("(?i)\\bmessage=.*?(?=\\sstack=|$)"), "message=[redacted]")
        s = s.replace(Regex("(?i)(Cause: [\\w.$]+): .*?(?= at |$)"), "$1: [redacted]")
        s = s.replace(Regex("(?i)\\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}\\b"), "[email]")
        return s
    }
    fun append(c: Context, line: String, critical: Boolean = false) {
        synchronized(lock) {
            if (!allowed(c)) return
            val f = active(c)
            if (critical && f.length() >= LIMIT + 512000L) throw java.io.IOException("Crash queue reserve full")
            if (!critical && f.length() >= LIMIT) {
                val p = prefs(c)
                p.edit().putInt("dropped", p.getInt("dropped", 0) + 1).apply()
                return
            }
            val clean = scrub(line).toByteArray(Charsets.UTF_8)
            java.io.FileOutputStream(f, true).use {
                it.write(clean)
                if (critical) it.fd.sync()
            }
        }
    }
    private fun readResponse(conn: HttpURLConnection): String {
        require(conn.responseCode in 200..299)
        return conn.inputStream.bufferedReader().use { it.readText().take(8192) }
    }
    private fun post(endpoint: String, payload: String): String {
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 12000
            conn.readTimeout = 20000
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode == 302 || conn.responseCode == 303) {
                val dest = URL(conn.getHeaderField("Location"))
                require(dest.protocol == "https" && dest.host == "script.googleusercontent.com" &&
                    dest.port == -1 && dest.userInfo == null)
                val redirect = dest.openConnection() as HttpURLConnection
                try {
                    redirect.instanceFollowRedirects = false
                    redirect.connectTimeout = 12000
                    redirect.readTimeout = 20000
                    return readResponse(redirect)
                } finally { redirect.disconnect() }
            }
            return readResponse(conn)
        } finally { conn.disconnect() }
    }
    private fun flush(c: Context) {
        val p = prefs(c)
        val endpoint = BuildConfig.LOG_ENDPOINT
        val credential = token(c)
        if (!allowed(c) || !valid(endpoint) || credential.isBlank()) return
        if (p.getBoolean("device_enrollment", false)) {
            try {
                val label = c.getSharedPreferences("server_settings", Context.MODE_PRIVATE)
                    .getString("name", "").orEmpty().trim()
                if (label.isBlank()) {
                    p.edit().putString("status", "Venter på radionavn").apply()
                    return
                }
                val request = JSONObject().put("action", "enroll").put("device", device(c))
                    .put("token", credential).put("label", label)
                val response = JSONObject(post(endpoint, request.toString()))
                require(response.optBoolean("ok"))
                p.edit().putBoolean("approved", response.optBoolean("approved")).apply()
                if (!response.optBoolean("approved")) {
                    p.edit().putString("status", "Venter på godkjenning av radioen").apply()
                    deferAfterFailure(c)
                    return
                }
            } catch (e: Exception) {
                p.edit().putString("status", "Kunne ikke registrere radioen – prøver igjen").apply()
                deferAfterFailure(c)
                return
            }
        }
        val batch = synchronized(lock) {
            if (!allowed(c)) return
            val out = staged(c)
            if (!out.exists()) {
                val f = active(c)
                val dropped = p.getInt("dropped", 0)
                if (dropped > 0) {
                    f.appendText("REMOTE QUEUE overflow dropped=" + dropped + "\n")
                    p.edit().remove("dropped").commit()
                }
                if (f.exists() && f.length() > 0L && c.noBackupFilesDir.listFiles { file -> file.name.startsWith("issue-window-") && file.name.endsWith(".log") }.isNullOrEmpty()) {
                    val all = f.readText()
                    var end = minOf(BATCH_LIMIT, all.length)
                    if (end < all.length) end = all.lastIndexOf('\n', end).takeIf { it >= 0 }?.plus(1) ?: end
                    // Stage before truncating active: retries use the same content hash.
                    out.writeText(all.substring(0, end))
                    val remaining = File(c.noBackupFilesDir, "remote-active.tmp")
                    remaining.writeText(all.substring(end))
                    check(remaining.renameTo(f)) { "Cannot rotate diagnostic queue" }
                    p.edit().remove("staged_issue").apply()
                } else {
                    val window = c.noBackupFilesDir.listFiles { file ->
                        file.isFile && file.name.startsWith("issue-window-") && file.name.endsWith(".log")
                    }?.minByOrNull { it.lastModified() } ?: return
                    val all = window.readText()
                    val prior = p.getString("issue_source", null)
                    val offset = if (prior == window.name) p.getInt("issue_offset", 0).coerceIn(0, all.length) else 0
                    if (offset >= all.length) {
                        window.delete()
                        p.edit().remove("issue_source").remove("issue_offset").apply()
                        return
                    }
                    var end = minOf(BATCH_LIMIT, all.length - offset) + offset
                    if (end < all.length) end = all.lastIndexOf('\n', end).takeIf { it >= offset }?.plus(1) ?: end
                    val eventId = window.name.removePrefix("issue-window-").removeSuffix(".log")
                    out.writeText("SYNCHRONIZED_DIAGNOSTIC id=$eventId offset=$offset\n" +
                        all.substring(offset, end).lineSequence().joinToString("\n") { scrub(it) })
                    p.edit().putString("issue_source", window.name).putInt("issue_offset", end)
                        .putBoolean("staged_issue", true).apply()
                }
            }
            out.readText()
        }
        val id = MessageDigest.getInstance("SHA-256").digest(batch.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        try {
            if (!allowed(c)) return
            val body = JSONObject().put("token", credential).put("device", device(c))
                .put("batch", id).put("version", BuildConfig.VERSION_NAME).put("log", batch)
            val ack = JSONObject(post(endpoint, body.toString()))
            require(ack.optBoolean("ok") && ack.optString("batch") == id)
            synchronized(lock) {
                staged(c).delete()
                val source = p.getString("issue_source", null).takeIf { p.getBoolean("staged_issue", false) }
                if (source != null) {
                    val file = File(c.noBackupFilesDir, source)
                    if (!file.exists() || p.getInt("issue_offset", 0) >= runCatching { file.readText().length }.getOrDefault(0)) {
                        file.delete()
                        p.edit().remove("issue_source").remove("issue_offset").commit()
                    }
                }
                p.edit().remove("staged_issue").apply()
            }
            p.edit().putBoolean("approved", true).putLong("last_ack", System.currentTimeMillis())
                .putString("status", "Mottakerserver har bekreftet loggpakken").apply()
            consecutiveFailures = 0
            // Leave further batches for the next scheduled attempt; do not log an ACK
            // into the very queue being drained.
        } catch (e: Exception) {
            p.edit().putString("status", "Ikke levert – lagret for nytt forsøk (" + e.javaClass.simpleName + ")").apply()
            deferAfterFailure(c)
            DiagnosticJournal.write(c, "UPLOAD_FAILED type=${e.javaClass.simpleName} pending=${active(c).length()+staged(c).length()} retryLevel=$consecutiveFailures")
        }
    }
    fun offerConsent(a: Activity) {
        val p = prefs(a)
        if (!p.contains("consent") && !allowed(a) && !a.isFinishing && !a.isDestroyed) configure(a)
    }

    fun configure(a: Activity) {
        val p = prefs(a)
        if (allowed(a)) {
            AlertDialog.Builder(a).setTitle("Logg og diagnostikk")
                .setMessage(status(a) + "\nEnhet: " + device(a))
                .setPositiveButton("Send ventende logger nå") { _, _ -> requestManual(a) }
                .setNeutralButton("Slå av") { _, _ -> disable(a) }
                .setNegativeButton("Lukk", null).show()
            return
        }
        AlertDialog.Builder(a).setTitle("Godkjenner du logging?")
            .setMessage("Appen sender tekniske feillogger og radionavnet ditt til den private testloggen. Taleopptak sendes ikke. Du kan slå av logging i innstillingene.")
            .setPositiveButton("Ja") { _, _ ->
                runCatching {
                    synchronized(lock) {
                        val bytes = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
                        val value = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
                        check(p.edit().putBoolean("consent", true).putBoolean("device_enrollment", true)
                            .putString("url", BuildConfig.LOG_ENDPOINT).putString("token", encrypt(value))
                            .putString("status", "Registrerer radioen …").commit())
                    }
                    DiagnosticJournal.write(a, "APP diagnostic logging enabled")
                    start(a)
                    request(a)
                }.onFailure { Toast.makeText(a, "Kunne ikke aktivere logging", Toast.LENGTH_LONG).show() }
            }
            .setNegativeButton("Nei") { _, _ -> disable(a) }
            .show()
    }

    private fun disable(c: Context) {
        synchronized(lock) {
            prefs(c).edit().putBoolean("consent", false)
                .remove("url").remove("token").remove("device").remove("device_enrollment")
                .remove("status").remove("dropped").remove("approved").remove("last_ack").commit()
            active(c).delete()
            staged(c).delete()
            prefs(c).edit().remove("issue_source").remove("issue_offset").remove("staged_issue").commit()
        }
    }
}
