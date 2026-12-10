package no.oktodrive.app

import android.content.Context
import android.media.AudioManager
import android.media.AudioDeviceInfo
import android.media.AudioDeviceCallback
import android.os.Handler
import android.os.Looper

/** Android owns pairing; this controller requests the selected communication route. */
internal class AudioRouteController(private val context: Context, private val changed: (String) -> Unit) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val prefs = context.getSharedPreferences("server_settings", Context.MODE_PRIVATE)
    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(devices: Array<AudioDeviceInfo>) { changed("BLUETOOTH audio added types=${devices.map { it.type }}"); apply() }
        override fun onAudioDevicesRemoved(devices: Array<AudioDeviceInfo>) {
            changed("BLUETOOTH audio removed types=${devices.map { it.type }} PTT_CANCEL")
            apply()
        }
    }
    fun start() { manager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper())); apply() }
    @Suppress("DEPRECATION") fun apply() {
        val route = prefs.getString("audio_route", "system")
        runCatching {
            if (route == "bluetooth") {
                manager.mode = AudioManager.MODE_IN_COMMUNICATION
                if (android.os.Build.VERSION.SDK_INT >= 31) {
                    val device = manager.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                    if (device != null) manager.setCommunicationDevice(device)
                } else { manager.startBluetoothSco(); manager.isBluetoothScoOn = true }
            } else {
                if (android.os.Build.VERSION.SDK_INT >= 31) manager.clearCommunicationDevice()
                else { manager.isBluetoothScoOn = false; manager.stopBluetoothSco() }
                manager.mode = AudioManager.MODE_NORMAL
                manager.isSpeakerphoneOn = route == "speaker"
            }
        }.onFailure { changed("BLUETOOTH route failed type=${it.javaClass.simpleName}") }
    }
    fun summary() = "Ønsket rute: ${prefs.getString("audio_route", "system")}\nTilgjengelig lyd: " +
        manager.getDevices(AudioManager.GET_DEVICES_INPUTS or AudioManager.GET_DEVICES_OUTPUTS).joinToString { "type=${it.type} input=${it.isSource} output=${it.isSink}" } +
        "\nPTT må læres inn under Radioknapper hvis mikrofonen sender Android-taster. Proprietær B01-PTT må kontrolleres på fysisk enhet."
    @Suppress("DEPRECATION") fun close() {
        manager.unregisterAudioDeviceCallback(callback)
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 31) manager.clearCommunicationDevice() else manager.stopBluetoothSco()
            manager.mode = AudioManager.MODE_NORMAL
        }
    }
}
