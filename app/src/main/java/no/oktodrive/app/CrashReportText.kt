package no.oktodrive.app

/** Bounded technical crash data only: no exception messages, logcat, memory or network dumps. */
internal object CrashReportText {
    fun java(thread: String, error: Throwable): String = buildString {
        append("CRASH type=java thread=").append(thread.replace(Regex("[\\r\\n]"), " ").take(80)).append('\n')
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        var cause: Throwable? = error
        var count = 0
        while (cause != null && count++ < 8 && seen.add(cause)) {
            append("CAUSE ").append(cause.javaClass.name).append('\n')
            cause.stackTrace.take(40).forEach { append("  at ").append(it).append('\n') }
            cause = cause.cause
        }
    }.take(24000)

    fun native(text: String): String = buildString {
        append("CRASH type=native\n")
        var stack = false
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line == "backtrace:" || line == "java stacktrace:") { stack = true; append(line).append('\n'); continue }
            if (line.isEmpty()) { stack = false; continue }
            if (line.startsWith("signal ") || line.startsWith("pid:") ||
                listOf("Crash type:", "Start time:", "Crash time:", "App version:", "API level:", "ABI:").any { line.startsWith(it) } ||
                (stack && (line.startsWith("#") || line.startsWith("at ")))) {
                append(line.take(900)).append('\n')
            }
        }
    }.take(24000)
}
