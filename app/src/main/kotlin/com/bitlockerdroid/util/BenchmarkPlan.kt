package com.bitlockerdroid.util

import java.util.Random

internal const val MIB = 1024 * 1024
internal const val BLOCK = 4096
internal const val BENCH_READ_CHUNK = 512 * 1024
internal const val BENCH_WRITE_CHUNK = 256 * 1024

class BenchmarkPlan private constructor(
    val profile: String, val warmup: Int, val samples: Int, val seed: Int,
    val readMiB: Int, val writeMiB: Int, val randomReads: Int, val randomWrites: Int,
    val regionMiB: Int
) {
    val totalRounds get() = warmup + samples
    internal val regionBytes get() = regionMiB * MIB

    fun writeBytes(tests: Set<BenchmarkTestType>): Long {
        val seq = if (BenchmarkTestType.SEQ_WRITE in tests) writeMiB.toLong() * MIB * totalRounds else 0L
        val random = if (BenchmarkTestType.RAND_4K_WRITE in tests)
            regionBytes + randomWrites.toLong() * BLOCK * totalRounds else 0L
        return seq + random
    }

    internal fun requiredSpace(tests: Set<BenchmarkTestType>): Long =
        (if (BenchmarkTestType.SEQ_WRITE in tests) writeMiB.toLong() * MIB else 0L) +
            (if (BenchmarkTestType.RAND_4K_WRITE in tests) regionBytes else 0)

    // Use whole, disjoint windows until the volume wraps. Reserve the first 64 sectors.
    internal fun window(volumeBytes: Long, sector: Int, round: Int, random: Boolean): Long {
        require(round in 0 until totalRounds)
        val start = 64L * sector.coerceAtLeast(512)
        val size = if (random) regionBytes else readMiB * MIB
        require(volumeBytes >= start + size) { "Volume too small for benchmark profile" }
        val count = (volumeBytes - start) / size
        val slot = (seed.toLong() + round + if (random) count / 2 else 0L) % count
        return start + slot * size
    }

    // java.util.Random defines a stable sequence across Android/JVM versions.
    internal fun offsets(round: Int, write: Boolean): IntArray {
        val rng = Random(seed.toLong() + 2L * round + if (write) 1L else 0L)
        return IntArray(if (write) randomWrites else randomReads) { rng.nextInt(regionBytes / BLOCK) * BLOCK }
    }

    companion object {
        const val VERSION = 2
        fun create(profile: String = "quick", warmup: Int? = null, samples: Int? = null, seed: Int = 42): BenchmarkPlan {
            require(warmup == null || warmup in 0..8)
            require(samples == null || samples in 1..30)
            require(seed >= 0)
            return when (profile) {
                "quick" -> BenchmarkPlan(profile, warmup ?: 1, samples ?: 3, seed, 32, 16, 100, 50, 16)
                "standard" -> BenchmarkPlan(profile, warmup ?: 3, samples ?: 10, seed, 128, 64, 1000, 250, 128)
                else -> throw IllegalArgumentException("Unknown benchmark profile")
            }
        }
    }
}

internal class Measurement(
    val bytes: Long, val elapsedNs: Long, val syncNs: Long = 0,
    val latenciesNs: LongArray = longArrayOf(), val peakMiB: Double = 0.0,
    val offset: Long = 0
) {
    init {
        require(bytes > 0 && elapsedNs > 0 && syncNs in 0..elapsedNs)
        if (latenciesNs.isNotEmpty()) {
            require(latenciesNs.all { it >= 0 } && latenciesNs.sum() == elapsedNs)
            require(bytes == latenciesNs.size.toLong() * BLOCK)
        }
    }
    val mibPerSec get() = bytes * 1e9 / elapsedNs / MIB
    val iops get() = latenciesNs.size * 1e9 / elapsedNs
    val latencyMs get() = elapsedNs / 1e6 / latenciesNs.size

    fun percentiles(): Map<String, Long> {
        if (latenciesNs.isEmpty()) return emptyMap()
        val sorted = latenciesNs.sortedArray()
        return buildMap {
            for (p in listOf(50, 95, 99)) {
                if (sorted.size * (100 - p) >= 100) put("p$p", sorted[(sorted.size * p - 1) / 100])
            }
            put("max", sorted.last())
        }
    }
}

internal typealias Measurements = Map<BenchmarkTestType, Measurement>

internal data class BenchmarkRound(val index: Int, val warmup: Boolean, val data: Measurements)

internal fun aggregate(rounds: List<BenchmarkRound>): Measurements {
    val samples = rounds.filterNot { it.warmup }
    require(samples.isNotEmpty() && samples.all { it.data.keys == samples.first().data.keys })
    return samples.first().data.keys.associateWith { test ->
        val series = samples.map { it.data.getValue(test) }
        val latency = LongArray(series.sumOf { it.latenciesNs.size })
        var pos = 0
        for (item in series) {
            item.latenciesNs.copyInto(latency, pos)
            pos += item.latenciesNs.size
        }
        Measurement(series.sumOf { it.bytes }, series.sumOf { it.elapsedNs }, series.sumOf { it.syncNs },
            latency, series.maxOf { it.peakMiB })
    }
}
