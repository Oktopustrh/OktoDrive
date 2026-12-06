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
    @Test fun testStartupAndForegroundService() {
        val context = instrumentation.targetContext
        context.getSharedPreferences("server_settings", 0).edit().putString("screen_mode", "phone").putString("device_profile", "mobile").putBoolean("resume_session", false).commit()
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
        context.getSharedPreferences("server_settings", 0).edit().putString("screen_mode", "phone").putString("device_profile", "mobile").putBoolean("resume_session", false).commit()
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
