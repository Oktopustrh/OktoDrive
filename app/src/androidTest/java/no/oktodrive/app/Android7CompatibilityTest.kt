package no.oktodrive.app

import android.app.NotificationManager
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import io.github.jaredmdobson.concentus.OpusDecoder

/** Runs on API 24: covers APIs that compiled successfully with the old minSdk=26. */
@RunWith(AndroidJUnit4::class)
class Android7CompatibilityTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    @Test fun testGithubUpdateHttpsWithBundledRootsAndNormalTrust() {
        val context = instrumentation.targetContext
        assertTrue("Public APK must not contain a test-server password", BuildConfig.TEST_SERVER_PASSWORD.isEmpty())
        val http = UpdateHttp(context)
        val api = "https://api.github.com/repos/Oktopustrh/OktoDrive/releases/tags/ts-latest"
        val release = http.json(api, "instrumentation-release")
        val assets = release.getJSONArray("assets")
        val manifestUrl = (0 until assets.length()).map { assets.getJSONObject(it) }
            .first { it.getString("name") == "update-ts.json" }.getString("browser_download_url")
        val manifest = http.json(manifestUrl, "instrumentation-manifest")
        val apkUrl = manifest.getString("downloadUrl")
        val apk = http.download(apkUrl, "instrumentation-apk")
        fun sha(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        assertEquals(manifest.getString("sha256"), sha(apk))

        // Reproduce an OEM with no usable system roots: only the shipped public
        // CA bundle is used for these handshakes. Hostname verification stays on.
        val certificates = context.resources.openRawResource(R.raw.github_update_roots).use {
            java.security.cert.CertificateFactory.getInstance("X.509").generateCertificates(it)
        }
        assertEquals(12, certificates.size)
        val store = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType()).apply { load(null) }
        certificates.forEachIndexed { index, cert -> store.setCertificateEntry("root-$index", cert) }
        val managers = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        val tls = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(null, managers.trustManagers, null) }
        val hosts = setOf("api.github.com", "github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com", "github-releases.githubusercontent.com")
        fun bundledOnly(address: String): ByteArray {
            var url = java.net.URL(address)
            repeat(8) {
                assertEquals("https", url.protocol)
                assertTrue("Unexpected redirect host ${url.host}", url.host in hosts)
                val c = (url.openConnection() as javax.net.ssl.HttpsURLConnection).apply {
                    sslSocketFactory = tls.socketFactory
                    instanceFollowRedirects = false
                    connectTimeout = 15000; readTimeout = 30000
                    setRequestProperty("User-Agent", "OktoDrive-TS-Android7-test")
                }
                try {
                    val code = c.responseCode
                    android.util.Log.i("OktoDriveTlsTest", "bundle-only host=${url.host} HTTP=$code cipher=${c.cipherSuite}")
                    if (code in listOf(301, 302, 303, 307, 308)) {
                        url = java.net.URL(url, c.getHeaderField("Location"))
                    } else {
                        assertEquals(200, code)
                        return c.inputStream.use { it.readBytes() }
                    }
                } finally { c.disconnect() }
            }
            throw AssertionError("Too many redirects")
        }
        val rootRelease = org.json.JSONObject(String(bundledOnly(api), Charsets.UTF_8))
        assertEquals("ts-latest", rootRelease.getString("tag_name"))
        val rootManifest = org.json.JSONObject(String(bundledOnly(manifestUrl), Charsets.UTF_8))
        assertEquals(manifest.getString("sha256"), rootManifest.getString("sha256"))
        assertEquals(manifest.getString("sha256"), sha(bundledOnly(apkUrl)))
    }
    @Test fun testStartupAndForegroundService() {
        val context = instrumentation.targetContext
        context.getSharedPreferences("server_settings", 0).edit().putString("screen_mode", "phone").putString("device_profile", "mobile").putBoolean("resume_session", false).putBoolean("auto_connect_enabled", false).putInt("release_notes_seen", BuildConfig.VERSION_CODE).commit()
        context.getSharedPreferences("remote_diagnostics", 0).edit().putBoolean("consent", false).commit()
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        try {
            // TS3J uses Java 8 Base64 while generating and persisting identities.
            val identity = com.github.manevolent.ts3j.identity.LocalIdentity.generateNew(8)
            val file = java.io.File(context.cacheDir, "android7-test-identity.ini")
            try {
                identity.save(file)
                val restored = file.inputStream().use { com.github.manevolent.ts3j.identity.LocalIdentity.read(it) }
                assertEquals(identity.uid.toBase64(), restored.uid.toBase64())
            } finally { file.delete() }
            instrumentation.runOnMainSync { RadioService.start(context) }
            instrumentation.waitForIdleSync()
            val notifications = context.getSystemService(NotificationManager::class.java)
            val deadline = android.os.SystemClock.elapsedRealtime() + 5000
            while (notifications.activeNotifications.none { it.id == 301 } && android.os.SystemClock.elapsedRealtime() < deadline) {
                android.os.SystemClock.sleep(100)
            }
            assertTrue("Radio foreground notification missing", notifications.activeNotifications.any { it.id == 301 })
            DiagnosticJournal.write(context, "ANDROID7 compatibility test " + java.time.Instant.now())
        } finally {
            instrumentation.runOnMainSync { RadioService.stop(context); activity.finish() }
        }
    }

    @Test fun testSettingsCategoriesCollapsedAndNamesPreserved() {
        val context = instrumentation.targetContext
        context.getSharedPreferences("server_settings", 0).edit().putString("screen_mode", "phone").putString("device_profile", "mobile").putBoolean("resume_session", false).putBoolean("auto_connect_enabled", false).putInt("release_notes_seen", BuildConfig.VERSION_CODE).commit()
        context.getSharedPreferences("remote_diagnostics", 0).edit().putBoolean("consent", false).commit()
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            instrumentation.runOnMainSync {
                fun find(view: android.view.View): android.view.View? {
                    if (view.contentDescription == "Innstillinger") return view
                    if (view is android.view.ViewGroup) for(i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
                    return null
                }
                assertTrue(find(activity.window.decorView)?.performClick() == true)
            }
            instrumentation.waitForIdleSync()
            val directory = ClientDirectory()
            directory.update(430, "Odd Skaset B8000", "uid", 1, 0)
            directory.leave(430)
            assertEquals("Odd Skaset B8000", directory.name(430))
        } finally { instrumentation.runOnMainSync { activity.finish() } }
    }


    @Test fun testTxControlsPersistWithoutChangingReceiveSettings() {
        val context = instrumentation.targetContext
        val settings = context.getSharedPreferences("server_settings", 0)
        settings.edit().putString("screen_mode", "phone").putString("device_profile", "mobile")
            .putBoolean("resume_session", false).putBoolean("auto_connect_enabled", false).putInt("release_notes_seen", BuildConfig.VERSION_CODE).putInt("rx_gain", 137).putBoolean("rx_agc", false)
            .putInt("tx_gain_db", 6).putInt("tx_eq_db", -3).commit()
        context.getSharedPreferences("remote_diagnostics", 0).edit().putBoolean("consent", false).commit()
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            instrumentation.runOnMainSync {
                fun all(view: android.view.View): List<android.view.View> = listOf(view) +
                    if (view is android.view.ViewGroup) (0 until view.childCount).flatMap { all(view.getChildAt(it)) } else emptyList()
                val dialog = activity.showTxLevel()
                try {
                    val views = all(dialog.window!!.decorView)
                    val labels = views.filterIsInstance<android.widget.TextView>().map { it.text.toString() }
                    assertTrue(labels.contains("TX-forsterkning: +6 dB"))
                    assertTrue(labels.contains("TX-diskant: -3 dB"))
                    assertTrue(labels.contains("TEST – DIGITAL STILLHET"))
                    val gain = views.filterIsInstance<android.widget.SeekBar>().first { it.contentDescription == "TX-forsterkning" }
                    assertEquals(24, gain.max)
                    assertEquals(18, gain.progress)
                    val eq = views.filterIsInstance<android.widget.SeekBar>().first { it.contentDescription == "TX-diskant" }
                    assertEquals(24, eq.max)
                    assertEquals(21, eq.progress)
                    // Keyboard input exercises the real user-originated listener.
                    eq.isFocusableInTouchMode = true
                    assertTrue(eq.requestFocus())
                    eq.keyProgressIncrement = 1
                    repeat(3) {
                        eq.onKeyDown(android.view.KeyEvent.KEYCODE_DPAD_LEFT,
                            android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_LEFT))
                    }
                    assertEquals(18, eq.progress)
                    assertEquals(-6, settings.getInt("tx_eq_db", 0))
                    assertEquals(137, settings.getInt("rx_gain", 0))
                    assertFalse(settings.getBoolean("rx_agc", true))
                } finally { dialog.dismiss() }
                val reopened = activity.showTxLevel()
                try {
                    assertEquals(18, all(reopened.window!!.decorView).filterIsInstance<android.widget.SeekBar>()
                        .first { it.contentDescription == "TX-diskant" }.progress)
                } finally { reopened.dismiss() }
            }
        } finally { instrumentation.runOnMainSync { activity.finish() } }
    }


    @Test fun testAutoConnectPreferenceSurvivesLogoutAndRestart() {
        val context = instrumentation.targetContext
        val prefs = context.getSharedPreferences("server_settings", 0)
        prefs.edit().putString("screen_mode", "phone").putBoolean("auto_connect_enabled", false)
            .putInt("release_notes_seen", BuildConfig.VERSION_CODE).commit()
        context.getSharedPreferences("remote_diagnostics", 0).edit().putBoolean("consent", false).commit()
        var activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        instrumentation.runOnMainSync {
            prefs.edit().putBoolean("auto_connect_enabled", true).commit()
            activity.logout()
            assertTrue(prefs.getBoolean("auto_connect_enabled", false))
            assertFalse(prefs.getBoolean("resume_session", true))
            activity.finish()
        }
        instrumentation.waitForIdleSync()
        activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            assertTrue(prefs.getBoolean("auto_connect_enabled", false))
            assertTrue(AutoConnectPolicy.shouldStart(true, true, false, prefs.getBoolean("resume_session", true)))
        } finally { instrumentation.runOnMainSync { activity.finish() } }
    }

    @Test fun testUpdateDialogShowsNotesBeforeUserChoosesDownload() {
        val context = instrumentation.targetContext
        context.getSharedPreferences("server_settings", 0).edit().putString("screen_mode", "phone")
            .putBoolean("auto_connect_enabled", false).putInt("release_notes_seen", BuildConfig.VERSION_CODE).commit()
        context.getSharedPreferences("remote_diagnostics", 0).edit().putBoolean("consent", false).commit()
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val downloads = java.util.concurrent.atomic.AtomicInteger()
        try {
            instrumentation.runOnMainSync {
                val update = AppUpdate("no.oktodrive.ts", 9999, "test", 24, "", "")
                val manifest = org.json.JSONObject().put("releaseNotes", "Forbedret automatisk tilkobling")
                val dialog = PilotReleaseNotes.updateDialog(activity, update, 1057, manifest) { downloads.incrementAndGet() }
                dialog.show()
                val message = dialog.findViewById<android.widget.TextView>(android.R.id.message).text.toString()
                assertTrue(message.contains("Dette er nytt"))
                assertTrue(message.contains("Forbedret automatisk tilkobling"))
                assertEquals(0, downloads.get())
                dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).performClick()
                assertEquals(0, downloads.get())
                val next = PilotReleaseNotes.updateDialog(activity, update, 1057, manifest) { downloads.incrementAndGet() }
                next.show()
                next.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
            }
            instrumentation.waitForIdleSync()
            assertEquals(1, downloads.get())
        } finally { instrumentation.runOnMainSync { activity.finish() } }
    }

    @Test fun testPackagedReleaseNotesMatchInstalledBuild() {
        val entries = PilotReleaseNotes.installed(instrumentation.targetContext)
        val current = entries.single { it.code == BuildConfig.VERSION_CODE.toLong() }
        assertEquals(BuildConfig.VERSION_NAME, current.name)
        assertTrue(current.notes.isNotBlank())
        assertTrue(current.notes.length <= 1200)
        assertTrue(current.notes.contains("•"))
    }


    @Test fun testPttDoesNotEndSpeechWhenCaptureQueueTemporarilyEmpties() {
        val audio = RadioAudio(log = {})
        fun set(name: String, value: Any) {
            RadioAudio::class.java.getDeclaredField(name).apply { isAccessible = true }.set(audio, value)
        }
        try {
            // Isolate the transport contract from microphone hardware and a live server.
            set("running", true); set("talking", true)
            repeat(5) { assertTrue(audio.isReady()); assertTrue(audio.provide().isEmpty()) }
            @Suppress("UNCHECKED_CAST")
            val queue = RadioAudio::class.java.getDeclaredField("outgoing").apply { isAccessible = true }
                .get(audio) as java.util.concurrent.ArrayBlockingQueue<ByteArray>
            val packet = byteArrayOf(1, 2, 3)
            queue.offer(packet)
            assertArrayEquals(packet, audio.provide())
            assertTrue("Empty queue must not signal end of speech while PTT is held", audio.isReady())
            set("talking", false)
            set("txDrainUntil", android.os.SystemClock.elapsedRealtime() + 200L)
            assertTrue(audio.isReady())
            android.os.SystemClock.sleep(250)
            assertFalse("End of speech is allowed after PTT release and bounded drain", audio.isReady())
        } finally { audio.close() }
    }
    @Test fun testRadioPowerProtectionReleasesWhenDisconnectedOrDisabled() {
        val guard = RadioPowerProtection(instrumentation.targetContext) {}
        try {
            guard.update(true, true)
            assertTrue(guard.cpuHeld)
            guard.update(false, true)
            assertFalse(guard.cpuHeld)
            guard.update(true, false)
            assertFalse(guard.cpuHeld)
            guard.update(true, true)
            assertTrue(guard.cpuHeld)
        } finally { guard.close() }
        assertFalse(guard.cpuHeld)
    }

    @Test fun testSoftwareOpusProducesDecodableSpeech() {
        val encoder = SoftwareOpusEncoder()
        val decoder = OpusDecoder(48000, 1)
        val decoded = ShortArray(960)
        var energy = 0L
        repeat(20) { frame ->
            val pcm = ByteArray(1920)
            repeat(960) { i ->
                val sample = (kotlin.math.sin(2 * Math.PI * 440 * (frame * 960 + i) / 48000) * 8000).toInt()
                pcm[2 * i] = sample.toByte()
                pcm[2 * i + 1] = (sample shr 8).toByte()
            }
            val packet = encoder.encode(pcm)
            assertTrue(packet.size in 1..1275)
            assertEquals(960, decoder.decode(packet, 0, packet.size, decoded, 0, 960, false))
            energy += decoded.sumOf { it.toLong() * it }
        }
        assertTrue("Decoded audio is silent", energy > 1_000_000)
    }
}
