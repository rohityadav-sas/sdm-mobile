package com.sdm.app

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.exp

internal const val DISPLAY_MS = 120L
private const val WINDOW = 3000L

// Same three-second window and adaptive smoothing as desktop SDM. Each active
// transfer has one fixed-size ring. Only the network counter is shared by workers.
internal class SpeedMeter(now: Long) {
    val received = AtomicLong()
    private val times = LongArray(32)
    private val counts = LongArray(times.size)
    private var first = 0
    private var last = 0
    private var speed = 0.0
    init { times[0] = now }

    fun sample(now: Long): Long {
        val bytes = received.get()
        val dt = now - times[last]
        if (dt < 50) return speed.toLong()
        if (bytes == 0L) {
            times[last] = now
            return 0L
        }
        last = (last + 1) % times.size
        if (last == first) first = (first + 1) % times.size
        times[last] = now
        counts[last] = bytes
        val cutoff = now - WINDOW
        var next = (first + 1) % times.size
        while (next != last && times[next] <= cutoff) {
            first = next
            next = (first + 1) % times.size
        }
        // Interpolate at the window boundary even if the main thread ran late.
        val excess = (cutoff - times[first]).coerceAtLeast(0)
        val dtSeg = (times[next] - times[first]).coerceAtLeast(1L)
        val before = (counts[next] - counts[first]).toDouble() * excess / dtSeg
        val span = (now - times[first]).coerceAtLeast(1L)
        val delta = ((bytes - counts[first]) - before).coerceAtLeast(0.0)
        val rate = delta * 1000.0 / minOf(WINDOW, span)
        if (!rate.isFinite()) return speed.toLong()
        if (speed < 1 || rate <= 0) speed = rate.coerceAtLeast(0.0)
        else {
            val tau = if (abs(rate - speed) > speed * 0.15) 450.0 else 850.0
            speed += (rate - speed) * (1 - exp(-dt / tau))
        }
        return speed.toLong().coerceAtLeast(0L)
    }
}

// A playlist gives an exact count of segments even when it has no byte total.
// Count in-flight fractions separately from the writer's resumable checkpoint.
internal const val PART = 1_000_000L
internal class StreamProgress(private var remainingTracks: Int) {
    private var count = 0
    @Volatile private var total = 0
    val loaded = AtomicLong()
    val bytes = AtomicLong()
    val committed = AtomicInteger()

    @Synchronized fun register(parts: Int, start: Int, offset: Long, seededCount: Int = 0, seededBytes: Long = 0L) {
        count += parts
        committed.addAndGet(start)
        loaded.addAndGet((start + seededCount) * PART)
        bytes.addAndGet(offset + seededBytes)
        if (--remainingTracks == 0) total = count
    }

    fun isReady(): Boolean = total > 0

    fun fraction(live: Boolean): Double {
        val n = total
        if (n == 0) return -1.0
        val done = if (live) loaded.get().toDouble() / PART else committed.get().toDouble()
        return (done / n).coerceIn(0.0, 1.0)
    }
}
