package no.oktodrive.app

import android.content.Context
import android.app.Activity
import android.app.AlertDialog
import android.widget.EditText
import android.widget.LinearLayout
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
    private const val LIMIT = 96000L
    private fun prefs(c: Context) = c.getSharedPreferences("remote_diagnostics", Context.MODE_PRIVATE)
    private fun active(c: Context) = File(c.noBackupFilesDir, "remote-active.log")
    private fun staged(c: Context) = File(c.noBackupFilesDir, "remote-staged.log")
    private fun valid(url: String): Boolean = runCatching {
        val u = URL(url)
        u.protocol == "https" && u.host == "script.google.com" && u.port == -1 &&
            u.userInfo == null && u.query == null && u.ref == null &&
            u.path.matches(Regex("/macros/s/[A-Za-z0-9_-]+/exec"))
    }.getOrDefault(false)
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
    private fun device(c: Context): String {
        val p = prefs(c)
        return p.getString("device", null) ?: UUID.randomUUID().toString().also {
            p.edit().putString("device", it).commit()
        }
    }
    @Synchronized fun start(context: Context) {
        if (started) return
        started = true
        val c = context.applicationContext
        executor.scheduleWithFixedDelay({ runCatching { flush(c) } }, 5, 5, TimeUnit.MINUTES)
    }
    fun request(context: Context) {
        val c = context.applicationContext
        executor.execute { runCatching { flush(c) } }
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
    fun append(c: Context, line: String) {
        if (!valid(prefs(c).getString("url", "").orEmpty())) return
        synchronized(lock) {
            val f = active(c)
            if (f.length() >= LIMIT) {
                val p = prefs(c)
                p.edit().putInt("dropped", p.getInt("dropped", 0) + 1).apply()
                return
            }
            f.appendText(scrub(line), Charsets.UTF_8)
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
        val endpoint = p.getString("url", "").orEmpty()
        val credential = token(c)
        if (!valid(endpoint) || credential.isBlank()) return
        val batch = synchronized(lock) {
            val out = staged(c)
            if (!out.exists()) {
                val f = active(c)
                val dropped = p.getInt("dropped", 0)
                if (dropped > 0) {
                    f.appendText("REMOTE QUEUE overflow dropped=" + dropped + "\n")
                    p.edit().remove("dropped").commit()
                }
                if (!f.exists() || f.length() == 0L || !f.renameTo(out)) return
            }
            out.readText()
        }
        val id = MessageDigest.getInstance("SHA-256").digest(batch.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        try {
            val body = JSONObject().put("token", credential).put("device", device(c))
                .put("batch", id).put("version", BuildConfig.VERSION_NAME).put("log", batch)
            val ack = JSONObject(post(endpoint, body.toString()))
            require(ack.optBoolean("ok") && ack.optString("batch") == id)
            synchronized(lock) { staged(c).delete() }
            p.edit().putString("status", "Sist mottatt: " + java.time.Instant.now()).apply()
        } catch (e: Exception) {
            p.edit().putString("status", "Ikke levert – lagret for nytt forsøk (" + e.javaClass.simpleName + ")").apply()
        }
    }
    fun configure(a: Activity) {
        val p = prefs(a)
        val layout = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 8, 32, 8)
        }
        val url = EditText(a).apply { hint = "Google Apps Script /exec"; setSingleLine(); setText(p.getString("url", BuildConfig.LOG_ENDPOINT)) }
        val secret = EditText(a).apply {
            hint = "Loggnøkkel (tom = behold)"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        layout.addView(url)
        layout.addView(secret)
        AlertDialog.Builder(a).setTitle("Automatisk testlogg")
            .setMessage(p.getString("status", "Ikke aktivert") + "\nTekniske logger sendes privat. Ingen taleopptak.")
            .setView(layout)
            .setPositiveButton("Aktiver / send") { _, _ ->
                val endpoint = url.text.toString().trim()
                val credential = secret.text.toString().trim()
                if (!valid(endpoint) || (credential.isBlank() && token(a).isBlank())) {
                    Toast.makeText(a, "Mangler gyldig adresse eller loggnøkkel", Toast.LENGTH_LONG).show()
                } else {
                    runCatching {
                        synchronized(lock) {
                            val old = p.getString("url", "").orEmpty()
                            if (old != endpoint && old.isNotBlank()) {
                                active(a).delete(); staged(a).delete()
                            }
                            val edit = p.edit().putString("url", endpoint)
                            if (credential.isNotBlank()) edit.putString("token", encrypt(credential))
                            check(edit.commit())
                        }
                        start(a)
                        request(a)
                        Toast.makeText(a, "Loggopplasting aktivert", Toast.LENGTH_SHORT).show()
                    }.onFailure { Toast.makeText(a, "Kunne ikke lagre loggoppsett", Toast.LENGTH_LONG).show() }
                }
            }
            .setNeutralButton("Deaktiver") { _, _ ->
                synchronized(lock) {
                    p.edit().remove("url").remove("token").remove("status").remove("dropped").commit()
                    active(a).delete(); staged(a).delete()
                }
            }.setNegativeButton("Lukk", null).show()
    }
}
