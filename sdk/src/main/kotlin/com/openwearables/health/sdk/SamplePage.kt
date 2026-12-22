package com.openwearables.health.sdk

/**
 * A series record (heart rate, power, speed, cadence) holds many samples, and each sample is
 * uploaded as its own record. Pages of these types are capped by samples, not records, so one
 * round can't grow to hundreds of thousands of samples and run out of memory.
 */
internal object SamplePage {
    /** Samples per record assumed for a type's first page. */
    const val INITIAL_SAMPLES_PER_RECORD = 100.0

    /** Records to request so a page holds about [budget] samples. */
    fun pageSize(budget: Int, samplesPerRecord: Double): Int =
        (budget / samplesPerRecord).toInt().coerceIn(1, maxOf(1, budget))

    /** How many leading records fit in [budget] samples; always at least one. */
    fun recordsWithin(sampleCounts: List<Int>, budget: Int): Int {
        var total = 0
        for ((index, count) in sampleCounts.withIndex()) {
            total += count
            if (total > budget) return maxOf(1, index)
        }
        return sampleCounts.size
    }
}
