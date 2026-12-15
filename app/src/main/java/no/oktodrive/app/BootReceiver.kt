package no.oktodrive.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = context.getSharedPreferences("server_settings", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("start_on_boot", true)) return
        DiagnosticJournal.write(context, "BOOT restore requested Android=${Build.VERSION.SDK_INT}")
        // Older dedicated radios allow launching their foreground UI at boot.
        // Modern Android requires vendor autostart/kiosk permission or a user tap.
        if (Build.VERSION.SDK_INT < 29) runCatching {
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { DiagnosticJournal.write(context, "BOOT launch failed type=${it.javaClass.simpleName}") }
        else DiagnosticJournal.write(context, "BOOT foreground launch requires Android/vendor autostart permission")
    }
}
