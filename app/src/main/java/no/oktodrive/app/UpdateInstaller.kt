package no.oktodrive.app

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.widget.Toast
import org.json.JSONObject
import java.net.URL
import java.security.MessageDigest

internal class UpdateInstaller(private val activity: Activity, private val releaseApi: String) {
    private fun json(url: String): JSONObject = JSONObject(URL(url).openConnection().apply { connectTimeout=10000; readTimeout=15000 }.getInputStream().bufferedReader().use { it.readText() })
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    @Suppress("DEPRECATION")
    private fun signers(): Set<String> {
        val pm = activity.packageManager
        val signatures = if (Build.VERSION.SDK_INT >= 28) pm.getPackageInfo(activity.packageName, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES).signingInfo?.apkContentsSigners.orEmpty()
        else pm.getPackageInfo(activity.packageName, android.content.pm.PackageManager.GET_SIGNATURES).signatures.orEmpty()
        return signatures.map { digest(it.toByteArray()) }.toSet()
    }
    private fun dialog(message: String) = activity.runOnUiThread { if (!activity.isFinishing && !activity.isDestroyed) AlertDialog.Builder(activity).setTitle("Oppdatering").setMessage(message).setPositiveButton("OK",null).show() }
    fun check() {
        Thread {
            try {
                val assets = json(releaseApi).getJSONArray("assets")
                val manifest = (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { it.optString("name") == "update-ts.json" } ?: throw java.io.FileNotFoundException()
                val uri = java.net.URI(manifest.getString("browser_download_url"))
                require(uri.scheme == "https" && uri.host == "github.com" && uri.rawPath.startsWith("/Oktopustrh/OktoDrive/releases/download/"))
                val m = json(uri.toString())
                val update = AppUpdate(m.getString("applicationId"),m.getLong("versionCode"),m.getString("versionName"),m.getInt("minSdk"),m.getString("certificateSha256"),m.getString("downloadUrl"))
                val installed = activity.packageManager.getPackageInfo(activity.packageName,0)
                @Suppress("DEPRECATION") val code = if (Build.VERSION.SDK_INT >= 28) installed.longVersionCode else installed.versionCode.toLong()
                val reason = UpdatePolicy.rejection(update,activity.packageName,code,Build.VERSION.SDK_INT,signers())
                if (reason != null) { dialog(reason); return@Thread }
                val hash = m.getString("sha256")
                require(hash.matches(Regex("[0-9a-fA-F]{64}")))
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) AlertDialog.Builder(activity).setTitle("Ny OktoDrive TS " + update.versionName)
                        .setMessage("Last ned og installer oppdateringen. Android ber om bekreftelse. Identitet og innstillinger beholdes.")
                        .setNegativeButton("Senere",null).setPositiveButton("Oppdater") { _,_ -> install(update,hash) }.show()
                }
            } catch (e: java.io.FileNotFoundException) { dialog("Ingen TS-oppdatering er publisert ennå.") }
              catch (e: Exception) { dialog("Kunne ikke sjekke oppdatering: " + e.localizedMessage) }
        }.start()
    }
    private fun install(update: AppUpdate, hash: String) {
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            activity.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,android.net.Uri.parse("package:" + activity.packageName)))
            dialog("Tillat installasjon fra OktoDrive TS, og trykk Sjekk oppdatering igjen.")
            return
        }
        Toast.makeText(activity,"Laster ned oppdatering…",Toast.LENGTH_SHORT).show()
        Thread {
            var id = -1
            val installer = activity.packageManager.packageInstaller
            try {
                val connection = URL(update.downloadUrl).openConnection().apply { connectTimeout=15000; readTimeout=30000 }
                val bytes = connection.getInputStream().use { input ->
                    val output = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(32768)
                    while (true) { val n=input.read(buf); if(n<0) break; require(output.size()+n<=50*1024*1024); output.write(buf,0,n) }
                    output.toByteArray()
                }
                require(digest(bytes).equals(hash,true)) { "Sjekksum stemmer ikke" }
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(activity.packageName)
                id=installer.createSession(params)
                installer.openSession(id).use { session ->
                    session.openWrite("base.apk",0,bytes.size.toLong()).use { stream -> stream.write(bytes); session.fsync(stream) }
                    val intent = Intent(activity,UpdateResultReceiver::class.java)
                    val pending = PendingIntent.getBroadcast(activity,id,intent,PendingIntent.FLAG_UPDATE_CURRENT or (if(Build.VERSION.SDK_INT>=31) PendingIntent.FLAG_MUTABLE else 0))
                    session.commit(pending.intentSender)
                }
            } catch(e:Exception) { if(id>=0) runCatching { installer.abandonSession(id) }; dialog("Oppdatering feilet: " + e.localizedMessage) }
        }.start()
    }
}
class UpdateResultReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: android.content.Context, intent: Intent) {
        val status=intent.getIntExtra(PackageInstaller.EXTRA_STATUS,PackageInstaller.STATUS_FAILURE)
        if(status==PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION") val confirmation=intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            confirmation?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let { context.startActivity(it) }
        } else if(status!=PackageInstaller.STATUS_SUCCESS) Toast.makeText(context,"Installasjon feilet: "+intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE),Toast.LENGTH_LONG).show()
    }
}
