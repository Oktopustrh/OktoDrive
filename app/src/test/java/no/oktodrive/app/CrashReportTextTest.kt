package no.oktodrive.app

import org.junit.Assert.*
import org.junit.Test

class CrashReportTextTest {
    @Test fun javaIncludesCauseAndStackButNoPrivateMessage() {
        val cause = IllegalArgumentException("password=private-value")
        val outer = IllegalStateException("private radio name", cause)
        val report = CrashReportText.java("TS-capture", outer)
        assertTrue(report.contains("CRASH type=java thread=TS-capture"))
        assertTrue(report.contains("CAUSE java.lang.IllegalStateException"))
        assertTrue(report.contains("CAUSE java.lang.IllegalArgumentException"))
        assertTrue(report.contains("CrashReportTextTest"))
        assertFalse(report.contains("private-value"))
        assertFalse(report.contains("private radio name"))
    }
    @Test fun nativeKeepsSignalAndBacktraceWithoutMemoryOrLogcat() {
        val report = CrashReportText.native("""
            Crash type: 'native'
            App version: '0.3.27 (1057)'
            signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0
            backtrace:
                #00 pc 00001234 /data/app/no.oktodrive.ts/lib/arm/liboktodrive_speex.so (filter+12)
                #01 pc 00001238 /data/app/no.oktodrive.ts/lib/arm/liboktodrive_speex.so

            memory near x0:
            password=private-value
            logcat:
            secret account details
        """.trimIndent())
        assertTrue(report.contains("CRASH type=native"))
        assertTrue(report.contains("signal 11"))
        assertTrue(report.contains("liboktodrive_speex.so"))
        assertFalse(report.contains("password"))
        assertFalse(report.contains("secret account"))
    }
    @Test fun reportsAreBoundedEvenForLargeStacks() {
        val error = IllegalStateException()
        error.stackTrace = Array(4000) { StackTraceElement("VeryLongClassName".repeat(40), "method", "File.kt", 1) }
        assertTrue(CrashReportText.java("thread", error).length <= 24000)
        assertTrue(CrashReportText.native("signal 11 " + "x".repeat(1000000)).length <= 24000)
    }
}
