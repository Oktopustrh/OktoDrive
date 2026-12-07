package no.oktodrive.app

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

/** Uses Android's domain-scoped trust configuration and normal hostname validation. */
internal class UpdateHttp(private val context: Context) {
    @Volatile private var lastHost = ""
    @Volatile private var lastStage = ""

    fun json(url: String, stage: String): JSONObject =
        JSONObject(String(download(url, stage, 1024 * 1024), Charsets.UTF_8))

    fun download(url: String, stage: String, limit: Int = 50 * 1024 * 1024): ByteArray {
        val target = URL(url)
        require(target.protocol == "https") { "Oppdatering krever HTTPS" }
        lastHost = target.host
        lastStage = stage
        DiagnosticJournal.write(context, "UPDATE start stage=$stage host=${target.host}")
        val connection = (target.openConnection() as HttpsURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 30000
            useCaches = false
            setRequestProperty("Cache-Control", "no-cache")
            setRequestProperty("User-Agent", "OktoDrive-TS/${BuildConfig.VERSION_NAME}")
        }
        try {
            val status = connection.responseCode
            lastHost = connection.url.host
            DiagnosticJournal.write(context, "UPDATE response stage=$stage host=$lastHost status=$status")
            if (status !in 200..299) throw IOException("HTTP $status hos $lastHost")
            return connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(32768)
                while (true) {
                    val size = input.read(buffer)
                    if (size < 0) break
                    require(output.size() + size <= limit) { "Oppdateringsfilen er for stor" }
                    output.write(buffer, 0, size)
                }
                output.toByteArray()
            }
        } catch (error: Exception) {
            lastHost = connection.url.host
            throw error
        } finally { connection.disconnect() }
    }

    fun failure(error: Exception): String {
        val causes = generateSequence<Throwable>(error) { it.cause }.take(8).toList()
        val detail = causes.joinToString(" -> ") {
            it.javaClass.name + ": " + it.message.orEmpty().replace(Regex("https?://\\S+"), "<url>")
        }
        DiagnosticJournal.write(context, "UPDATE failed stage=$lastStage host=$lastHost causes=$detail")
        DiagnosticJournal.requestUpload(context)
        return if (causes.any { it is javax.net.ssl.SSLException || it is java.security.cert.CertificateException || it is java.security.cert.CertPathValidatorException })
            "Kunne ikke bekrefte sikker forbindelse til $lastHost. Kontroller dato og klokkeslett på radioen. Feildetaljene er lagret i loggen."
        else error.localizedMessage ?: error.javaClass.simpleName
    }
}
