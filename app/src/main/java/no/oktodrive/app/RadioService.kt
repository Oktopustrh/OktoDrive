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
    private val volumeHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var lastVolume: String? = null
    private var systemProbe: SystemDiagnostics? = null
    private lateinit var powerProtection: RadioPowerProtection
    override fun onCreate() {
        super.onCreate()
        powerProtection = RadioPowerProtection(this) { DiagnosticJournal.write(this, it) }
    }
    private val volumeTick = object : Runnable {
        override fun run() {
            runCatching {
                powerProtection.update(session?.client?.connected() == true,
                    getSharedPreferences("server_settings", Context.MODE_PRIVATE).getBoolean("radio_idle_protection", true))
                val am = getSystemService(android.media.AudioManager::class.java)
                val music = android.media.AudioManager.STREAM_MUSIC
                val call = android.media.AudioManager.STREAM_VOICE_CALL
                val value = "music=${am.getStreamVolume(music)}/${am.getStreamMaxVolume(music)} call=${am.getStreamVolume(call)}/${am.getStreamMaxVolume(call)}"
                if (value != lastVolume) {
                    lastVolume = value
                    DiagnosticJournal.write(this@RadioService, "VOLUME model=${Build.MODEL} android=${Build.VERSION.SDK_INT} $value")
                }
            }.onFailure { if (lastVolume != "error") { lastVolume = "error"; DiagnosticJournal.write(this@RadioService, "VOLUME read failed: ${it.javaClass.simpleName}") } }
            volumeHandler.postDelayed(this, 500)
        }
    }
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        CrashReports.active(this)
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
            .setContentTitle("OktoDrive TS")
            .setContentText("Radiosesjon aktiv")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openRadio)
            .setOngoing(true)
            .build())
        RemoteDiagnostics.start(this)
        if (systemProbe == null) systemProbe = SystemDiagnostics(this).also { it.start() }
        volumeHandler.removeCallbacks(volumeTick)
        volumeHandler.post(volumeTick)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        volumeHandler.removeCallbacks(volumeTick)
        systemProbe?.close(); systemProbe=null
        powerProtection.close()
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
