package no.oktodrive.app

import java.util.concurrent.ConcurrentHashMap

internal class AudioMetricsAggregator {

    enum class Stage {
        TOTAL,
        SPEEX,
        EQ,
        GAIN,
        OPUS,
        DECODE,
        RENDER,
        AUDIO_READ,
        AUDIO_WRITE
    }

    data class StageSnapshot(
        val count: Long,
        val meanNs: Long,
        val p95Ns: Long,
        val maxNs: Long,
        val cpuNs: Long,
        val waitNs: Long
    )

    private data class StageStats(
        var count: Long = 0,
        var sumNs: Long = 0,
        var maxNs: Long = 0,
        var cpuNs: Long = 0,
        var waitNs: Long = 0,
        val samples: LongArray = LongArray(256),
        var sampleCount: Int = 0,
        var sampleIndex: Int = 0
    ) {
        fun add(durationNs: Long, cpuDurationNs: Long, waitDurationNs: Long) {
            count += 1
            sumNs += durationNs
            if (durationNs > maxNs) maxNs = durationNs
            cpuNs += cpuDurationNs
            waitNs += waitDurationNs
            samples[sampleIndex] = durationNs
            sampleIndex = (sampleIndex + 1) % samples.size
            if (sampleCount < samples.size) sampleCount += 1
        }

        fun snapshot(): StageSnapshot {
            val mean = if (count == 0L) 0L else sumNs / count
            val sorted = samples.copyOf(sampleCount).sortedArray()
            val p95 = if (sorted.isEmpty()) 0L else sorted[((sorted.size - 1) * 95) / 100]
            return StageSnapshot(
                count = count,
                meanNs = mean,
                p95Ns = p95,
                maxNs = maxNs,
                cpuNs = cpuNs,
                waitNs = waitNs
            )
        }
    }

    private val stageStats = ConcurrentHashMap<Stage, StageStats>()

    fun record(stage: Stage, durationNs: Long, cpuDurationNs: Long = 0L, waitDurationNs: Long = 0L) {
        val stats = stageStats.computeIfAbsent(stage) { StageStats() }
        synchronized(stats) {
            stats.add(durationNs = durationNs, cpuDurationNs = cpuDurationNs, waitDurationNs = waitDurationNs)
        }
    }

    fun snapshot(): Map<Stage, StageSnapshot> {
        val result = mutableMapOf<Stage, StageSnapshot>()
        stageStats.forEach { (stage, stats) ->
            synchronized(stats) {
                result[stage] = stats.snapshot()
            }
        }
        return result
    }
}
