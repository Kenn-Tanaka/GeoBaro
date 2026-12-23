package jp.geobaro.app

internal data class PressureSample(val hPa: Double, val elapsedNanos: Long)

internal class PressureFilter {
    private val samples = ArrayDeque<PressureSample>()
    private var filtered: PressureSample? = null

    fun clear() {
        samples.clear()
        filtered = null
    }

    fun add(sample: PressureSample): PressureSample? {
        val previous = samples.lastOrNull()
        if (previous != null) {
            val gap = sample.elapsedNanos - previous.elapsedNanos
            if (gap < 0L || gap > 2_000_000_000L) clear()
            else if (gap < 100_000_000L) return filtered
        }
        samples.addLast(sample)
        while (sample.elapsedNanos - samples.first().elapsedNanos > 5_000_000_000L) samples.removeFirst()
        if (samples.size < 5 || sample.elapsedNanos - samples.first().elapsedNanos < 2_000_000_000L) {
            filtered = null
            return null
        }
        val values = samples.map { it.hPa }.sorted()
        val median = (values[(values.size - 1) / 2] + values[values.size / 2]) / 2.0
        val result = PressureSample(median, sample.elapsedNanos)
        filtered = result
        return result
    }
}

internal fun PressureSample.isFresh(nowNanos: Long): Boolean =
    nowNanos - elapsedNanos in 0L..2_000_000_000L
