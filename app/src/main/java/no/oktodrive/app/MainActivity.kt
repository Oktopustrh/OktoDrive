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
    private val hardwareStates = listOf("ptt","up","down","mute","f1","f2","f3").associateWith { HardwareButtonState() }
    private var learnAction: String? = null
    private var learnDialog: AlertDialog? = null
    private var learnedDown: HardwareButton? = null
    private var learnedEvent = false
    private var learnSaved = false
    private val hardwareLabels = listOf("PTT – snakk", "Kanal opp", "Kanal ned", "Mute / AFK", "Favoritt 1", "Favoritt 2", "Favoritt 3")
    private fun radioLayout() = prefs.getString("screen_mode", "") == "radio"

    private fun chooseScreenMode(firstRun: Boolean, done: () -> Unit = {}) {
        AlertDialog.Builder(this).setTitle("Bruker du radio eller telefon?")
            .setItems(arrayOf("Radio", "Telefon")) { _, choice ->
                prefs.edit().putString("screen_mode", if (choice == 0) "radio" else "phone").apply()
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
    private fun stopHardwarePtt() {
        hardwareStates.values.forEach { it.release() }
        stopBrowseHold(true)
        ts?.releasePtt()
        if (::pttButton.isInitialized) {
            pttButton.text = "HOLD INNE FOR Å SNAKKE"
            pttButton.background = rounded(blue,12)
        }
    }
    private fun startRadioPtt() {
        if (ts?.connected() != true || tsBusy || mutedSpeaker || afkPending) return
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO),902)
        } else if (!mutedSpeaker && !afkPending && !tsBusy && ts?.pressPtt() == true) {
            pttButton.text = "SENDER – SLIPP FOR Å LYTTE"
            pttButton.background = rounded(Color.rgb(190,55,45),12)
        }
    }
    private var beforeAfk: Int? = null
    private var afkPending = false
    private fun refreshMuteUi() {
        screenRoot?.setBackgroundColor(if (mutedSpeaker) Color.rgb(60, 36, 22) else Color.rgb(32, 32, 32))
        if (::muteButton.isInitialized) muteButton.text = if (afkPending) "BYTTER KANAL …" else if (mutedSpeaker) "UNMUTE – TILBAKE" else "MUTE – AFK"
        if (::muteButton.isInitialized) muteButton.isEnabled = mumbleConnected && !afkPending
        if (::pttButton.isInitialized) pttButton.isEnabled = mumbleConnected && !mutedSpeaker && !afkPending
        navButtons.forEach { it.isEnabled = mumbleConnected && !mutedSpeaker && !afkPending }
    }
    private fun toggleRadioMute() {
        val client = ts ?: return
        val snapshot = latestSnapshot ?: return
        if (!client.connected() || tsBusy || afkPending) return
        val afk = snapshot.channels.firstOrNull { it.name.trim().equals("AFK",true) && !it.decorative }?.id
        if (afk == null) { Toast.makeText(this,"Fant ikke AFK-rom",Toast.LENGTH_SHORT).show(); return }
        val entering = !mutedSpeaker
        val target = if (entering) afk else beforeAfk
        if (entering) {
            beforeAfk = snapshot.activeId?.takeIf { it != afk }
            stopHardwarePtt()
            mutedSpeaker = true
            client.setVolume(0f)
        }
        afkPending = true
        tsBusy = true
        refreshMuteUi()
        client.logUi("AFK toggle entering=$entering target=$target previous=$beforeAfk")
        fun finish(result: Result<TeamSpeakConnection.Snapshot>) {
            runOnUiThread {
                if (isDestroyed || ts !== client) return@runOnUiThread
                afkPending = false
                tsBusy = false
                if (result.isSuccess) {
                    mutedSpeaker = entering
                    if (!entering) beforeAfk = null
                    result.getOrNull()?.let { renderTsSnapshot(it) }
                } else {
                    if (entering) { mutedSpeaker = false; beforeAfk = null }
                    Toast.makeText(this,"AFK-bytte avvist: " + result.exceptionOrNull()?.localizedMessage,Toast.LENGTH_LONG).show()
                }
                client.setVolume(if (mutedSpeaker) 0f else receiveGain())
                refreshMuteUi()
                if (!client.connected()) lostConnection(client)
            }
        }
        if (target == null || target == snapshot.activeId) finish(Result.success(snapshot))
        else client.switchChannel(target,::finish)
    }
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val action = learnAction
        if (action != null) {
            if (event.keyCode in listOf(android.view.KeyEvent.KEYCODE_BACK, android.view.KeyEvent.KEYCODE_HOME, android.view.KeyEvent.KEYCODE_POWER)) return super.dispatchKeyEvent(event)
            learnedEvent = true
            if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) learnedDown = HardwareButton(event.keyCode,event.scanCode)
            if (event.action == android.view.KeyEvent.ACTION_UP && !event.isCanceled && learnedDown?.matches(event.keyCode,event.scanCode) == true) {
                val key = learnedDown!!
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
        if (setupPanelOrConnecting()) return super.dispatchKeyEvent(event)
        for ((name,state) in hardwareStates) {
            if (binding(name)?.matches(event.keyCode,event.scanCode) != true) continue
            if (event.action == android.view.KeyEvent.ACTION_DOWN && state.press(event.repeatCount)) {
                ts?.logUi("Hardware down action=$name key=${event.keyCode} scan=${event.scanCode}")
                if (name == "ptt") startRadioPtt()
                if (name == "up" || name == "down") startBrowseHold(if (name == "up") -1 else 1)
            }
            if (event.action == android.view.KeyEvent.ACTION_UP && state.release()) {
                ts?.logUi("Hardware up action=$name cancelled=${event.isCanceled}")
                if (name == "ptt") stopHardwarePtt()
                else if (name == "up" || name == "down") stopBrowseHold(event.isCanceled)
                else if (!event.isCanceled) when (name) { "mute" -> toggleRadioMute(); "f1" -> selectFavorite(1); "f2" -> selectFavorite(2); "f3" -> selectFavorite(3) }
            }
            return true
        }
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
                    else -> learnButton(actions[i])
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
            if (event.keyCode in listOf(android.view.KeyEvent.KEYCODE_BACK, android.view.KeyEvent.KEYCODE_HOME, android.view.KeyEvent.KEYCODE_POWER)) false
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
    private fun applyAudioSettings() {
        ts?.setVolume(if (mutedSpeaker) 0f else receiveGain())
        ts?.setAudioProcessing(prefs.getBoolean("rx_agc", true), prefs.getBoolean("tx_agc", true))
        ts?.setAutoMute(prefs.getBoolean("auto_waiting_mute", false))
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
        panel.addView(text("Mottaksnivå (0–200 %)", 18f, navy))
        panel.addView(android.widget.SeekBar(this).apply {
            max = 200; progress = prefs.getInt("rx_gain", 100)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: android.widget.SeekBar?, value: Int, fromUser: Boolean) { if (fromUser) { prefs.edit().putInt("rx_gain", value).apply(); applyAudioSettings() } }
                override fun onStartTrackingTouch(bar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(bar: android.widget.SeekBar?) {}
            })
        })
        for ((key, label) in listOf("rx_agc" to "Automatisk mottaksnivå (RX)", "tx_agc" to "Mikrofon AGC (TX) – neste PTT")) {
            panel.addView(android.widget.CheckBox(this).apply {
                text = label; isChecked = prefs.getBoolean(key, true)
                setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean(key, checked).apply(); applyAudioSettings() }
            })
        }
        val scrolling = ScrollView(this).apply { addView(panel) }
        AlertDialog.Builder(this).setTitle("Lydinnstillinger").setView(scrolling).setPositiveButton("Lukk", null).show()
    }
    private fun checkForUpdates() {
        UpdateInstaller(this, releaseApi).check()
    }

    override fun onDestroy() {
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
    private fun logout() {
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
        speakerText.text = "Logget av"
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
        restoreChannel = if (mutedSpeaker) latestSnapshot?.channels?.firstOrNull { it.name.equals("AFK",true) }?.id ?: latestSnapshot?.activeId else latestSnapshot?.activeId ?: restoreChannel
        afkPending = false
        reconnecting = true
        mumbleConnected = false
        tsBusy = false
        setRadioEnabled(false)
        connectionStatus.text = "● Forbindelse brutt – kobler til på nytt"
        connectionStatus.setTextColor(Color.rgb(180,120,15))
        refreshHandler.removeCallbacksAndMessages(null)
        ts = null
        client.close { runOnUiThread { archive(client); if (reconnecting) scheduleReconnect() } }
    }
    private fun networkAvailable(): Boolean {
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        val network = cm.activeNetwork ?: return false
        return cm.getNetworkCapabilities(network)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }
    private fun scheduleReconnect() {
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

    private var exportLog = ""
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 901 && resultCode == RESULT_OK) {
            runCatching { contentResolver.openOutputStream(checkNotNull(data?.data))!!.use { it.write(exportLog.toByteArray(Charsets.UTF_8)) } }
                .onSuccess { Toast.makeText(this, "Logg lagret", Toast.LENGTH_SHORT).show() }
                .onFailure { Toast.makeText(this, "Kunne ikke lagre logg", Toast.LENGTH_LONG).show() }
        }
    }

    private fun showDiagnostics() {
        val log = DiagnosticJournal.read(this).ifBlank { previousLogs + "\n" + (ts?.diagnostics() ?: lastDiagnostics) }
        AlertDialog.Builder(this).setTitle("Tilkoblingslogg").setMessage(log)
            .setNegativeButton("Lukk", null)
            .setNeutralButton("Lagre logg") { _, _ ->
                exportLog = log
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TITLE, "OktoDrive-TS-${BuildConfig.VERSION_NAME}-logg.txt")
                }, 901)
            }
            .setPositiveButton("Kopier") { _, _ ->
                val clipboard = getSystemService(android.content.ClipboardManager::class.java)
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("OktoDrive TS logg", log))
            }.show()
    }

    private fun startTeamSpeak(host: String, port: Int, name: String, password: String, resumeChannel: Int? = null) {
        if (connecting) return
        DiagnosticJournal.write(this, "LOGIN_REQUEST model=${android.os.Build.MODEL} build=${BuildConfig.VERSION_CODE} rxGain=${receiveGain()} rxAgc=${prefs.getBoolean("rx_agc",true)} txAgc=${prefs.getBoolean("tx_agc",true)} reconnect=$reconnecting")
        DiagnosticJournal.requestUpload(this)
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
                    connectionStatus.text = "● Tilkoblet TeamSpeak – lydtest"
                    setRadioEnabled(true)
                    refreshMuteUi()
                    setupPanel.visibility = View.GONE
                    connectionStatus.setTextColor(Color.rgb(73, 210, 115))
                    connectButton.text = "KOBLE FRA"
                    channelList.removeAllViews()
                    if (restoreChannel == names.activeId) restoreChannel = null
                    renderTsSnapshot(names)
                    applyAudioSettings()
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
                    if (reconnecting) {
                        client.close { runOnUiThread { archive(client); if (reconnecting) scheduleReconnect() } }
                        return@runOnUiThread
                    }
                    sessionProfile = null
                    sessionPassword = ""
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
    private val speakerTick = object : Runnable {
        override fun run() {
            val client = ts
            if (client != null && mumbleConnected && !client.connected()) { lostConnection(client); return }
            val voice = client?.voiceStatus()
            val label = when {
                afkPending -> "Bytter kanal …"
                mutedSpeaker -> "Mute / AFK"
                client?.isTransmitting() == true -> "Du snakker"
                voice != null && android.os.SystemClock.elapsedRealtime() - voice.second < 900 -> "Snakker nå: " + client.speakerName(voice.first)
                voice != null -> "Siste taler: " + client.speakerName(voice.first)
                mumbleConnected -> "Lytter …"
                else -> "Ikke tilkoblet"
            }
            if (::speakerText.isInitialized && speakerText.text.toString() != label) speakerText.text = label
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
        else if (previewId != null) { refreshHandler.removeCallbacks(finishBrowse); refreshHandler.postDelayed(finishBrowse, 450) }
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
        if (holdDirection == 0) refreshHandler.postDelayed(finishBrowse, 450)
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
                result.onSuccess { renderTsSnapshot(it) }.onFailure {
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
        if (latestSnapshot?.activeId != snapshot.activeId) requestedChannelId = snapshot.activeId
        latestSnapshot = snapshot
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
                    if (tsBusy || channel.id == snapshot.activeId) return@setOnClickListener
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC
        RemoteDiagnostics.start(this)
        DiagnosticJournal.installCrashHandler(this)
        DiagnosticJournal.write(this, "APP start Android=${android.os.Build.VERSION.SDK_INT} manufacturer=${Build.MANUFACTURER} model=${Build.MODEL} build=${BuildConfig.VERSION_CODE}")
        DiagnosticJournal.requestUpload(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(22))
            setBackgroundColor(Color.rgb(32, 32, 32))
        }
        screenRoot = root
        val scroll = ScrollView(this).apply { isFillViewport = true; addView(root) }
        setContentView(scroll)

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
        val headerSpace = View(this)
        header.addView(headerSpace, LinearLayout.LayoutParams(0, 1, 1f))
        val menuButton = ImageView(this).apply {
            setImageResource(R.drawable.ic_settings)
            contentDescription = "Innstillinger"
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(9), dp(9), dp(9), dp(9))
            isFocusable = true
            val attrs = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackgroundBorderless))
            background = attrs.getDrawable(0)
            attrs.recycle()
            setOnClickListener { anchor ->
                PopupMenu(this@MainActivity, anchor).apply {
                    menu.add("Oppsett / tilkobling")
                    menu.add("Velg kanal")
                    menu.add("Favorittkanaler")
                    menu.add("Brukere i kanalen")
                    menu.add("Tilkoblingslogg")
                    menu.add("Automatisk testlogg")
                    menu.add("Radioknapper")
                    menu.add("Skjermoppsett")
                    menu.add("Lydinnstillinger")
                    if (radioLayout()) {
                        if (logoutButton.isEnabled) menu.add("Logg av")
                    }
                    menu.add("Sjekk oppdatering")
                    menu.add("Om OktoDrive TS")
                    setOnMenuItemClickListener { item ->
                        when (item.title.toString()) {
                            "Oppsett / tilkobling" -> toggleSetup()
                            "Velg kanal" -> showChannelPicker()
                            "Favorittkanaler" -> showFavorites()
                            "Brukere i kanalen" -> showChannelUsers()
                            "Tilkoblingslogg" -> showDiagnostics()
                            "Automatisk testlogg" -> RemoteDiagnostics.configure(this@MainActivity)
                            "Radioknapper" -> configureButtons()
                            "Skjermoppsett" -> chooseScreenMode(false, updateScreenMode)
                            "Lydinnstillinger" -> showReceiveVolume()
                            "Logg av" -> logout()
                            "Sjekk oppdatering" -> checkForUpdates()
                            else -> AlertDialog.Builder(this@MainActivity).setTitle("OktoDrive TS").setMessage("Versjon ${BuildConfig.VERSION_NAME} · bygg ${BuildConfig.VERSION_CODE}\n${Build.MANUFACTURER} ${Build.MODEL}").setPositiveButton("Lukk", null).show()
                        }
                        true
                    }
                    show()
                }
            }
        }
        header.addView(menuButton, LinearLayout.LayoutParams(dp(54), dp(54)))
        root.addView(header)
        root.addView(spacer(14))

        val serverCard = card()
        setupPanel = serverCard
        serverCard.addView(text("Testpålogging", 22f, navy, true))
        serverCard.addView(spacer(14))

        val (nameBox, nameInput) = field("Fullt navn", prefs.getString("name", "").orEmpty().replace(Regex("(?i)\\s*\\(Test\\)$"), ""), "Fornavn Etternavn")
        serverCard.addView(nameBox)
        serverCard.addView(spacer(10))
        serverCard.addView(text("Testnavnet får automatisk (Test). Tilgang godkjennes av OktoAccess.", 14f, muted))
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
        connectButton.setOnClickListener {
            if (mumbleConnected || reconnecting || connecting) {
                logout()
            } else {
                val name = nameInput.text.toString().trim().replace(Regex("(?i)\\s*\\(Test\\)$"), "").trim()
                val password = passwordInput.text.toString()
                if (name.isBlank() || name.length > 24 || password.isBlank()) {
                    AlertDialog.Builder(this).setMessage("Skriv fullt navn (maks 24 tegn) og eventuelt testpassord.").setPositiveButton("OK", null).show()
                } else {
                    val profile = TeamSpeakTestProfile()
                    val lastChannel = prefs.getInt("last_channel", -1).takeIf {
                        it > 0 && name.equals(prefs.getString("name", ""), ignoreCase = true)
                    }
                    startTeamSpeak(profile.host, profile.port, "$name (Test)", password, lastChannel)
                }
            }
        }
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
            setOnClickListener { showChannelPicker() }
            setOnLongClickListener { saveFavoriteDialog(); true }
        }
        channelCard.addView(activeChannelText)
        channelCard.addView(spacer(10))
        speakerText = text("Ikke tilkoblet", 22f, navy).apply { gravity = Gravity.CENTER; minHeight = dp(64) }
        channelCard.addView(speakerText)
        val nav = LinearLayout(this)
        nav.addView(Button(this).apply { text = "◀ Forrige kanal"; navButtons.add(this); isEnabled = false; isAllCaps = false; setOnClickListener { browseChannel(-1) } }, LinearLayout.LayoutParams(0, dp(54), 1f))
        nav.addView(Button(this).apply { text = "Neste kanal ▶"; navButtons.add(this); isEnabled = false; isAllCaps = false; setOnClickListener { browseChannel(1) } }, LinearLayout.LayoutParams(0, dp(54), 1f))
        channelCard.addView(nav.also { layoutDetails.add(it) })
        channelCard.addView(Button(this).apply { text = "Velg kanal"; navButtons.add(this); isEnabled = false; setOnClickListener { showChannelPicker() } }.also { layoutDetails.add(it) })
        channelCard.addView(spacer(14).also { layoutDetails.add(it) })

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
                            ts?.logUi("PTT down microphonePermission=" + (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED))
                            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                                requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 902)
                            } else if (ts?.pressPtt() == true) {
                                parent.requestDisallowInterceptTouchEvent(true)
                                text = "SENDER – SLIPP FOR Å LYTTE"
                                background = rounded(Color.rgb(190,55,45),12)
                            }
                        }
                        android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL, android.view.MotionEvent.ACTION_POINTER_UP -> {
                            ts?.releasePtt(); text = "HOLD INNE FOR Å SNAKKE"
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

        updateScreenMode = {
            val compact = radioLayout()
            layoutDetails.forEach { it.visibility = if (compact) View.GONE else View.VISIBLE }
            titleBlock.visibility = if (compact) View.GONE else View.VISIBLE
            headerSpace.visibility = if (compact) View.VISIBLE else View.GONE
            channelCard.background = if (compact) null else rounded(Color.rgb(44, 44, 44), 18, border)
            activeChannelText.isClickable = true
            activeChannelText.isLongClickable = true
            if (Build.VERSION.SDK_INT >= 26) activeChannelText.defaultFocusHighlightEnabled = !compact
            speakerText.minHeight = dp(if (compact) 34 else 64)
            val inset = dp(if (compact) 9 else 16)
            root.setPadding(inset, inset, inset, inset)
            header.setPadding(dp(12), dp(if (compact) 2 else 14), dp(8), dp(if (compact) 2 else 14))
            channelCard.setPadding(dp(14), dp(if (compact) 8 else 18), dp(14), dp(10))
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
            connectionStatus.text = "● Tilkoblet TeamSpeak"
            connectionStatus.setTextColor(Color.rgb(73, 210, 115))
            logoutButton.isEnabled = true
            connectButton.text = "KOBLE FRA"
            applyAudioSettings()
            refreshMuteUi()
            retained.snapshot?.let(::renderTsSnapshot)
            refreshHandler.post(speakerTick)
            scheduleTsRefresh(client)
            scheduleLogCheckpoint(client, 0)
        } else if (prefs.getBoolean("resume_session", true) &&
            nameInput.text.isNotBlank() && passwordInput.text.isNotBlank()
        ) {
            if (retained != null) {
                retained.client.close()
                RadioService.stop(this)
            }
            root.post { if (!isDestroyed && !connecting && ts == null) connectButton.performClick() }
        }
    }
}
