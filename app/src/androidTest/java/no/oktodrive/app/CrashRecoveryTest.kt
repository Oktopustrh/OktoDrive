package no.oktodrive.app

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Invoked one method at a time by CI; trigger methods intentionally terminate only the emulator app. */
@RunWith(AndroidJUnit4::class)
class CrashRecoveryTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun prepare() {
        context.getSharedPreferences("remote_diagnostics", 0).edit().putBoolean("consent", false).commit()
        DiagnosticJournal.installCrashHandler(context)
        // Suppress the runner's own handler on this background thread: exercise the real app handler.
    }
    @Test fun triggerJavaCrash() {
        prepare()
        val thread = Thread({ throw IllegalStateException("CI crash recovery probe", IllegalArgumentException("CI cause")) }, "CI-crash-probe")
        thread.uncaughtExceptionHandler = Thread.getDefaultUncaughtExceptionHandler()
        thread.start()
        thread.join(15000)
        fail("The Java crash did not terminate the test process")
    }
    @Test fun verifyJavaRecovery() = awaitReport("CRASH type=java", "CAUSE java.lang.IllegalArgumentException")
    @Test fun triggerNativeCrash() {
        prepare()
        xcrash.XCrash.testNativeCrash(false)
        fail("The native crash did not terminate the test process")
    }
    @Test fun verifyNativeRecovery() = awaitReport("CRASH type=native", "signal ", "#00")
    @Test fun triggerUnexplainedStop() {
        prepare()
        android.os.Process.killProcess(android.os.Process.myPid())
        fail("Process kill did not terminate the process")
    }
    @Test fun verifyUnexplainedStop() = awaitReport("PROCESS_STOP_UNCONFIRMED", "cause=unknown")
    private fun awaitReport(vararg required: String) {
        DiagnosticJournal.installCrashHandler(context)
        val deadline = android.os.SystemClock.elapsedRealtime() + 15000
        var report: String
        do {
            report = DiagnosticJournal.read(context)
            if (required.all { report.contains(it) }) return
            android.os.SystemClock.sleep(100)
        } while (android.os.SystemClock.elapsedRealtime() < deadline)
        fail("Missing recovered report: ${required.joinToString()}; journal=$report")
    }
}
