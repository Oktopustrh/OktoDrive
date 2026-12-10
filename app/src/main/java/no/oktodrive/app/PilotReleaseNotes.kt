package no.oktodrive.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal object PilotReleaseNotes {
    fun history(array: JSONArray?): List<VersionNotes> = if (array == null) emptyList() else
        (0 until minOf(array.length(), 50)).mapNotNull { index ->
            val entry = array.optJSONObject(index) ?: return@mapNotNull null
            val code = entry.optLong("versionCode", -1)
            if (code < 0) null else VersionNotes(code, entry.optString("versionName"), entry.optString("notes"))
        }
    fun installed(context: Context): List<VersionNotes> = runCatching {
        history(JSONArray(context.assets.open("pilot-releases.json").bufferedReader().use { it.readText() }))
    }.getOrDefault(emptyList())

    internal fun updateDialog(activity: Activity, update: AppUpdate, installed: Long,
                              manifest: JSONObject, install: () -> Unit): AlertDialog =
        AlertDialog.Builder(activity).setTitle("Ny OktoDrive Pilot ${update.versionName}")
            .setMessage("Dette er nytt:\n\n" + ReleaseNotes.format(installed, update.versionCode,
                manifest.optString("releaseNotes"), history(manifest.optJSONArray("releaseHistory"))) +
                "\n\nVelg Oppdater for å laste ned. Android ber deretter om bekreftelse.")
            .setNegativeButton("Senere", null).setPositiveButton("Oppdater") { _, _ -> install() }.create()

    fun showInstalled(activity: Activity) {
        val entries = installed(activity)
        val notes = entries.firstOrNull { it.code == BuildConfig.VERSION_CODE.toLong() } ?: return
        AlertDialog.Builder(activity).setTitle("Nytt i OktoDrive Pilot ${BuildConfig.VERSION_NAME}")
            .setMessage(notes.notes).setPositiveButton("Lukk") { _, _ ->
                activity.getSharedPreferences("server_settings", 0).edit()
                    .putInt("release_notes_seen", BuildConfig.VERSION_CODE).apply()
            }.show()
    }
}
