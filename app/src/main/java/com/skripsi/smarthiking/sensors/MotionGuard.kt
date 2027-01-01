package com.skripsi.smarthiking.sensors

// SensorEvent.timestamp and elapsedRealtimeNanos share the same monotonic clock.
internal class MotionGuard {
    private var until = -1L
    private var previous: Int? = null
    private var previousTime = -1L
    private var accepted = 0

    fun suppress(now: Long, duration: Long) {
        until = maxOf(until, now + duration + 250L)
    }

    fun blocked(time: Long) = time <= until

    fun reset(now: Long) {
        previous = null
        previousTime = now
        accepted = 0
    }

    // A delayed cumulative report can contain vibration-induced steps.
    // Discard ambiguous deltas across a vibration and rebase instead of catching up.
    fun count(total: Int, time: Long): Int {
        if (time < previousTime) return accepted
        val before = previous
        if (before != null && previousTime > until && total > before) accepted += total - before
        previousTime = time
        previous = total
        return accepted
    }
}
