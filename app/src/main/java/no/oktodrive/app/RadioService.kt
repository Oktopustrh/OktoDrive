package no.oktodrive.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.Build

internal class RadioService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "OktoDrive-radio", NotificationManager.IMPORTANCE_LOW)
            )
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setPriority(Notification.PRIORITY_LOW)
        }
        val openRadio = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        startForeground(NOTIFICATION_ID, builder
            .setContentTitle(getString(R.string.app_name))
            .setContentText("Radiosesjon aktiv")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openRadio)
            .setOngoing(true)
            .build())
        RemoteDiagnostics.start(this)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val current = session
        session = null
        current?.client?.close()
        DiagnosticJournal.write(this, "RADIO_SERVICE destroy")
        DiagnosticJournal.requestUpload(this)
        super.onDestroy()
    }

    data class Session(
        val client: TeamSpeakConnection,
        val profile: TeamSpeakTestProfile,
        val password: String,
        var snapshot: TeamSpeakConnection.Snapshot? = null,
        var muted: Boolean = false,
        var beforeAfk: Int? = null
    )

    companion object {
        private const val CHANNEL = "radio_session"
        private const val NOTIFICATION_ID = 301
        var session: Session? = null
        fun start(context: Context) {
            val intent = Intent(context, RadioService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }
        fun stop(context: Context) {
            session = null
            context.stopService(Intent(context, RadioService::class.java))
        }
    }
}
