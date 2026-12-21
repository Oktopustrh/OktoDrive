package no.oktodrive.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Early OktoDrive radio UI.
 *
 * Mumble login, channel discovery and confirmed channel switching are implemented.
 * Audio transmission/reception and PTT are not implemented yet.
 */
class MainActivity : Activity() {

    private val prefs by lazy { getSharedPreferences("server_settings", MODE_PRIVATE) }

    private var mumble: MumbleClient? = null
    private lateinit var channelList: LinearLayout
    private lateinit var activeChannelText: TextView
    private lateinit var connectButton: Button
    private lateinit var connectionStatus: TextView
    private lateinit var connectionBadge: FrameLayout
    private var mumbleConnected = false
    private var channels: List<MumbleClient.Channel> = emptyList()
    private var activeChannelId: Int? = null

    private val navy = Color.rgb(239, 242, 246)
    private val blue = Color.rgb(49, 104, 165)
    private val paleBlue = Color.rgb(32, 32, 32)
    private val border = Color.rgb(82, 86, 91)
    private val muted = Color.rgb(190, 200, 211)
    private val disabledText = Color.rgb(150, 164, 184)

    private val releaseApi = "https://api.github.com/repos/Oktopustrh/OktoDrive/releases/tags/ts-latest"
    private val hardwareStates = listOf("ptt","up","down","mute","f1","f2","f3","left","right","camera").associateWith { HardwareButtonState() }
    private var learnAction: String? = null
    private var learnDialog: AlertDialog? = null
    private var learnedDown: HardwareButton? = null
    private var learnedEvent = false
    private var learnSaved = false
    private val hardwareLabels = listOf("PTT – snakk", "Kanal opp", "Kanal ned", "Mute / AFK", "Favoritt 1", "Favoritt 2", "Favoritt 3", "Venstre", "Høyre", "Kamera / AFK")
    private fun radioLayout() = prefs.getString("screen_mode", "") == "radio"

    private fun chooseScreenMode(firstRun: Boolean, done: () -> Unit = {}) {
        AlertDialog.Builder(this).setTitle("Velg enhetstype")
            .setItems(arrayOf("Fastmontert radio", "Håndholdt radio", "Mobiltelefon / nettbrett")) { _, choice ->
                prefs.edit().putString("screen_mode", if (choice < 2) "radio" else "phone").putString("device_profile", listOf("fixed","handheld","mobile")[choice]).apply()
                done()
            }
            .setCancelable(!firstRun)
            .show()
    }
    private fun binding(action: String): HardwareButton? {
        val code = prefs.getInt("ts_button_${action}_code", -1)
        val scan = prefs.getInt("ts_button_${action}_scan", -1)
        return if (code >= 0 && scan >= 0) HardwareButton(code, scan) else null
    }
    private fun saveBinding(action: String, key: HardwareButton) {
        val e = prefs.edit()
        for (other in hardwareStates.keys) if (other != action && binding(other) == key) {
            e.putInt("ts_button_${other}_code", -2).putInt("ts_button_${other}_scan", -2)
        }
        e.putInt("ts_button_${action}_code",key.keyCode).putInt("ts_button_${action}_scan",key.scanCode).apply()
    }
    private var pttNeedsRelease = false
    private var silenceTestButton: Button? = null
    private var silenceTestHeld = false
    private val silenceTestTimeout = Runnable { stopSilenceTest() }

    private fun stopSilenceTest() {
        if (!silenceTestHeld) return
        silenceTestHeld = false
        ts?.releasePtt()
        silenceTestButton?.apply {
            removeCallbacks(silenceTestTimeout)
            text = "TEST – DIGITAL STILLHET"
            parent?.requestDisallowInterceptTouchEvent(false)
        }
    }
    private fun stopHardwarePtt(requireRelease: Boolean = true) {
        if (requireRelease && (hardwareStates["ptt"]?.isHeld() == true || (!silenceTestHeld && ts?.isTransmitting() == true))) pttNeedsRelease = true
        stopSilenceTest()
        hardwareStates.values.forEach { it.release() }
        hardwarePressedAt.clear(); hardwareDownSource.clear()
        stopBrowseHold(true)
        ts?.releasePtt()
        if (::pttButton.isInitialized) {
            pttButton.text = "HOLD INNE FOR Å SNAKKE"
            pttButton.background = rounded(blue,12)
        }
    }
    private fun tryVoicePtt(): Boolean {
        val connection = ts ?: return false
        if (mutedSpeaker || afkPending) {
            pttNeedsRelease = true
            playBlockedPttTone()
            connection.logUi("PTT blocked: AFK active")
            return false
        }
        if (tsBusy || !connection.connected()) return false
        val accepted = connection.pressPtt()
        if (!accepted) {
            pttNeedsRelease = true
            playBlockedPttTone()
        }
        return accepted
    }
    private fun playBlockedPttTone() {
        runCatching {
            val tone = android.media.ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 75)
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            tone.startTone(android.media.ToneGenerator.TONE_PROP_BEEP2, 80)
            handler.postDelayed({ tone.startTone(android.media.ToneGenerator.TONE_PROP_BEEP2, 80) }, 140)
            handler.postDelayed({ tone.release() }, 260)
        }
    }
    private fun startRadioPtt() {
        if (pttNeedsRelease || silenceTestHeld) return
        if (ts?.connected() != true || tsBusy) return
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO),902)
        } else if (!tsBusy && tryVoicePtt()) {
            pttButton.text = "SENDER – SLIPP FOR Å LYTTE"
            pttButton.background = rounded(Color.rgb(190,55,45),12)
        }
    }
    private var beforeAfk: Int? = null
    private val afkActionGate = AfkActionGate()
    private var afkPending = false
    private fun refreshMuteUi() {
        screenRoot?.setBackgroundColor(if (mutedSpeaker) Color.rgb(86, 25, 25) else Color.rgb(32, 32, 32))
        if (::muteButton.isInitialized) muteButton.text = if (afkPending) "BYTTER KANAL …" else if (mutedSpeaker) "UNMUTE – TILBAKE" else "MUTE – AFK"
        if (::muteButton.isInitialized) muteButton.isEnabled = mumbleConnected && !afkPending
        if (::pttButton.isInitialized) pttButton.isEnabled = mumbleConnected && !mutedSpeaker && !afkPending
        silenceTestButton?.isEnabled = mumbleConnected && !mutedSpeaker && !afkPending
        navButtons.forEach { it.isEnabled = mumbleConnected && !mutedSpeaker && !afkPending }
    }
    private fun toggleRadioMute(externalAfkExit: Boolean = false) {
        val client = ts ?: return
        val snapshot = latestSnapshot ?: return
        if (!client.connected() || tsBusy || afkPending) return
        if (externalAfkExit && !mutedSpeaker) return
        if (!externalAfkExit && !afkActionGate.accept(android.os.SystemClock.elapsedRealtime())) return
        stopBrowseHold(true)
        stopHardwarePtt()
        val entering = !mutedSpeaker
        if (entering) {
            beforeAfk = snapshot.activeId
            mutedSpeaker = true
            client.setLocalSilence(true)
            client.setVolume(0f)
        }
        afkPending = true
        refreshMuteUi()
        client.logUi("AFK requested=$entering channel=${snapshot.activeId}")
        client.signalAfk(entering) { result -> runOnUiThread {
            if (isDestroyed || ts !== client) return@runOnUiThread
            afkPending = false
            if (result.isSuccess) {
                mutedSpeaker = entering
                if (!entering) beforeAfk = null
            } else {
                // Fail closed: keep local audio muted until a successful unmute.
                mutedSpeaker = true
                Toast.makeText(this, "AFK-status ikke bekreftet. Prøv igjen.", Toast.LENGTH_LONG).show()
            }
            client.setLocalSilence(mutedSpeaker)
            applyAudioSettings()
            RadioService.session?.takeIf { it.client === client }?.let {
                it.muted = mutedSpeaker
                it.beforeAfk = beforeAfk
            }
            refreshMuteUi()
            if (!client.connected()) lostConnection(client)
        } }
    }
    private data class ReportedVolume(val current: Int, val min: Int?, val max: Int) {
        override fun toString() = "$current (min=${min ?: "ukjent"}, max=$max)"
    }

    private val volumeLogHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var lastReportedVolume: Pair<ReportedVolume, ReportedVolume>? = null
    private val volumeLogPoll = object : Runnable {
        override fun run() {
            val audio = getSystemService(AudioManager::class.java)
            if (audio != null) {
                fun read(stream: Int) = ReportedVolume(
                    audio.getStreamVolume(stream),
                    if (Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(stream) else null,
                    audio.getStreamMaxVolume(stream)
                )
                val levels = read(AudioManager.STREAM_MUSIC) to read(AudioManager.STREAM_VOICE_CALL)
                val previous = lastReportedVolume
                if (levels != previous) {
                    lastReportedVolume = levels
                    DiagnosticJournal.write(this@MainActivity,
                        "RX_VOLUME event=${if (previous == null) "startup" else "changed"} " +
                            "model=${Build.MODEL} media=${levels.first} voiceCall=${levels.second}")
                }
            }
            volumeLogHandler.postDelayed(this, 1000L)
        }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.repeatCount == 0 && event.keyCode in listOf(
                android.view.KeyEvent.KEYCODE_VOLUME_UP,
                android.view.KeyEvent.KEYCODE_VOLUME_DOWN,
                android.view.KeyEvent.KEYCODE_VOLUME_MUTE
            )) {
            DiagnosticJournal.write(this,
                "RX_VOLUME event=key model=${Build.MODEL} key=${event.keyCode} action=${event.action}")
        }
        val action = learnAction
        if (action != null) {
            if (event.keyCode in listOf(android.view.KeyEvent.KEYCODE_BACK, android.view.KeyEvent.KEYCODE_HOME, android.view.KeyEvent.KEYCODE_POWER, android.view.KeyEvent.KEYCODE_VOLUME_UP, android.view.KeyEvent.KEYCODE_VOLUME_DOWN)) return super.dispatchKeyEvent(event)
            learnedEvent = true
            if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) learnedDown = HardwareButton(event.keyCode,event.scanCode)
            if ((event.action == android.view.KeyEvent.ACTION_UP && !event.isCanceled && (learnedDown?.matches(event.keyCode,event.scanCode) == true || action != "ptt" && event.keyCode in listOf(19,20))) || action != "ptt" && event.keyCode == 27 && event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val key = learnedDown ?: HardwareButton(event.keyCode, event.scanCode)
                val conflict = hardwareStates.keys.firstOrNull { it != action && binding(it) == key }
                if (conflict != null) {
                    learnDialog?.setMessage("Knappen er allerede i bruk: " + hardwareLabels[hardwareStates.keys.toList().indexOf(conflict)] + ". Velg en annen knapp.")
                    DiagnosticJournal.write(this, "HW conflict model=${android.os.Build.MODEL} action=$action existing=$conflict key=${key.keyCode} scan=${key.scanCode}")
                    DiagnosticJournal.requestUpload(this)
                    learnedDown = null
                    return true
                }
                saveBinding(action,key)
                learnSaved = true
                DiagnosticJournal.write(this, "HW learned manufacturer=${android.os.Build.MANUFACTURER} model=${android.os.Build.MODEL} action=$action key=${key.keyCode} scan=${key.scanCode}")
                DiagnosticJournal.requestUpload(this)
                learnDialog?.dismiss()
                Toast.makeText(this,"Knapp lagret: " + hardwareLabels[hardwareStates.keys.toList().indexOf(action)] + " (${key.keyCode}/${key.scanCode})",Toast.LENGTH_SHORT).show()
            }
            return true
        }
        // Keep key transitions and sparse repeat samples; never change the actual key handling.
        if (event.repeatCount == 0 || event.isCanceled || event.repeatCount % 100 == 0)
            DiagnosticJournal.write(this, "HW action=${event.action} key=${event.keyCode} scan=${event.scanCode} source=${event.source} device=${event.deviceId} repeat=${event.repeatCount} cancelled=${event.isCanceled}")
        if (handleHardwareSignal(event.keyCode, event.scanCode, event.action, event.repeatCount, event.isCanceled, "key")) return true
        return super.dispatchKeyEvent(event)
    }
    private fun setupPanelOrConnecting() = connecting || !::setupPanel.isInitialized || setupPanel.visibility == View.VISIBLE || ts?.connected() != true
    private fun configureButtons() {
        stopHardwarePtt()
        val actions = hardwareStates.keys.toList()
        AlertDialog.Builder(this).setTitle("Radioknapper")
            .setItems((hardwareLabels.mapIndexed { i, label ->
                "$label: " + (binding(actions[i])?.let { "${it.keyCode}/${it.scanCode}" } ?: "Ikke satt")
            } + listOf("Test en knapp", "Nullstill knappene")).toTypedArray()) { _, i ->
                when (i) {
                    actions.size -> captureRadioButtons()
                    actions.size + 1 -> AlertDialog.Builder(this).setTitle("Nullstill innlærte knapper?")
                        .setNegativeButton("Avbryt",null)
                        .setPositiveButton("Nullstill") { _, _ ->
                            val edit = prefs.edit()
                            actions.forEach { edit.remove("ts_button_${it}_code").remove("ts_button_${it}_scan") }
                            edit.apply()
                            configureButtons()
                        }.show()
                    else -> {
                        val action = actions[i]
                        val options = if (action == "ptt") arrayOf("Lær inn PTT", "Slett tildeling") else arrayOf("Lær inn knapp", "Kort trykk", "Langt trykk", "Slett tildeling")
                        AlertDialog.Builder(this).setTitle(hardwareLabels[i]).setItems(options) { _, choice ->
                            when {
                                choice == 0 -> learnButton(action)
                                choice == options.lastIndex -> prefs.edit().putInt("ts_button_${action}_code", -2).putInt("ts_button_${action}_scan", -2).remove("button_${action}_short").remove("button_${action}_long").apply()
                                choice == 1 -> programAction(action)
                                choice == 2 -> programAction(action, true)
                            }
                        }.show()
                    }
                }
            }.setNegativeButton("Lukk", null).show()
    }

    private fun learnButton(action: String) {
        stopHardwarePtt()
        val index = hardwareStates.keys.toList().indexOf(action)
        if (index < 0) return
        learnAction = action
        learnedDown = null
        learnedEvent = false
        learnSaved = false
        val dialog = AlertDialog.Builder(this).setTitle(hardwareLabels[index])
            .setMessage("Trykk og slipp ønsket fysisk knapp. Ingen tale sendes under innlæring. Hvis ingenting skjer, mottar ikke appen knappesignalet.")
            .setNegativeButton("Avbryt", null).create()
        learnDialog = dialog
        val timeout = Runnable {
            if (dialog.isShowing && !learnSaved) {
                dialog.setMessage(if (learnedEvent) "Knapp registrert, men ikke lagret. Prøv å trykke og slippe en annen knapp." else "Ingen knappesignaler mottatt. Prøv en annen knapp, eller sjekk radioens knappeinnstillinger.")
                DiagnosticJournal.write(this, "HW learn timeout model=${android.os.Build.MODEL} action=$action event=$learnedEvent")
                DiagnosticJournal.requestUpload(this)
            }
        }
        dialog.setOnKeyListener { _, _, event ->
            if (event.keyCode in listOf(android.view.KeyEvent.KEYCODE_BACK, android.view.KeyEvent.KEYCODE_HOME, android.view.KeyEvent.KEYCODE_POWER, android.view.KeyEvent.KEYCODE_VOLUME_UP, android.view.KeyEvent.KEYCODE_VOLUME_DOWN)) false
            else this@MainActivity.dispatchKeyEvent(event)
        }
        dialog.setOnDismissListener {
            refreshHandler.removeCallbacks(timeout)
            if (!learnSaved) {
                DiagnosticJournal.write(this, "HW learn ended model=${android.os.Build.MODEL} action=$action event=$learnedEvent")
                DiagnosticJournal.requestUpload(this)
            }
            learnAction = null; learnedDown = null; learnDialog = null
        }
        dialog.show()
        refreshHandler.postDelayed(timeout, 10000L)
    }

    private fun favoriteLabel(slot: Int): String {
        val name = latestSnapshot?.channels?.firstOrNull { it.id == prefs.getInt("favorite_$slot", -1) }?.name ?: "Ikke satt"
        val key = binding("f$slot")?.let { " · knapp ${it.keyCode}/${it.scanCode}" } ?: " · ingen fysisk knapp"
        return "P$slot – $name$key"
    }
    private fun saveFavoriteDialog() {
        val snap = latestSnapshot ?: return
        val active = snap.channels.firstOrNull { it.id == snap.activeId } ?: return
        if (ts?.canBrowse(active) != true || previewId != null || tsBusy || mutedSpeaker || afkPending) {
            Toast.makeText(this, "Vent til aktiv kanal er tilgjengelig", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this).setTitle("Lagre ${active.name} som favoritt")
            .setItems((1..3).map { favoriteLabel(it) }.toTypedArray()) { _, i ->
                val slot = i + 1
                prefs.edit().putInt("favorite_$slot", active.id).apply()
                DiagnosticJournal.write(this, "FAVORITE saved slot=$slot channel=${active.id} model=${android.os.Build.MODEL}")
                DiagnosticJournal.requestUpload(this)
                AlertDialog.Builder(this).setTitle("Favoritt P$slot lagret")
                    .setMessage("Vil du knytte en fysisk knapp til denne favoritten? På håndholdt radio kan du prøve en ledig talltast.")
                    .setPositiveButton("Lær inn knapp") { _, _ -> learnButton("f$slot") }
                    .setNegativeButton("Ikke nå", null).show()
            }.setNegativeButton("Avbryt", null).show()
    }

    private fun captureRadioButtons() {
        stopHardwarePtt()
        val events = ArrayDeque<String>()
        val instruction = "Trykk og slipp én fysisk knapp om gangen. PTT er av mens du tester."
        val dialog = AlertDialog.Builder(this).setTitle("Test en radioknapp").setMessage(instruction)
            .setPositiveButton("Ferdig", null).create()
        dialog.setOnKeyListener { _, _, event ->
            if (event.keyCode == android.view.KeyEvent.KEYCODE_BACK ||
                event.keyCode == android.view.KeyEvent.KEYCODE_POWER ||
                event.keyCode == android.view.KeyEvent.KEYCODE_HOME) false
            else {
                val type = when (event.action) {
                    android.view.KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) "Trykk" else null
                    android.view.KeyEvent.ACTION_UP -> "Slipp"
                    else -> null
                }
                if (type != null) {
                    val row = "$type · kode ${event.keyCode} · skann ${event.scanCode}"
                    if (events.size == 6) events.removeFirst()
                    events.addLast(row)
                    dialog.setMessage(events.joinToString("\n"))
                    DiagnosticJournal.write(this, "HW TEST model=${android.os.Build.MODEL} action=${event.action} key=${event.keyCode} scan=${event.scanCode} cancelled=${event.isCanceled}")
                }
                true
            }
        }
        dialog.setOnDismissListener { if (events.isNotEmpty()) DiagnosticJournal.requestUpload(this) }
        dialog.show()
    }
    private lateinit var muteButton: Button
    private var screenRoot: LinearLayout? = null
    private fun receiveGain() = prefs.getInt("rx_gain", 100) / 100f
    private fun txAttenuationDb() = prefs.getInt("tx_attenuation_db", 0).let { if (it in listOf(0, 3, 6, 9)) it else 0 }
    private fun txGainDb() = prefs.getInt("tx_gain_db", 0).coerceIn(-12, 12)
    private fun txEqDb() = prefs.getInt("tx_eq_db", 0).coerceIn(-24, 0)
    private fun txUseMic() = prefs.getBoolean("tx_use_mic", true)
    private fun txDoubleLockEnabled() = prefs.getBoolean("tx_double_lock", true)
    private fun txSpeexDb() = prefs.getInt("tx_speex_db", -10).takeIf { it in listOf(0, -10, -20, -30) } ?: 0
    private fun applyAudioSettings() {
        ts?.setAudioOptions(txAttenuationDb(), prefs.getInt("tx_bitrate", 48000), txUseMic(), txSpeexDb(), txGainDb(), txEqDb())
        ts?.setTxDoubleLock(txDoubleLockEnabled())
        ts?.setLocalSilence(mutedSpeaker)
        ts?.setVolume(if (mutedSpeaker) 0f else receiveGain())
        ts?.setReceiveAgc(prefs.getBoolean("rx_agc", true))
        ts?.setAutoMute(prefs.getBoolean("auto_waiting_mute", false))
        ts?.logEffectiveAudioSettings(receiveGain())
    }
    internal fun showTxLevel(): AlertDialog {
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(12)) }
        fun choices(title: String, options: List<Pair<String, Int>>, selected: Int, onChange: (Int) -> Unit) {
            panel.addView(text(title, 18f, navy))
            panel.addView(android.widget.RadioGroup(this).apply {
                options.forEach { (label, value) ->
                    addView(android.widget.RadioButton(this@MainActivity).apply {
                        id = View.generateViewId()
                        text = label
                        isChecked = value == selected
                        setOnClickListener { onChange(value) }
                    })
                }
            })
        }
        choices("Opptakskilde", listOf("Voice Recognition" to 0, "MIC (standard)" to 1), if (txUseMic()) 1 else 0) {
            prefs.edit().putBoolean("tx_use_mic", it == 1).apply()
            applyAudioSettings()
        }
        choices("Speex-støydemping", listOf("Av" to 0, "Lav (standard)" to -10, "Middels" to -20, "Høy" to -30), txSpeexDb()) {
            prefs.edit().putInt("tx_speex_db", it).apply()
            applyAudioSettings()
        }
        fun txGainText(db: Int) = "TX-forsterkning: ${if (db > 0) "+" else ""}$db dB"
        val gainLabel = text(txGainText(txGainDb()), 18f, navy)
        panel.addView(gainLabel)
        panel.addView(android.widget.SeekBar(this).apply {
            contentDescription = "TX-forsterkning"
            max = 24
            progress = txGainDb() + 12
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: android.widget.SeekBar?, value: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val db = value - 12
                    gainLabel.text = txGainText(db)
                    prefs.edit().putInt("tx_gain_db", db).apply()
                    applyAudioSettings()
                    DiagnosticJournal.write(this@MainActivity, "TX settings gainDb=$db eqDb=${txEqDb()}")
                }
                override fun onStartTrackingTouch(bar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(bar: android.widget.SeekBar?) {}
            })
        })
        panel.addView(text("−12 til +12 dB. 0 dB er standard. Pluss øker også bakgrunnsstøy.", 14f, muted))
        val eqLabel = text("TX-diskant: ${txEqDb()} dB", 18f, navy)
        panel.addView(eqLabel)
        panel.addView(android.widget.SeekBar(this).apply {
            contentDescription = "TX-diskant"
            max = 24
            progress = txEqDb() + 24
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: android.widget.SeekBar?, value: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val db = value - 24
                    eqLabel.text = "TX-diskant: $db dB"
                    prefs.edit().putInt("tx_eq_db", db).apply()
                    applyAudioSettings()
                }
                override fun onStartTrackingTouch(bar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(bar: android.widget.SeekBar?) {
                    DiagnosticJournal.write(this@MainActivity, "TX settings gainDb=${txGainDb()} eqDb=${txEqDb()}")
                }
            })
        })
        panel.addView(text("−24 til 0 dB. 0 dB er standard. Gjelder fra neste PTT.", 14f, muted))
        val levels = listOf(0, 3, 6, 9)
        panel.addView(text("Mikrofondemping", 18f, navy))
        val group = android.widget.RadioGroup(this)
        levels.forEach { db ->
            group.addView(android.widget.RadioButton(this).apply {
                id = View.generateViewId()
                text = if (db == 0) "0 dB – standard" else "−$db dB"
                isChecked = db == txAttenuationDb()
                setOnClickListener {
                    prefs.edit().putInt("tx_attenuation_db", db).apply()
                    applyAudioSettings()
                    DiagnosticJournal.write(this@MainActivity, "TX settings attenuationDb=$db bitrate=${prefs.getInt("tx_bitrate", 48000)}")
                }
            })
        }
        panel.addView(group)
        val label = text("Sendebitrate: ${prefs.getInt("tx_bitrate", 48000)/1000} kbit/s", 18f, navy)
        panel.addView(label)
        panel.addView(android.widget.SeekBar(this).apply {
            max = 16
            progress = ((prefs.getInt("tx_bitrate", 48000) - 16000) / 2000).coerceIn(0, 16)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: android.widget.SeekBar?, value: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val rate = 16000 + value * 2000
                    label.text = "Sendebitrate: ${rate/1000} kbit/s"
                    prefs.edit().putInt("tx_bitrate", rate).apply()
                    applyAudioSettings()
                }
                override fun onStartTrackingTouch(bar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(bar: android.widget.SeekBar?) {
                    DiagnosticJournal.write(this@MainActivity, "TX settings attenuationDb=${txAttenuationDb()} bitrate=${prefs.getInt("tx_bitrate", 48000)}")
                }
            })
        })
        panel.addView(text("16–48 kbit/s. Endringer gjelder fra neste PTT.", 14f, muted))
        val testButton = Button(this).apply {
            text = "TEST – DIGITAL STILLHET"
            isEnabled = ts?.connected() == true && !mutedSpeaker && !afkPending
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        if (!silenceTestHeld && ts?.connected() == true && !tsBusy &&
                            !mutedSpeaker && !afkPending && ts?.pressSilenceTest() == true) {
                            silenceTestHeld = true
                            text = "SENDER STILLHET – SLIPP FOR Å STOPPE"
                            parent.requestDisallowInterceptTouchEvent(true)
                            postDelayed(silenceTestTimeout, 10_000L)
                        }
                    }
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL,
                    android.view.MotionEvent.ACTION_POINTER_UP -> stopSilenceTest()
                }
                true
            }
        }
        silenceTestButton = testButton
        panel.addView(testButton)

        val scrolling = ScrollView(this).apply { addView(panel) }
        val dialog = AlertDialog.Builder(this).setTitle("Mikrofoninnstillinger").setView(scrolling).setPositiveButton("Lukk", null).create()
        dialog.setOnDismissListener {
            stopSilenceTest()
            if (silenceTestButton === testButton) silenceTestButton = null
        }
        dialog.show()
        return dialog
    }
    private fun showReceiveVolume() {
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(12)) }
        val manager = getSystemService(AudioManager::class.java)
        panel.addView(text("Høyttalervolum", 18f, navy))
        panel.addView(android.widget.SeekBar(this).apply {
            max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            progress = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: android.widget.SeekBar?, value: Int, fromUser: Boolean) { if (fromUser) manager.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0) }
                override fun onStartTrackingTouch(bar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(bar: android.widget.SeekBar?) {}
            })
        })
        val rxLabel = text("Mottaksnivå: ${prefs.getInt("rx_gain", 100)} %", 18f, navy)
        panel.addView(rxLabel)
        panel.addView(android.widget.SeekBar(this).apply {
            max = 200; progress = prefs.getInt("rx_gain", 100)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: android.widget.SeekBar?, value: Int, fromUser: Boolean) { if (fromUser) { rxLabel.text = "Mottaksnivå: $value %"; prefs.edit().putInt("rx_gain", value).apply(); applyAudioSettings() } }
                override fun onStartTrackingTouch(bar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(bar: android.widget.SeekBar?) {}
            })
        })
        panel.addView(android.widget.CheckBox(this).apply {
            text = "Automatisk lydutjevning (RX AGC)"
            isChecked = prefs.getBoolean("rx_agc", true)
            setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean("rx_agc", checked).apply(); applyAudioSettings() }
        })
        val scrolling = ScrollView(this).apply { addView(panel) }
        AlertDialog.Builder(this).setTitle("Lydinnstillinger").setView(scrolling).setPositiveButton("Lukk", null).show()
    }
    private fun checkForUpdates() {
        UpdateInstaller(this, releaseApi).check()
    }

    override fun onDestroy() {
        volumeLogHandler.removeCallbacks(volumeLogPoll)
        refreshHandler.removeCallbacksAndMessages(null)
        val client = ts
        RadioService.session?.takeIf { it.client === client }?.let {
            it.snapshot = latestSnapshot
            it.muted = mutedSpeaker
            it.beforeAfk = beforeAfk
        }
        if (client != null && RadioService.session?.client !== client) client.close()
        ts = null
        DiagnosticJournal.write(this, "APP destroy")
        DiagnosticJournal.requestUpload(this)
        audioRoute?.close()
        runCatching { unregisterReceiver(radioSignals) }
        super.onDestroy()
    }

    private var ts: TeamSpeakConnection? = null
    private lateinit var pttButton: Button
    override fun onPause() {
        stopHardwarePtt()
        if (::pttButton.isInitialized) pttButton.text = "HOLD INNE FOR Å SNAKKE"
        DiagnosticJournal.write(this, "APP pause")
        DiagnosticJournal.requestUpload(this)
        super.onPause()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) { stopHardwarePtt(); if (::pttButton.isInitialized) pttButton.text = "HOLD INNE FOR Å SNAKKE" }
    }
    private var connecting = false
    private var sessionProfile: TeamSpeakTestProfile? = null
    private var sessionPassword = ""
    private var reconnecting = false
    private var retryCount = 0
    private var previousLogs = ""
    private var restoreChannel: Int? = null
    private lateinit var logoutButton: Button
    private val navButtons = mutableListOf<Button>()
    private fun setRadioEnabled(enabled: Boolean) {
        updateConnectionBadge(enabled)
        pttButton.isEnabled = enabled && !mutedSpeaker && !afkPending
        silenceTestButton?.isEnabled = enabled && !mutedSpeaker && !afkPending
        navButtons.forEach { it.isEnabled = enabled && !mutedSpeaker && !afkPending }
        if (::muteButton.isInitialized) muteButton.isEnabled = enabled && !afkPending
    }
    private fun updateConnectionBadge(connected: Boolean) {
        if (!::connectionBadge.isInitialized) return
        connectionBadge.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
            setStroke(dp(3), if (connected) Color.rgb(73, 210, 115) else Color.rgb(238, 70, 70))
        }
        connectionBadge.contentDescription = if (connected) "OktoDrive TS, tilkoblet" else "OktoDrive TS, ikke tilkoblet"
    }
    private fun archive(client: TeamSpeakConnection) {
        previousLogs = (previousLogs + "\n--- SESSION ---\n" + client.diagnostics()).takeLast(400000)
    }
    private fun exitApp() {
        CrashReports.cleanExit(this)
        DiagnosticJournal.write(this, "APP explicit exit; reconnect disabled")
        stopHardwarePtt()
        logout()
        RemoteDiagnostics.stop()
        audioRoute?.close()
        finishAndRemoveTask()
    }
    internal fun logout() {
        DiagnosticJournal.write(this, "APP manual logout")
        prefs.edit().putBoolean("resume_session", false).apply()
        sessionProfile = null
        sessionPassword = ""
        reconnecting = false
        connecting = false
        restoreChannel = null
        mutedSpeaker = false
        beforeAfk = null
        afkPending = false
        refreshHandler.removeCallbacksAndMessages(null)
        val old = ts
        RadioService.stop(this)
        ts = null
        mumbleConnected = false
        tsBusy = false
        latestSnapshot = null
        requestedChannelId = null
        setRadioEnabled(false)
        refreshMuteUi()
        logoutButton.isEnabled = false
        setupPanel.visibility = View.VISIBLE
        activeChannelText.text = "Ingen kanal"
        lastSpeakerName.clear()
        lastVoiceName = ""
        speakerText.text = "Logget av"
        speakerText.setTextColor(Color.WHITE)
        connectionStatus.text = "● Logget av"
        connectionStatus.setTextColor(Color.rgb(190,55,45))
        connectButton.text = "KOBLE TIL TEAMSPEAK"
        connectButton.isEnabled = old == null
        old?.logUi("Manual logout; reconnect cancelled")
        DiagnosticJournal.requestUpload(this)
        old?.close { runOnUiThread { archive(old); if (ts == null && sessionProfile == null) connectButton.isEnabled = true } }
    }
    private fun lostConnection(client: TeamSpeakConnection) {
        if (ts !== client || reconnecting) return
        client.logUi("Detected connection loss; disabling radio")
        DiagnosticJournal.requestUpload(this)
        restoreChannel = if (mutedSpeaker) null else latestSnapshot?.activeId ?: restoreChannel
        afkPending = false
        reconnecting = true
        mumbleConnected = false
        tsBusy = false
        setRadioEnabled(false)
        connectionStatus.text = "● Forbindelse brutt – kobler til på nytt"
        connectionStatus.setTextColor(Color.rgb(180,120,15))
        refreshHandler.removeCallbacksAndMessages(null)
        lastSpeakerName.clear()
        lastVoiceName = ""
        ts = null
        client.close { runOnUiThread { archive(client); if (reconnecting) scheduleReconnect() } }
    }
    private fun networkAvailable(): Boolean {
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        val network = cm.activeNetwork ?: return false
        return cm.getNetworkCapabilities(network)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }
    private fun scheduleReconnect() {
        if (!prefs.getBoolean("auto_reconnect", true)) { reconnecting = false; return }
        val profile = sessionProfile ?: return
        if (!reconnecting || isDestroyed) return
        val delay = minOf(30000L, 3000L * (1L shl minOf(retryCount, 3)))
        retryCount++
        refreshHandler.postDelayed({
            if (reconnecting && sessionProfile === profile && ts == null && !isDestroyed) {
                if (!networkAvailable()) {
                    connectionStatus.text = "● Venter på nettverk"
                    previousLogs = (previousLogs + "\n" + java.time.Instant.now() + " RECONNECT skipped: no active internet network").takeLast(400000)
                    scheduleReconnect()
                } else {
                    connectionStatus.text = "● Nett tilgjengelig – kobler til på nytt"
                    startTeamSpeak(profile.host, profile.port, profile.nickname, sessionPassword)
                }
            }
        }, delay)
    }
    private fun passwordKey(): javax.crypto.SecretKey {
        val store = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("oktodrive-test-password", null) as? javax.crypto.SecretKey)?.let { return it }
        return javax.crypto.KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(android.security.keystore.KeyGenParameterSpec.Builder("oktodrive-test-password",
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    private fun loadTestPassword(): String = BuildConfig.TEST_SERVER_PASSWORD.ifBlank {
        runCatching {
            val bytes = android.util.Base64.decode(prefs.getString("test_password_encrypted", "").orEmpty(), android.util.Base64.NO_WRAP)
            require(bytes.size > 12)
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, passwordKey(), javax.crypto.spec.GCMParameterSpec(128, bytes.copyOfRange(0,12)))
            String(cipher.doFinal(bytes.copyOfRange(12,bytes.size)), Charsets.UTF_8)
        }.getOrDefault("")
    }
    private fun saveTestPassword(password: String) {
        if (BuildConfig.TEST_SERVER_PASSWORD.isNotEmpty()) return
        runCatching {
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, passwordKey())
            prefs.edit().putString("test_password_encrypted", android.util.Base64.encodeToString(cipher.iv + cipher.doFinal(password.toByteArray(Charsets.UTF_8)), android.util.Base64.NO_WRAP)).apply()
        }
    }
    private var lastDiagnostics = "Ingen tilkoblingsforsøk ennå."

    private var exportLogFilter = ""
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 901 && resultCode == RESULT_OK) {
            val destination = data?.data ?: return
            val filter = exportLogFilter
            DiagnosticJournal.uiIo.execute {
                val saved = runCatching {
                    checkNotNull(contentResolver.openOutputStream(destination)).bufferedWriter(Charsets.UTF_8).use {
                        DiagnosticJournal.exportRetained(applicationContext, filter, it)
                    }
                }.isSuccess
                runOnUiThread {
                    if (!isDestroyed) Toast.makeText(this,
                        if (saved) "Logg lagret" else "Kunne ikke lagre logg", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private var diagnosticsLoading = false
    private fun showDiagnostics(filter: String = "") {
        if (diagnosticsLoading) return
        diagnosticsLoading = true
        DiagnosticJournal.readPreview(this, filter) { preview ->
            runOnUiThread {
                diagnosticsLoading = false
                if (!isFinishing && !isDestroyed) showLogPreview(filter, preview)
            }
        }
    }

    private fun showLogPreview(filter: String, log: String) {
        AlertDialog.Builder(this).setTitle("Siste loggutdrag" + if (filter.isBlank()) "" else " · $filter")
            .setMessage(log.ifBlank { "Ingen treff i siste loggutdrag." })
            .setNegativeButton("Lukk", null)
            .setNeutralButton("Lagre logg") { _, _ ->
                exportLogFilter = filter
                try {
                    startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TITLE, "OktoDrive-TS-${BuildConfig.VERSION_NAME}-logg.txt")
                    }, 901)
                } catch (e: android.content.ActivityNotFoundException) {
                    DiagnosticJournal.write(this, "LOG_EXPORT_UNAVAILABLE type=ActivityNotFoundException")
                    Toast.makeText(this, "Radioen mangler filvelger. Bruk Kopier i loggvisningen.", Toast.LENGTH_LONG).show()
                    showLogPreview(filter, log)
                } catch (e: SecurityException) {
                    DiagnosticJournal.write(this, "LOG_EXPORT_UNAVAILABLE type=SecurityException")
                    Toast.makeText(this, "Kan ikke åpne filvelger. Bruk Kopier i loggvisningen.", Toast.LENGTH_LONG).show()
                    showLogPreview(filter, log)
                }
            }
            .setPositiveButton("Kopier") { _, _ ->
                val clipboard = getSystemService(android.content.ClipboardManager::class.java)
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("OktoDrive TS logg", log))
            }.show()
    }

    private fun startTeamSpeak(host: String, port: Int, name: String, password: String, resumeChannel: Int? = null, automaticStart: Boolean = false) {
        if (connecting) return
        DiagnosticJournal.write(this, "LOGIN_REQUEST model=${android.os.Build.MODEL} build=${BuildConfig.VERSION_CODE} rxGain=${receiveGain()} rxAgc=${prefs.getBoolean("rx_agc",true)} txLowerLevel=${prefs.getBoolean("tx_low_level",false)} reconnect=$reconnecting")
        DiagnosticJournal.requestUpload(this)
        if (!reconnecting && host.lowercase().trimEnd('.') !in setOf("ts.veiensvenner.no", "veiensvenner.no")) {
            Toast.makeText(this, "Ekstern server: $host. Teknisk diagnostikk inkluderer serveradresse, port og appversjon.", Toast.LENGTH_LONG).show()
        }
        if (!reconnecting) {
            sessionProfile = TeamSpeakTestProfile(host, port, name)
            sessionPassword = password
            restoreChannel = resumeChannel
            previousLogs = ""
            retryCount = 0
        }
        connecting = true
        updateConnectionBadge(false)
        logoutButton.isEnabled = true
        connectButton.isEnabled = false
        connectionStatus.text = "● Kobler til TeamSpeak …"
        if (!reconnecting) {
            try {
                RadioService.start(this)
            } catch (error: IllegalStateException) {
                connecting = false
                logoutButton.isEnabled = false
                connectButton.isEnabled = true
                connectionStatus.text = "● Åpne radioen for å koble til"
                DiagnosticJournal.write(this, "APP radio service start failed: ${error.javaClass.simpleName}")
                DiagnosticJournal.requestUpload(this)
                return
            }
        }
        val client = TeamSpeakConnection(applicationContext)
        val profile = TeamSpeakTestProfile(host, port, name)
        RadioService.session = RadioService.Session(client, profile, password)
        ts = client
        client.connect(profile, password) { result ->
            runOnUiThread {
                val session = RadioService.session?.takeIf { it.client === client }
                session?.snapshot = result.getOrNull()
                if (isDestroyed || ts !== client) {
                    if (isDestroyed && session != null && result.isFailure) {
                        client.close()
                        RadioService.stop(applicationContext)
                    }
                    return@runOnUiThread
                }
                connecting = false
                lastDiagnostics = client.diagnostics()
                connectButton.isEnabled = true
                result.fold(onSuccess = { names ->
                    val signedInName = profile.nickname.removeSuffix(" (Test)")
                    val rememberedName = prefs.getString("name", "")
                    val settings = prefs.edit().putString("name", signedInName)
                        .putBoolean("resume_session", true)
                    if (!signedInName.equals(rememberedName, ignoreCase = true)) settings.remove("last_channel")
                    settings.apply()
                    if (loadTestPassword() != password) saveTestPassword(password)
                    mumbleConnected = true
                    reconnecting = false
                    retryCount = 0
                    connectionStatus.text = "● Tilkoblet"
                    setRadioEnabled(true)
                    refreshMuteUi()
                    setupPanel.visibility = View.GONE
                    connectionStatus.setTextColor(Color.rgb(73, 210, 115))
                    connectButton.text = "KOBLE FRA"
                    channelList.removeAllViews()
                    if (restoreChannel == names.activeId) restoreChannel = null
                    renderTsSnapshot(names)
                    applyAudioSettings()
                    if (mutedSpeaker) client.signalAfk(true) { result -> client.logUi("AFK reconnect confirmed=${result.isSuccess}") }
                    refreshHandler.removeCallbacks(speakerTick)
                    refreshHandler.post(speakerTick)
                    scheduleTsRefresh(client)
                    scheduleLogCheckpoint(client, 0)
                    DiagnosticJournal.requestUpload(this)
                    val restore = restoreChannel
                    restoreChannel = null
                    if (restore != null && names.activeId != restore) {
                        if (mutedSpeaker) {
                            tsBusy = true
                            client.switchChannel(restore) { restored -> runOnUiThread {
                                if (ts !== client || isDestroyed) return@runOnUiThread
                                tsBusy = false
                                restored.onSuccess { renderTsSnapshot(it) }.onFailure { client.logUi("AFK restore failed") }
                            } }
                        } else selectTsChannel(restore)
                    }
                }, onFailure = { e ->
                    DiagnosticJournal.requestUpload(this)
                    ts = null
                    if ((reconnecting || automaticStart) && prefs.getBoolean("auto_reconnect", true) && AutoConnectPolicy.retryable(e)) {
                        reconnecting = true
                        connectionStatus.text = "● Tilkobling utsatt – prøver igjen"
                        connectButton.text = "KOBLE FRA"
                        DiagnosticJournal.write(this, "AUTO_CONNECT retry scheduled type=${e.javaClass.simpleName}")
                        client.close { runOnUiThread { archive(client); if (reconnecting) scheduleReconnect() } }
                        return@runOnUiThread
                    }
                    reconnecting = false
                    sessionProfile = null
                    sessionPassword = ""
                    connectButton.text = "KOBLE TIL TEAMSPEAK"
                    logoutButton.isEnabled = false
                    RadioService.stop(this)
                    client.close()
                    connectionStatus.text = "● TeamSpeak-tilkobling feilet"
                    connectionStatus.setTextColor(Color.rgb(190, 55, 45))
                    AlertDialog.Builder(this)
                        .setTitle("TeamSpeak")
                        .setMessage((e.localizedMessage ?: e.javaClass.simpleName) + "\n\n" + lastDiagnostics)
                        .setNegativeButton("Logg") { _, _ -> showDiagnostics() }
                        .setPositiveButton("OK", null).show()
                })
            }
        }
    }

    private val refreshHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var tsBusy = false
    private var requestedChannelId: Int? = null
    private var latestSnapshot: TeamSpeakConnection.Snapshot? = null
    private lateinit var speakerText: TextView
    private lateinit var setupPanel: LinearLayout
    private fun toggleSetup() { setupPanel.visibility = if (setupPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
    private var mutedSpeaker = false
    private val lastSpeakerName = LastSpeakerName()
    private var lastVoiceName = ""
    private var displayedTalker: Pair<Int, String>? = null
    private fun showSpeakerGain() {
        val client = ts ?: return
        val target = displayedTalker ?: return
        val uid = client.speakerUid(target.first)
        if (uid == null || uid != target.second) {
            Toast.makeText(this, "Brukeridentitet er ikke tilgjengelig", Toast.LENGTH_SHORT).show()
            return
        }
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(12)) }
        val initial = client.speakerGain(uid)
        fun dbFor(p: Int) = if (p <= 20) p - 20 else kotlin.math.round((p - 20) * 6.0 / 20.0).toInt()
        fun progressFor(db: Int) = if (db <= 0) 20 + db else 20 + kotlin.math.round(db * 20.0 / 6.0).toInt()
        fun labelFor(db: Int) = "Individuelt nivå: ${if (db > 0) "+" else ""}$db dB"
        val label = text(labelFor(initial), 18f, navy)
        panel.addView(label)
        val slider = android.widget.SeekBar(this).apply {
            max = 40; progress = progressFor(initial)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: android.widget.SeekBar?, value: Int, fromUser: Boolean) {
                    if (fromUser) { val db = dbFor(value); client.setSpeakerGain(uid, db); label.text = labelFor(db) }
                }
                override fun onStartTrackingTouch(bar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(bar: android.widget.SeekBar?) {}
            })
        }
        panel.addView(slider)
        panel.addView(text("Demp                 0 dB                 Forsterk", 14f, navy))
        panel.addView(Button(this).apply {
            text = "Tilbakestill til 0 dB"
            setOnClickListener { slider.progress = 20; client.setSpeakerGain(uid, 0); label.text = labelFor(0) }
        })
        AlertDialog.Builder(this).setTitle(client.speakerName(target.first)).setView(panel).setPositiveButton("Lukk", null).show()
    }
    private val speakerTick = object : Runnable {
        override fun run() {
            val client = ts
            if (client != null && mumbleConnected && !client.connected()) { lostConnection(client); return }
            val voice = client?.voiceStatus()
            val voiceActive = voice != null &&
                android.os.SystemClock.elapsedRealtime() - voice.second < 900
            if (voice != null) {
                val identity = client?.speakerIdentity(voice.first).orEmpty()
                val resolved = client?.speakerName(voice.first).orEmpty()
                lastVoiceName = lastSpeakerName.update(voice.first, identity, resolved)
            }
            displayedTalker = if (voice != null && !mutedSpeaker && !afkPending && client?.isTransmitting() != true)
                client?.speakerUid(voice.first)?.let { voice.first to it } else null
            if (::serverCountText.isInitialized) {
                val visible = prefs.getBoolean("show_counts", true)
                serverCountText.text = if (visible) "▤  ${client?.serverUserCount() ?: "?"}" else ""
                channelCountText.text = if (visible) "♟  ${client?.channelUserCount() ?: "?"}" else ""
                favoriteHints.forEachIndexed { index, hint ->
                    hint.text = if (!prefs.getBoolean("show_hints", true)) "" else hintLabel(index + 1)
                }
            }

            val label = when {
                afkPending -> "Bytter kanal …"
                mutedSpeaker -> "Mute / AFK"
                client?.isTransmitting() == true -> "Du snakker"
                voiceActive -> lastVoiceName
                mumbleConnected -> lastVoiceName.ifBlank { "Lytter …" }
                else -> "Ikke tilkoblet"
            }
            if (::speakerText.isInitialized) {
                if (speakerText.text.toString() != label) speakerText.text = label
                val speaking = !afkPending && !mutedSpeaker &&
                    (client?.isTransmitting() == true || voiceActive)
                speakerText.setTextColor(if (speaking) Color.rgb(85, 235, 105) else Color.WHITE)
            }
            refreshTouchPresets()
            refreshHandler.postDelayed(this, 250)
        }
    }
    private var previewId: Int? = null
    private var holdDirection = 0
    private var previewDirection = 1
    private val finishBrowse = Runnable { commitBrowse() }
    private val repeatBrowse = object : Runnable {
        override fun run() {
            if (holdDirection == 0) return
            browseChannel(holdDirection)
            refreshHandler.postDelayed(this, 150)
        }
    }
    private fun startBrowseHold(direction: Int) {
        holdDirection = direction
        browseChannel(direction)
        refreshHandler.removeCallbacks(repeatBrowse)
        refreshHandler.postDelayed(repeatBrowse, 350)
    }
    private fun stopBrowseHold(cancel: Boolean) {
        holdDirection = 0
        refreshHandler.removeCallbacks(repeatBrowse)
        if (cancel) { refreshHandler.removeCallbacks(finishBrowse); previewId = null; restoreChannelLabel() }
        else if (previewId != null) { refreshHandler.removeCallbacks(finishBrowse); refreshHandler.postDelayed(finishBrowse, 250) }
    }
    private fun restoreChannelLabel() {
        if (!::activeChannelText.isInitialized) return
        val snap = latestSnapshot ?: return
        activeChannelText.text = snap.channels.firstOrNull { it.id == snap.activeId }?.name ?: "Ukjent kanal"
    }
    private fun browseChannel(direction: Int) {
        val snap = latestSnapshot ?: return
        val client = ts ?: return
        if (mutedSpeaker || afkPending || client.isTransmitting() || !client.connected()) return
        val items = snap.channels.filter { client.canBrowse(it) }
        if (items.isEmpty()) return
        val index = items.indexOfFirst { it.id == (previewId ?: snap.activeId) }
        val origin = if (index < 0) { if (direction > 0) -1 else 0 } else index
        val next = items[(origin + direction + items.size) % items.size]
        previewId = next.id
        previewDirection = direction
        activeChannelText.text = next.name
        refreshHandler.removeCallbacks(finishBrowse)
        if (holdDirection == 0) refreshHandler.postDelayed(finishBrowse, 250)
    }
    private fun commitBrowse() {
        val target = previewId ?: return
        val client = ts ?: return
        val snap = latestSnapshot ?: return
        if (mutedSpeaker || afkPending || client.isTransmitting() || !client.connected()) { previewId = null; restoreChannelLabel(); return }
        if (tsBusy) { refreshHandler.postDelayed(finishBrowse, 150); return }
        previewId = null
        if (target == snap.activeId) { restoreChannelLabel(); return }
        val index = snap.channels.indexOfFirst { it.id == target }
        if (index < 0) { restoreChannelLabel(); return }
        val size = snap.channels.size
        val ids = (0 until size).map { snap.channels[(index + previewDirection * it + size) % size].id }
        client.logUi("BROWSE commit target=$target direction=$previewDirection")
        tsBusy = true
        client.browse(ids) { result -> runOnUiThread {
            if (isDestroyed || ts !== client) return@runOnUiThread
            tsBusy = false
            if (!client.connected()) { lostConnection(client); return@runOnUiThread }
            result.onSuccess { renderTsSnapshot(it) }.onFailure { Toast.makeText(this, it.localizedMessage ?: "Kanalbytte mislyktes", Toast.LENGTH_SHORT).show() }
            if (previewId == null) restoreChannelLabel()
        } }
    }
    private fun selectFavorite(slot: Int) {
        val snap = latestSnapshot ?: return
        val id = prefs.getInt("favorite_$slot", -1)
        val target = snap.channels.firstOrNull { it.id == id }
        if (target == null) { Toast.makeText(this, "Favoritt $slot er ikke satt", Toast.LENGTH_SHORT).show(); return }
        if (ts?.canBrowse(target) != true) { Toast.makeText(this, "Favorittkanalen er ikke tilgjengelig", Toast.LENGTH_SHORT).show(); return }
        selectTsChannel(id)
    }
    private fun showFavorites() {
        if (latestSnapshot == null) return
        val options = (1..3).map { favoriteLabel(it) } + listOf("Lagre aktiv kanal som favoritt", "Programmer fysisk favorittknapp")
        AlertDialog.Builder(this).setTitle("Favorittkanaler").setItems(options.toTypedArray()) { _, i ->
            when (i) {
                0, 1, 2 -> selectFavorite(i + 1)
                3 -> saveFavoriteDialog()
                4 -> AlertDialog.Builder(this).setTitle("Velg favorittknapp")
                    .setItems((1..3).map { favoriteLabel(it) }.toTypedArray()) { _, slot -> learnButton("f${slot+1}") }
                    .setNegativeButton("Avbryt", null).show()
            }
        }.setNegativeButton("Lukk", null).show()
    }
    private fun showChannelUsers() {
        val client = ts ?: return
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(8)) }
        panel.addView(android.widget.CheckBox(this).apply {
            text = "Demp sammenhengende sending etter 3 min i venterommet"
            isChecked = prefs.getBoolean("auto_waiting_mute", false)
            setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean("auto_waiting_mute", checked).apply(); client.setAutoMute(checked) }
        })
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(rows)
        val dialog = AlertDialog.Builder(this).setTitle("Brukere i kanalen").setView(ScrollView(this).apply { addView(panel) }).setPositiveButton("Lukk", null).create()
        var previous = emptyList<TeamSpeakConnection.LocalUser>()
        val update = object : Runnable {
            override fun run() {
                if (!dialog.isShowing || ts !== client) return
                val users = client.localUsers()
                if (users != previous || rows.childCount == 0) {
                    previous = users
                    rows.removeAllViews()
                    if (users.isEmpty()) rows.addView(text("Ingen andre brukere i kanalen", 15f, navy))
                    users.forEach { user ->
                        rows.addView(Button(this@MainActivity).apply {
                            text = (if (user.muted) "Dempet: " else if (user.speaking) "Snakker: " else "") + user.name + (if (user.muted) " – slå på lyd" else " – demp")
                            isAllCaps = false
                            if (user.speaking && !user.muted) setTextColor(Color.rgb(30,130,65))
                            setOnClickListener { client.muteUser(user.id, !user.muted); previous = emptyList() }
                        })
                    }
                }
                refreshHandler.postDelayed(this, 700)
            }
        }
        dialog.setOnDismissListener { refreshHandler.removeCallbacks(update) }
        dialog.show()
        refreshHandler.post(update)
    }
    private fun selectTsChannel(id: Int) {
        val client = ts ?: return
        if (tsBusy || mutedSpeaker || afkPending || client.isTransmitting() || !client.connected()) return
        stopBrowseHold(true)
        client.logUi("Direct channel selection id=$id")
        tsBusy = true
        client.switchChannel(id) { result ->
            runOnUiThread {
                tsBusy = false
                if (isDestroyed || ts !== client) return@runOnUiThread
                result.onSuccess { lastSpeakerName.clear(); lastVoiceName = ""; renderTsSnapshot(it) }.onFailure {
                    Toast.makeText(this, "Kanalbytte avvist: ${it.localizedMessage}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    private fun showChannelPicker() {
        val items = latestSnapshot?.channels.orEmpty().filter { ts?.canBrowse(it) == true }
        if (items.isEmpty()) { Toast.makeText(this, "Ingen kanaler mottatt", Toast.LENGTH_SHORT).show(); return }
        AlertDialog.Builder(this).setTitle("Velg kanal").setItems(items.map { it.name }.toTypedArray()) { _, i -> selectTsChannel(items[i].id) }.show()
    }

    private fun scheduleLogCheckpoint(client: TeamSpeakConnection, count: Int) {
        refreshHandler.postDelayed({
            if (isDestroyed || ts !== client || !client.connected()) return@postDelayed
            client.logUi("Periodic diagnostics checkpoint ${count + 1}; elapsed=${(count + 1) * 5} min")
            if (count == 5) client.logUi("30-minute diagnostics checkpoint")
            DiagnosticJournal.requestUpload(this)
            scheduleLogCheckpoint(client, count + 1)
        }, 300000L)
    }
    private fun scheduleTsRefresh(client: TeamSpeakConnection) {
        refreshHandler.postDelayed({
            if (isDestroyed || ts !== client || !mumbleConnected) return@postDelayed
            if (!client.connected()) { lostConnection(client); return@postDelayed }
            if (tsBusy) { scheduleTsRefresh(client); return@postDelayed }
            tsBusy = true
            client.refresh { result ->
                runOnUiThread {
                    tsBusy = false
                    if (isDestroyed || ts !== client) return@runOnUiThread
                    result.onSuccess { renderTsSnapshot(it) }
                    if (!client.connected()) { lostConnection(client); return@runOnUiThread }
                    scheduleTsRefresh(client)
                }
            }
        }, 1000L)
    }

    private fun renderTsSnapshot(snapshot: TeamSpeakConnection.Snapshot) {
        if (latestSnapshot == snapshot) return
        val previous = latestSnapshot
        val oldChannel = previous?.channels?.firstOrNull { it.id == previous.activeId }
        val newChannel = snapshot.channels.firstOrNull { it.id == snapshot.activeId }
        val recoverAfk = shouldRecoverExternalAfkMove(
            mutedSpeaker, afkPending, oldChannel?.name, newChannel?.name,
            previous?.activeId != snapshot.activeId, newChannel?.decorative != false
        )
        if (latestSnapshot?.activeId != snapshot.activeId) { requestedChannelId = snapshot.activeId; displayedTalker = null; lastSpeakerName.clear(); lastVoiceName = "" }
        latestSnapshot = snapshot
        if (recoverAfk) {
            ts?.logUi("AFK external exit detected; confirming server unmute")
            toggleRadioMute(externalAfkExit = true)
        }
        channelList.removeAllViews()
        val active = snapshot.channels.firstOrNull { it.id == snapshot.activeId }
        if (restoreChannel == null && !mutedSpeaker && active != null && !active.decorative &&
            !active.name.trim().equals("AFK", ignoreCase = true) &&
            prefs.getInt("last_channel", -1) != active.id
        ) {
            prefs.edit().putInt("last_channel", active.id).apply()
        }
        if (previewId == null) activeChannelText.text = active?.name ?: snapshot.activeId?.let { "Kanal $it" } ?: "Ukjent kanal"
        snapshot.channels.forEach { channel ->
            channelList.addView(Button(this).apply {
                text = if (channel.id == snapshot.activeId) "✓  ${channel.name}" else channel.name
                isAllCaps = false
                minHeight = dp(48)
                setOnClickListener {
                    val client = ts ?: return@setOnClickListener
                    if (tsBusy || mutedSpeaker || afkPending || channel.id == snapshot.activeId) return@setOnClickListener
                    tsBusy = true
                    client.switchChannel(channel.id) { result ->
                        runOnUiThread {
                            tsBusy = false
                            if (isDestroyed || ts !== client) return@runOnUiThread
                            result.onSuccess { renderTsSnapshot(it) }.onFailure {
                                Toast.makeText(this@MainActivity, "Kanalbytte feilet: ${it.localizedMessage}", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
            })
        }
        if (snapshot.warning != null) channelList.addView(text(snapshot.warning, 14f, muted))
    }

    private fun updateActiveChannelLabel() {
        if (!::activeChannelText.isInitialized) return
        val channel = channels.firstOrNull { it.id == activeChannelId }
        activeChannelText.text = "👥  Aktiv talegruppe:   ${channel?.name ?: "Ingen"}"
    }

    private fun renderChannels() {
        if (!::channelList.isInitialized) return
        channelList.removeAllViews()
        if (channels.isEmpty()) {
            channelList.addView(text("Ingen kanaler mottatt ennå.", 15f, muted))
            return
        }

        channels.forEachIndexed { index, channel ->
            val isActive = channel.id == activeChannelId
            val button = Button(this).apply {
                text = if (isActive) "✓  ${channel.name}" else channel.name
                textSize = 16f
                minHeight = dp(52)
                isAllCaps = false
                isEnabled = mumbleConnected
                setTextColor(if (mumbleConnected) navy else disabledText)
                background = rounded(
                    if (isActive) paleBlue else Color.WHITE,
                    10,
                    if (isActive) blue else border,
                    if (isActive) 2 else 1
                )
                setOnClickListener {
                    if (!mumbleConnected) return@setOnClickListener
                    if (channel.id == activeChannelId) return@setOnClickListener
                    val accepted = mumble?.switchChannel(channel.id) == true
                    if (!accepted) {
                        Toast.makeText(
                            this@MainActivity,
                            "Kan ikke sende kanalbytte uten aktiv Mumble-forbindelse.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            channelList.addView(
                button,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            if (index != channels.lastIndex) channelList.addView(spacer(6))
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun rounded(
        fill: Int,
        radius: Int = 18,
        strokeColor: Int? = null,
        strokeWidth: Int = 1
    ) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (strokeColor != null) setStroke(dp(strokeWidth), strokeColor)
    }

    private fun text(
        value: String,
        size: Float = 18f,
        color: Int = navy,
        bold: Boolean = false
    ) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun spacer(height: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(height))
    }

    private fun field(
        label: String,
        value: String = "",
        hint: String = "",
        focused: Boolean = false
    ): Pair<LinearLayout, EditText> {
        val input = EditText(this).apply {
            setText(value)
            this.hint = hint
            textSize = 18f
            setTextColor(navy)
            setHintTextColor(Color.rgb(155, 165, 178))
            setSingleLine(true)
            background = null
            setPadding(0, 0, 0, 0)
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = rounded(Color.rgb(44, 44, 44), 12, if (focused) blue else border, if (focused) 2 else 1)
            addView(text(label, 14f, if (focused) blue else muted))
            addView(input)
        }
        return layout to input
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(18), dp(20), dp(18))
        background = rounded(Color.rgb(44, 44, 44), 18, border)
    }

    private lateinit var serverCountText: TextView
    private lateinit var channelCountText: TextView
    private val favoriteHints = mutableListOf<TextView>()
    private val touchPresets = mutableListOf<Button>()
    private fun tm7Layout() = (Build.MANUFACTURER + " " + Build.MODEL).lowercase().let {
        it.contains("tm-7") || it.contains("tm7")
    }
    private fun refreshTouchPresets() {
        touchPresets.forEachIndexed { index, button ->
            val slot = index + 1
            val action = if (slot == 4) "mute" else "f$slot"
            val programmed = prefs.getString("button_${action}_short", null)
            val label = when (programmed) { "mute" -> "Mute"; "up" -> "Opp"; "down" -> "Ned"; else -> hintLabel(slot) }
            val caption = if (prefs.getString("device_profile", "") == "handheld") label else if (prefs.getBoolean("show_hints", true)) "$label\nP$slot" else "P$slot"
            if (button.text.toString() != caption) button.text = caption
            button.isEnabled = mumbleConnected && !afkPending && ts?.connected() == true && (!mutedSpeaker || programmed in listOf("afk", "mute") || slot == 4 && programmed == null)
        }
    }
    private var audioRoute: AudioRouteController? = null
    private fun hintLabel(slot: Int): String {
        val action = if (slot == 4) "mute" else "f$slot"
        val programmed = prefs.getString("button_${action}_short", null)
        if (programmed == "none") return "–"
        if (programmed == "afk" || slot == 4 && programmed == null) return "AFK"
        val id = programmed?.removePrefix("channel:")?.toIntOrNull() ?: prefs.getInt("favorite_$slot", -1)
        val name = latestSnapshot?.channels?.firstOrNull { it.id == id }?.name ?: return "–"
        return when { name.equals("Veiens Venner", true) -> "V V"; name.equals("Følgebil 1", true) -> "F1"; name.equals("Konvoi 1", true) -> "C1"; name.equals("AFK", true) -> "AFK"; else -> name.take(10) }
    }
    private fun applyScreenSettings() {
        if (prefs.getBoolean("keep_awake", true)) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val brightness = prefs.getInt("brightness", -1)
        window.attributes = window.attributes.apply { screenBrightness = if (brightness < 0) -1f else brightness.coerceIn(5, 100) / 100f }
    }
    private fun showBluetooth() {
        AlertDialog.Builder(this).setTitle("Bluetooth-mikrofon / lydruting")
            .setMessage(audioRoute?.summary() ?: "Lydruting utilgjengelig")
            .setPositiveButton("Velg lydrute") { _, _ ->
                AlertDialog.Builder(this).setTitle("Lydinngang og utgang")
                    .setItems(arrayOf("Systemets standard", "Høyttaler", "Bluetooth samtalelyd (SCO)")) { _, i ->
                        stopHardwarePtt()
                        prefs.edit().putString("audio_route", listOf("system", "speaker", "bluetooth")[i]).apply()
                        if (i == 2 && Build.VERSION.SDK_INT >= 31 && checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                            requestPermissions(arrayOf(android.Manifest.permission.BLUETOOTH_CONNECT), 903)
                        else audioRoute?.apply()
                    }.show()
            }.setNeutralButton("Bluetooth-oppsett") { _, _ -> startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
            .setNegativeButton("Lukk", null).show()
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 903) audioRoute?.apply()
    }
    private fun installModelDefaults() {
        val model = (Build.MANUFACTURER + " " + Build.MODEL).lowercase()
        val b8000 = model.contains("ysf")
        val tm7 = tm7Layout()
        if (!prefs.contains("device_profile") && prefs.contains("screen_mode"))
            prefs.edit().putString("device_profile", if (radioLayout()) "fixed" else "mobile").apply()
        val defaults = when {
            b8000 -> mapOf("up" to HardwareButton(19,103), "down" to HardwareButton(20,108), "left" to HardwareButton(21,105), "right" to HardwareButton(22,106), "camera" to HardwareButton(27,102))
            tm7 -> mapOf("up" to HardwareButton(19,105), "down" to HardwareButton(20,106), "f1" to HardwareButton(131,59), "f2" to HardwareButton(132,60), "f3" to HardwareButton(133,61), "mute" to HardwareButton(134,62))
            else -> emptyMap()
        }
        defaults.forEach { (action, key) ->
            if (!prefs.contains("ts_button_${action}_code") && hardwareStates.keys.none { binding(it) == key }) saveBinding(action, key)
        }
    }
    private val radioSignals = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val match = Regex("android.intent.action.P([1-4])\\.(down|up)").matchEntire(action) ?: return
            val slot = match.groupValues[1].toInt()
            DiagnosticJournal.write(this@MainActivity, "HW VENDOR action=$action source=broadcast")
            val keyAction = if (match.groupValues[2] == "down") android.view.KeyEvent.ACTION_DOWN else android.view.KeyEvent.ACTION_UP
            handleHardwareSignal(130+slot, 58+slot, keyAction, 0, false, "vendor")
        }
    }
    private fun registerRadioSignals() {
        val filter = android.content.IntentFilter()
        for (i in 1..4) for (edge in listOf("down", "up")) filter.addAction("android.intent.action.P$i.$edge")
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(radioSignals, filter, RECEIVER_EXPORTED)
        else { @Suppress("DEPRECATION") registerReceiver(radioSignals, filter) }
    }
    private fun programAction(action: String, long: Boolean = false) {
        if (action == "ptt") { Toast.makeText(this, "PTT beholdes som hold-og-slipp", Toast.LENGTH_SHORT).show(); return }
        val options = listOf("Valgfri kanal", "AFK av/på", "Mute av/på", "Kanal opp", "Kanal ned", "Ingen funksjon", "Standardfunksjon")
        val pref = "button_${action}_" + if (long) "long" else "short"
        AlertDialog.Builder(this).setTitle(if (long) "Langt trykk" else "Kort trykk").setItems(options.toTypedArray()) { _, i ->
            if (i == 0) {
                val channels = latestSnapshot?.channels.orEmpty().filter { !it.decorative && !it.locked }
                AlertDialog.Builder(this).setTitle("Velg kanal").setItems(channels.map { it.name }.toTypedArray()) { _, n -> prefs.edit().putString(pref, "channel:${channels[n].id}").apply() }.show()
            } else prefs.edit().apply {
                if (i == 6) remove(pref) else putString(pref, listOf("", "afk", "mute", "up", "down", "none")[i])
            }.apply()
        }.show()
    }
    private fun performProgrammedAction(name: String, long: Boolean = false) {
        if (name == "ptt") return
        val action = prefs.getString("button_${name}_" + if (long) "long" else "short", null)
        when {
            action == "none" -> Unit
            action?.startsWith("channel:") == true -> action.removePrefix("channel:").toIntOrNull()?.let(::selectTsChannel)
            action == "afk" || action == null && name in listOf("mute", "camera") && !long -> toggleRadioMute()
            action == "mute" -> {
                toggleRadioMute()
            }
            action == "up" || action == null && name == "up" && !long -> browseChannel(-1)
            action == "down" || action == null && name == "down" && !long -> browseChannel(1)
            action == null && name.startsWith("f") && !long -> name.drop(1).toIntOrNull()?.let(::selectFavorite)
        }
    }
    private val hardwarePressedAt = mutableMapOf<String, Long>()
    private val lastHardwareEdge = mutableMapOf<String, Pair<String, Long>>()
    private val hardwareDownSource = mutableMapOf<String, String>()
    private fun handleHardwareSignal(code: Int, scan: Int, action: Int, repeat: Int, cancelled: Boolean, source: String): Boolean {
        if (setupPanelOrConnecting() || !hasWindowFocus()) return false
        val name = hardwareStates.keys.firstOrNull { binding(it)?.matches(code, scan) == true } ?: return false
        val state = hardwareStates.getValue(name)
        val now = android.os.SystemClock.elapsedRealtime()
        val edge = "$name:$action"
        val previous = lastHardwareEdge[edge]
        if (previous != null && previous.first != source && now-previous.second < 160) return true
        lastHardwareEdge[edge] = source to now
        if (action == android.view.KeyEvent.ACTION_DOWN && state.press(repeat)) {
            hardwarePressedAt[name] = now; hardwareDownSource[name] = source
            if (name == "ptt") startRadioPtt()
            else if (code == 27) performProgrammedAction(name) // Camera firmware may cancel ACTION_UP.
            else if (name in listOf("up", "down") && !prefs.contains("button_${name}_short") && !prefs.contains("button_${name}_long")) startBrowseHold(if (name == "up") -1 else 1)
        }
        if (action == android.view.KeyEvent.ACTION_UP) {
            // Accept the first release even if another transport supplied the press.
            val held = state.release()
            val began = hardwarePressedAt.remove(name)
            hardwareDownSource.remove(name)
            if (name == "ptt") { pttNeedsRelease = false; stopHardwarePtt(false) }
            else if (code != 27 && !cancelled) {
                if (name in listOf("up", "down") && !prefs.contains("button_${name}_short") && !prefs.contains("button_${name}_long")) {
                    if (held) stopBrowseHold(false) else performProgrammedAction(name)
                } else if (held) performProgrammedAction(name, began != null && now-began >= 600 && prefs.contains("button_${name}_long"))
            } else if (cancelled) stopBrowseHold(true)
        }
        return true
    }
    private fun editFavorite(slot: Int) {
        val channels = latestSnapshot?.channels.orEmpty().filter { !it.decorative && !it.locked }
        AlertDialog.Builder(this).setTitle("P$slot – favoritt")
            .setItems((listOf("Slett", "Flytt til annen plass") + channels.map { it.name }).toTypedArray()) { _, i ->
                when(i) {
                    0 -> prefs.edit().remove("favorite_$slot").apply()
                    1 -> AlertDialog.Builder(this).setTitle("Bytt plass med")
                        .setItems((1..3).map { "P$it" }.toTypedArray()) { _, to ->
                            val a = prefs.getInt("favorite_$slot", -1); val b = prefs.getInt("favorite_${to+1}", -1)
                            prefs.edit().putInt("favorite_$slot", b).putInt("favorite_${to+1}", a).apply()
                        }.show()
                    else -> prefs.edit().putInt("favorite_$slot", channels[i-2].id).apply()
                }
            }.show()
    }
    private fun showSettings(updateScreen: () -> Unit) {
        stopHardwarePtt()
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12),dp(8),dp(12),dp(8)) }
        fun category(title: String, content: (LinearLayout) -> Unit) {
            val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
            val button = Button(this).apply { text = "▸ $title"; isAllCaps = false; gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setOnClickListener { val open = body.visibility != View.VISIBLE; body.visibility = if (open) View.VISIBLE else View.GONE; text = (if (open) "▾ " else "▸ ") + title }
            }
            panel.addView(button); content(body); panel.addView(body)
        }
        fun item(body: LinearLayout, title: String, action: () -> Unit) { body.addView(Button(this).apply { text = title; isAllCaps = false; setOnClickListener { action() } }) }
        fun check(body: LinearLayout, title: String, key: String, default: Boolean = true, changed: () -> Unit = {}) {
            body.addView(android.widget.CheckBox(this).apply { text = title; isChecked = prefs.getBoolean(key, default); setOnCheckedChangeListener { _, enabled -> prefs.edit().putBoolean(key, enabled).apply(); changed() } })
        }
        val dialog = AlertDialog.Builder(this).setTitle("Innstillinger · ${BuildConfig.VERSION_NAME}")
            .setView(ScrollView(this).apply { addView(panel) }).setNegativeButton("Lukk", null)
            .setNeutralButton("Avslutt appen") { _, _ -> exitApp() }.create()
        category("Tilkobling") { body ->
            item(body,"Server / port") {
                val edit = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                val (hb, host) = field("Server", prefs.getString("ts_host", "ts.veiensvenner.no").orEmpty()); edit.addView(hb)
                val (pb, port) = field("Port", prefs.getInt("ts_port",9987).toString()); port.inputType = 2; edit.addView(pb)
                AlertDialog.Builder(this).setTitle("Neste tilkobling").setView(edit).setPositiveButton("Lagre") { _, _ ->
                    val value = port.text.toString().toIntOrNull()
                    if (host.text.isNotBlank() && value != null && value in 1..65535) prefs.edit().putString("ts_host", host.text.toString().trim()).putInt("ts_port", value).apply()
                }.setNegativeButton("Avbryt",null).show()
            }
            item(body,"Kallenavn / tilkobling") { dialog.dismiss(); setupPanel.visibility = View.VISIBLE }
            item(body,"Identitet") { AlertDialog.Builder(this).setTitle("TeamSpeak-identitet").setMessage("Eksisterende identitet beholdes ved oppdatering. Identitetsfilen lagres privat på enheten.").setPositiveButton("Lukk", null).show() }
            check(body,"Koble til server ved appstart", "auto_connect_enabled")
            check(body,"Automatisk reconnect", "auto_reconnect")
            check(body,"Hold radioen klar under stillhet", "radio_idle_protection")
            body.addView(text("Hvilevernet gjelder mens radioen er tilkoblet og kan øke strømforbruket.", 14f, muted))
            item(body,"Velg kanal") { showChannelPicker() }; item(body,"Brukere i kanalen") { showChannelUsers() }
            item(body,"Logg av") { dialog.dismiss(); logout() }
        }
        category("Favorittkanaler") { body -> for (slot in 1..3) item(body,favoriteLabel(slot)) { editFavorite(slot) } }
        category("Radioknapper") { body ->
            item(body,"Enhetsprofil") { chooseScreenMode(false, updateScreen) }
            item(body,"Programmer / endre / slett knapp") { configureButtons() }
            item(body,"Knappediagnostikk") { captureRadioButtons() }
        }
        category("Skjermoppsett") { body ->
            item(body,"Enhetstype / radiovisning") { chooseScreenMode(false, updateScreen) }
            check(body,"Start ved oppstart av enheten", "start_on_boot")
            check(body,"Hold skjermen våken", "keep_awake", changed = ::applyScreenSettings)
            check(body,"Vis brukertall", "show_counts")
            check(body,"Vis P1–P4-ledetekster", "show_hints")
            check(body,"Vis TX-lydknapp", "show_tx_shortcut", changed = updateScreen)
            check(body,"Vis Merk feil-knapp", "show_issue_marker", changed = updateScreen)
            check(body,"Mørk grønn mute-farge", "mute_green", false, ::refreshMuteUi)
            item(body,"Lysstyrke") { val bar = android.widget.SeekBar(this).apply { max = 100; progress = prefs.getInt("brightness", 50).coerceAtLeast(5) }
                AlertDialog.Builder(this).setTitle("Skjermlysstyrke").setView(bar).setPositiveButton("Lagre") { _, _ -> prefs.edit().putInt("brightness",bar.progress.coerceAtLeast(5)).apply(); applyScreenSettings() }.setNeutralButton("Automatisk") { _, _ -> prefs.edit().remove("brightness").apply(); applyScreenSettings() }.show()
            }
        }
        category("Lydinnstillinger") { body ->
            item(body,"Volum og sendebitrate") { showReceiveVolume() }
            item(body,"Mikrofoninnstillinger") { showTxLevel() }
            check(body, "Sperre mot dobling", "tx_double_lock", true, ::applyAudioSettings)
            item(body,"Lydruting") { showBluetooth() }
        }
        category("Logg og diagnostikk") { body ->
            val status = text(RemoteDiagnostics.status(this), 14f, muted); body.addView(status)
            item(body,"Oppdater loggstatus") { status.text = RemoteDiagnostics.status(this) }
            item(body,"Automatisk opplasting / send testlogg nå") { RemoteDiagnostics.configure(this) }
            item(body,"Samlet logg / kopier / lagre") { showDiagnostics() }
            item(body,"Filtrer logg") { val filters = arrayOf("PTT", "RX", "TX", "HW", "NETWORK", "COMMAND", "UPLOAD", "CRASH", "AFK", "BLUETOOTH", "LOGIN")
                AlertDialog.Builder(this).setTitle("Loggfilter").setItems(filters) { _, n -> showDiagnostics(filters[n]) }.show()
            }
            item(body,"Nytt i denne versjonen") { PilotReleaseNotes.showInstalled(this) }
        }
        item(panel,"Sjekk appoppdatering") { checkForUpdates() }
        dialog.show()
    }

    private fun applyPilotTxDefaultsOnce() {
        if (prefs.getBoolean("pilot_tx_defaults_1054_applied", false)) return
        prefs.edit()
            .putBoolean("tx_use_mic", true)
            .putInt("tx_speex_db", -10)
            .putInt("tx_attenuation_db", 0)
            .putInt("tx_bitrate", 48000)
            .putBoolean("pilot_tx_defaults_1054_applied", true)
            .apply()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyPilotTxDefaultsOnce()
        volumeControlStream = AudioManager.STREAM_MUSIC
        RemoteDiagnostics.start(this)
        volumeLogHandler.post(volumeLogPoll)
        DiagnosticJournal.installCrashHandler(this)
        DiagnosticJournal.reportHardware(this)
        CrashReports.active(this)
        DiagnosticJournal.write(this, "APP start Android=${android.os.Build.VERSION.SDK_INT} manufacturer=${Build.MANUFACTURER} model=${Build.MODEL} build=${BuildConfig.VERSION_CODE}")
        DiagnosticJournal.requestUpload(this)
        applyScreenSettings()
        installModelDefaults()
        registerRadioSignals()
        audioRoute = AudioRouteController(this) { message -> DiagnosticJournal.write(this, message); stopHardwarePtt() }
        audioRoute?.start()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(22))
            setBackgroundColor(Color.rgb(32, 32, 32))
        }
        screenRoot = root
        val scroll = ScrollView(this).apply { isFillViewport = true; addView(root) }
        val screenFrame = FrameLayout(this)
        screenFrame.addView(scroll)
        setContentView(screenFrame)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(14), dp(12), dp(14))
            background = rounded(paleBlue, 18)
        }

        connectionBadge = FrameLayout(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.oktodrive_launcher)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }, FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER))
            addView(text("TS", 12f, Color.rgb(255, 75, 75), true).apply {
                gravity = Gravity.CENTER
                setShadowLayer(dp(2).toFloat(), 0f, 0f, Color.BLACK)
                background = rounded(Color.rgb(20, 20, 20), 3)
            }, FrameLayout.LayoutParams(dp(22), dp(17), Gravity.BOTTOM or Gravity.RIGHT).apply {
                rightMargin = dp(4)
                bottomMargin = dp(4)
            })
        }
        updateConnectionBadge(false)
        header.addView(connectionBadge, LinearLayout.LayoutParams(dp(58), dp(58)).apply { rightMargin = dp(12) })

        val titleBlock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text("OktoDrive TS", 23f, navy, true).apply { val label = android.text.SpannableString(text); label.setSpan(android.text.style.ForegroundColorSpan(Color.rgb(238,90,90)), label.length - 2, label.length, 0); text = label })
            addView(
                text("●  Ikke tilkoblet", 17f, Color.rgb(190, 55, 45)).also {
                    connectionStatus = it
                }
            )
        }
        header.addView(
            titleBlock,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        val layoutDetails = mutableListOf<View>()
        var updateScreenMode: () -> Unit = {}
        val menuButton = ImageView(this).apply {
            setImageResource(R.drawable.ic_settings)
            contentDescription = "Innstillinger"
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(9), dp(9), dp(9), dp(9))
            isFocusable = true
            val attrs = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackgroundBorderless))
            background = attrs.getDrawable(0)
            attrs.recycle()
            setOnClickListener { showSettings(updateScreenMode) }
        }
        val txShortcut = Button(this).apply {
            text = "TX-lyd"
            isAllCaps = false
            minHeight = dp(48)
            setOnClickListener { showTxLevel() }
        }
        val breakButton = Button(this).apply {
            text = "BREAK"
            textSize = 11f
            setTextColor(Color.WHITE)
            minHeight = 0; minimumHeight = 0; minWidth = 0; minimumWidth = 0
            setPadding(0, 0, 0, 0)
            background = rounded(Color.rgb(165, 40, 40), 8)
            contentDescription = "Hold BREAK i ett sekund for viktig melding"
            val activate = Runnable {
                val connection = ts
                if (connection != null && !tsBusy && !mutedSpeaker && !afkPending) {
                    if (connection.sendBreak { success ->
                        runOnUiThread {
                            background = rounded(Color.rgb(165, 40, 40), 8)
                            isEnabled = true
                            if (!success) Toast.makeText(this@MainActivity, "BREAK avbrutt", Toast.LENGTH_SHORT).show()
                        }
                    }) {
                        background = rounded(Color.rgb(25, 145, 65), 8)
                        isEnabled = false
                    } else Toast.makeText(this@MainActivity, "BREAK ikke tilgjengelig", Toast.LENGTH_SHORT).show()
                }
            }
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> { parent.requestDisallowInterceptTouchEvent(true); postDelayed(activate, 1000L) }
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL, android.view.MotionEvent.ACTION_POINTER_UP -> {
                        removeCallbacks(activate); parent.requestDisallowInterceptTouchEvent(false)
                    }
                }
                true
            }
        }
        header.addView(menuButton, LinearLayout.LayoutParams(dp(54), dp(54)))
        val markerPurple = Color.rgb(108, 51, 155)
        val marker = Button(this).apply {
            text = "⚑ Merk feil"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = rounded(markerPurple, 8)
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(4), 0, dp(4), 0)
            setOnClickListener {
                isEnabled = false
                DiagnosticJournal.markIssue(this@MainActivity, prefs.getString("name", "").orEmpty()) { saved ->
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
                        text = if (saved) "Registrert" else "Ikke lagret"
                        background = rounded(if (saved) Color.rgb(24, 126, 57) else Color.rgb(150, 45, 45), 8)
                        postDelayed({
                            text = "⚑ Merk feil"
                            background = rounded(markerPurple, 8)
                            isEnabled = true
                        }, 4000L)
                    }
                }
            }
        }
        val shortcuts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(txShortcut, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
            addView(marker, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(96)))
        }
        txShortcut.minHeight = 0
        txShortcut.minimumHeight = 0
        txShortcut.setPadding(dp(4), 0, dp(4), 0)
        root.addView(header)
        val headerGap = spacer(14)
        root.addView(headerGap)

        val serverCard = card()
        setupPanel = serverCard
        serverCard.addView(text("Pålogging", 22f, navy, true))
        serverCard.addView(spacer(14))

        val (nameBox, nameInput) = field("Fullt navn", prefs.getString("name", "").orEmpty().replace(Regex("(?i)\\s*\\(Test\\)$"), ""), "Fornavn Etternavn")
        serverCard.addView(nameBox)
        serverCard.addView(spacer(10))
        serverCard.addView(text("Tilgang godkjennes av OktoAccess.", 14f, muted))
        val (passwordBox, passwordInput) = field("Testpassord", value = loadTestPassword(), hint = "Kun første gang")
        passwordInput.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        passwordBox.visibility = if (BuildConfig.TEST_SERVER_PASSWORD.isEmpty()) View.VISIBLE else View.GONE
        serverCard.addView(passwordBox)

        connectButton = Button(this).apply {
            text = "KOBLE TIL TEAMSPEAK"
            textSize = 16f
            minHeight = dp(58)
            setTextColor(Color.WHITE)
            background = rounded(blue, 12)
        }
        fun connectFromFields(automatic: Boolean) {
            if (mumbleConnected || reconnecting || connecting) {
                logout()
            } else {
                val name = nameInput.text.toString().trim().replace(Regex("(?i)\\s*\\(Test\\)$"), "").trim()
                val password = passwordInput.text.toString()
                if (name.isBlank() || name.length > 24 || password.isBlank()) {
                    AlertDialog.Builder(this).setMessage("Skriv fullt navn (maks 24 tegn) og eventuelt testpassord.").setPositiveButton("OK", null).show()
                } else {
                    val profile = TeamSpeakTestProfile(host = prefs.getString("ts_host", "ts.veiensvenner.no").orEmpty(), port = prefs.getInt("ts_port", 9987))
                    val lastChannel = prefs.getInt("last_channel", -1).takeIf {
                        it > 0 && name.equals(prefs.getString("name", ""), ignoreCase = true)
                    }
                    startTeamSpeak(profile.host, profile.port, name, password, lastChannel, automaticStart = automatic)
                }
            }
        }
        connectButton.setOnClickListener { connectFromFields(false) }
        serverCard.addView(spacer(10))
        serverCard.addView(
            connectButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        serverCard.visibility = View.VISIBLE
        root.addView(serverCard)
        root.addView(spacer(8))

        val channelCard = card()
        channelCard.addView(text("👥  Kanaler", 22f, navy, true).also { layoutDetails.add(it) })
        channelCard.addView(spacer(10).also { layoutDetails.add(it) })

        channelList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        channelList.visibility = View.GONE
        channelCard.addView(channelList)
        renderChannels()

        channelCard.addView(spacer(14).also { layoutDetails.add(it) })
        activeChannelText = text("Ingen kanal", 32f, navy, true).apply {
            gravity = Gravity.CENTER
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
            setOnClickListener { showChannelPicker() }
            setOnLongClickListener { saveFavoriteDialog(); true }
        }
        val channelRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        serverCountText = text("▤  ?", 18f, muted).apply { gravity = Gravity.CENTER_VERTICAL }
        channelRow.addView(serverCountText, LinearLayout.LayoutParams(dp(76), dp(56)))
        channelRow.addView(activeChannelText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val channelBalance = View(this)
        channelRow.addView(channelBalance, LinearLayout.LayoutParams(dp(76), 1))
        val mobileArrows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            for ((symbol, direction) in listOf("▲" to -1, "▼" to 1)) {
                addView(Button(this@MainActivity).apply {
                    text = symbol
                    contentDescription = if (direction < 0) "Kanal opp" else "Kanal ned"
                    textSize = 18f
                    minHeight = 0
                    minimumHeight = 0
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(0, 0, 0, 0)
                    isEnabled = false
                    navButtons.add(this)
                    setOnClickListener { browseChannel(direction) }
                }, LinearLayout.LayoutParams(dp(44), dp(44)))
            }
        }
        channelRow.addView(mobileArrows, LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.WRAP_CONTENT))
        val channelAndSpeaker = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        channelAndSpeaker.addView(breakButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)))
        channelAndSpeaker.addView(spacer(6))
        channelAndSpeaker.addView(channelRow)
        val speakerGap = spacer(10)
        channelAndSpeaker.addView(speakerGap)
        speakerText = text("Ikke tilkoblet", 22f, navy).apply { gravity = Gravity.CENTER; minHeight = dp(40); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setOnLongClickListener { showSpeakerGain(); true } }
        val speakerRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        channelCountText = text("♟  ?", 18f, muted).apply { gravity = Gravity.CENTER_VERTICAL }
        speakerRow.addView(channelCountText, LinearLayout.LayoutParams(dp(76), dp(64)))
        speakerRow.addView(speakerText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val speakerBalance = View(this)
        speakerRow.addView(speakerBalance, LinearLayout.LayoutParams(dp(76), 1))
        channelAndSpeaker.addView(speakerRow)
        val channelBody = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(channelAndSpeaker, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(shortcuts, LinearLayout.LayoutParams(dp(104), ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        channelCard.addView(channelBody)
        val nav = LinearLayout(this)
        nav.addView(Button(this).apply { text = "◀ Forrige kanal"; navButtons.add(this); isEnabled = false; isAllCaps = false; setOnClickListener { browseChannel(-1) } }, LinearLayout.LayoutParams(0, dp(54), 1f))
        nav.addView(Button(this).apply { text = "Neste kanal ▶"; navButtons.add(this); isEnabled = false; isAllCaps = false; setOnClickListener { browseChannel(1) } }, LinearLayout.LayoutParams(0, dp(54), 1f))
        channelCard.addView(nav.also { layoutDetails.add(it) })
        channelCard.addView(Button(this).apply { text = "Velg kanal"; navButtons.add(this); isEnabled = false; setOnClickListener { showChannelPicker() } }.also { layoutDetails.add(it) })
        channelCard.addView(spacer(14).also { layoutDetails.add(it) })

        val touchPresetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            for (slot in 1..4) {
                val action = if (slot == 4) "mute" else "f$slot"
                val button = Button(this@MainActivity).apply {
                    text = "P$slot"
                    textSize = 16f
                    isAllCaps = false
                    isEnabled = false
                    maxLines = 2
                    setPadding(dp(2), 0, dp(2), 0)
                    setOnClickListener { if (ts?.isTransmitting() != true) performProgrammedAction(action) }
                    setOnLongClickListener { if (ts?.isTransmitting() != true) programAction(action); true }
                }
                touchPresets.add(button)
                addView(button, LinearLayout.LayoutParams(0, dp(56), 1f))
            }
        }
        channelCard.addView(touchPresetRow)
        channelCard.addView(
            Button(this).apply {
                pttButton = this
                text = "HOLD INNE FOR Å SNAKKE"
                isEnabled = false
                textSize = 17f
                minHeight = dp(82)
                background = rounded(blue, 12)
                setTextColor(Color.WHITE)
                setOnTouchListener { _, event ->
                    when (event.actionMasked) {
                        android.view.MotionEvent.ACTION_DOWN -> {
                            if (silenceTestHeld) return@setOnTouchListener true
                            ts?.logUi("PTT down microphonePermission=" + (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED))
                            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                                requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 902)
                            } else if (tryVoicePtt()) {
                                parent.requestDisallowInterceptTouchEvent(true)
                                text = "SENDER – SLIPP FOR Å LYTTE"
                                background = rounded(Color.rgb(190,55,45),12)
                            }
                        }
                        android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL, android.view.MotionEvent.ACTION_POINTER_UP -> {
                            if (!silenceTestHeld) ts?.releasePtt()
                            pttNeedsRelease = false
                            text = "HOLD INNE FOR Å SNAKKE"
                            background = rounded(blue,12)
                            parent.requestDisallowInterceptTouchEvent(false)
                        }
                    }
                    true
                }
            }.also { layoutDetails.add(it) },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        channelCard.addView(Button(this).apply {
            muteButton = this
            text = "MUTE – AFK"
            isEnabled = false
            setOnClickListener { toggleRadioMute() }
        }.also { layoutDetails.add(it) })
        channelCard.addView(Button(this).apply {
            text = "Mottaksvolum"
            setOnClickListener { showReceiveVolume() }
        }.also { layoutDetails.add(it) })
        channelCard.addView(spacer(12).also { layoutDetails.add(it) })
        channelCard.addView(
            text(
                "ⓘ  Eksperimentell lydtest. Hold inne PTT for å snakke. Første trykk kan be om mikrofontillatelse.",
                13f,
                muted
            ).also { layoutDetails.add(it) }
        )

        logoutButton = Button(this).apply { text = "LOGG AV"; isEnabled = false; setOnClickListener { logout() } }
        channelCard.addView(logoutButton.also { layoutDetails.add(it) })
        channelCard.addView(Button(this).apply { text = "SJEKK OPPDATERING"; setOnClickListener { checkForUpdates() } }
            .also { layoutDetails.add(it) })
        root.addView(channelCard)
        val labels = LinearLayout(this).apply { gravity = Gravity.BOTTOM }
        val tm7Labels = tm7Layout()
        for (slot in 1..4) {
            val label = text("", if (tm7Labels) 16f else 12f, if (tm7Labels) navy else muted).apply {
                gravity = Gravity.CENTER; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                if (tm7Labels) {
                    setTypeface(typeface, Typeface.BOLD)
                    background = rounded(paleBlue, 6, border)
                    setPadding(dp(4), 0, dp(4), 0)
                }
            }
            favoriteHints.add(label)
            labels.addView(label, LinearLayout.LayoutParams(0, dp(if (tm7Labels) 36 else 24), 1f).apply {
                if (tm7Labels) { leftMargin = dp(2); rightMargin = dp(2) }
            })
        }
        screenFrame.addView(labels, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(if (tm7Labels) 40 else 28), Gravity.BOTTOM).apply { leftMargin = dp(12); rightMargin = dp(12) })

        updateScreenMode = {
            val profile = prefs.getString("device_profile", "")
            val mobile = profile == "mobile"
            val handheld = profile == "handheld"
            val touchProfile = mobile || handheld
            val compact = radioLayout() || mobile || handheld
            layoutDetails.forEach { it.visibility = if (compact) View.GONE else View.VISIBLE }
            pttButton.visibility = if (mobile) View.VISIBLE else View.GONE
            pttButton.minHeight = dp(if (mobile) 100 else 82)
            touchPresets.forEach { it.layoutParams.height = dp(56); it.maxLines = if (handheld) 1 else 2; it.minHeight = 0; it.minimumHeight = 0; it.minWidth = 0; it.minimumWidth = 0 }
            mobileArrows.visibility = if (mobile) View.VISIBLE else View.GONE
            channelBalance.visibility = if (mobile) View.GONE else View.VISIBLE
            touchPresetRow.visibility = if (touchProfile) View.VISIBLE else View.GONE
            labels.visibility = if (touchProfile) View.GONE else View.VISIBLE
            refreshTouchPresets()
            titleBlock.visibility = View.VISIBLE
            val narrowRadio = compact && (
                touchProfile ||
                    resources.configuration.screenWidthDp in 1..320
                )
            val fixedCompact = compact && !touchProfile
            txShortcut.visibility = if (prefs.getBoolean("show_tx_shortcut", true)) View.VISIBLE else View.GONE
            marker.visibility = if (prefs.getBoolean("show_issue_marker", true)) View.VISIBLE else View.GONE
            shortcuts.visibility = if (txShortcut.visibility == View.VISIBLE || marker.visibility == View.VISIBLE) View.VISIBLE else View.GONE
            channelBody.orientation = if (fixedCompact) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            channelAndSpeaker.layoutParams = if (fixedCompact)
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            shortcuts.layoutParams = LinearLayout.LayoutParams(if (fixedCompact) dp(104) else ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.END }
            txShortcut.layoutParams.height = dp(if (handheld) 34 else if (fixedCompact) 40 else 48)
            marker.layoutParams.height = dp(96)
            serverCountText.layoutParams.height = dp(if (handheld) 34 else if (fixedCompact) 42 else 56)
            channelCountText.layoutParams.height = dp(if (handheld) 34 else if (fixedCompact) 42 else 64)
            speakerGap.layoutParams.height = dp(if (handheld || fixedCompact) 2 else 10)
            val title = titleBlock.getChildAt(0) as TextView
            title.textSize = if (narrowRadio) 16f else 23f
            title.maxLines = if (narrowRadio) 1 else Int.MAX_VALUE
            title.ellipsize = android.text.TextUtils.TruncateAt.END
            connectionStatus.textSize = if (narrowRadio) 12f else 17f
            connectionStatus.maxLines = if (narrowRadio) 1 else Int.MAX_VALUE
            connectionStatus.ellipsize = android.text.TextUtils.TruncateAt.END
            headerGap.layoutParams.height = dp(if (compact) 4 else 14)
            val sideWidth = dp(if (narrowRadio) 34 else 76)
            listOf(serverCountText, channelCountText, channelBalance, speakerBalance).forEach {
                it.layoutParams.width = sideWidth
            }
            activeChannelText.textSize = if (handheld) 23f else if (narrowRadio) 27f else 32f
            speakerText.textSize = if (handheld) 16f else if (narrowRadio) 20f else 22f
            speakerText.maxLines = if (handheld) 1 else 2
            serverCountText.textSize = if (narrowRadio) 12f else 18f
            channelCountText.textSize = if (narrowRadio) 12f else 18f
            connectionBadge.layoutParams = LinearLayout.LayoutParams(
                dp(if (handheld) 40 else if (narrowRadio) 72 else 58), dp(if (handheld) 40 else if (narrowRadio) 72 else 58)
            ).apply { rightMargin = dp(if (narrowRadio) 6 else 12) }
            connectionBadge.getChildAt(0).layoutParams = FrameLayout.LayoutParams(
                dp(if (handheld) 36 else if (narrowRadio) 72 else 42), dp(if (handheld) 36 else if (narrowRadio) 72 else 42), Gravity.CENTER
            )
            menuButton.layoutParams = LinearLayout.LayoutParams(
                dp(if (narrowRadio) 38 else 54), dp(if (narrowRadio) 38 else 54)
            )
            channelCard.background = if (compact) null else rounded(Color.rgb(44, 44, 44), 18, border)
            activeChannelText.isClickable = true
            activeChannelText.isLongClickable = true
            if (Build.VERSION.SDK_INT >= 26) activeChannelText.defaultFocusHighlightEnabled = !compact
            speakerText.minHeight = dp(if (handheld) 26 else if (compact) 34 else 64)
            val inset = dp(if (compact) 9 else 16)
            val radioTopOffset = 0
            root.setPadding(inset, inset + radioTopOffset, inset, if (touchProfile) inset else inset + dp(if (tm7Layout()) 42 else 30) - radioTopOffset)
            header.setPadding(dp(12), dp(if (compact) 2 else 14), dp(8), dp(if (compact) 2 else 14))
            val channelInset = dp(if (narrowRadio) 4 else 14)
            channelCard.setPadding(channelInset, dp(if (fixedCompact) 2 else if (compact) 8 else 18), channelInset, dp(if (handheld || fixedCompact) 2 else 10))
        }
        updateScreenMode()
        if (savedInstanceState == null || !prefs.contains("screen_mode")) root.post {
            if (!isFinishing && !isDestroyed) {
                if (prefs.contains("screen_mode")) RemoteDiagnostics.offerConsent(this)
                else chooseScreenMode(true) { updateScreenMode(); RemoteDiagnostics.offerConsent(this) }
            }
        }
        val retained = RadioService.session
        if (retained != null && retained.client.connected()) {
            val client = retained.client
            ts = client
            sessionProfile = retained.profile
            sessionPassword = retained.password
            mutedSpeaker = retained.muted
            beforeAfk = retained.beforeAfk
            mumbleConnected = true
            updateConnectionBadge(true)
            setupPanel.visibility = View.GONE
            connectionStatus.text = "● Tilkoblet"
            connectionStatus.setTextColor(Color.rgb(73, 210, 115))
            logoutButton.isEnabled = true
            connectButton.text = "KOBLE FRA"
            applyAudioSettings()
            refreshMuteUi()
            retained.snapshot?.let(::renderTsSnapshot)
            refreshHandler.post(speakerTick)
            scheduleTsRefresh(client)
            scheduleLogCheckpoint(client, 0)
        } else if (AutoConnectPolicy.shouldStart(
            prefs.getBoolean("auto_connect_enabled", true),
            nameInput.text.isNotBlank() && passwordInput.text.isNotBlank(),
            savedInstanceState != null, prefs.getBoolean("resume_session", true)
        )) {
            if (retained != null) {
                retained.client.close()
                RadioService.stop(this)
            }
            DiagnosticJournal.write(this, "AUTO_CONNECT startup scheduled")
            root.post { if (!isDestroyed && !connecting && ts == null) connectFromFields(true) }
        }
        if (savedInstanceState == null && prefs.getString("name", "").orEmpty().isNotBlank() &&
            prefs.getInt("release_notes_seen", 0) < BuildConfig.VERSION_CODE) {
            root.post { if (!isFinishing && !isDestroyed) PilotReleaseNotes.showInstalled(this) }
        }
    }
}
