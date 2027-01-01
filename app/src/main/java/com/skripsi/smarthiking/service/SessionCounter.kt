package com.skripsi.smarthiking.service

// One instance per monitoring service. A temporary BLE loss does not end the hike.
internal class SessionCounter {
    private var start: Long? = null
    private var sequence = 1

    @Synchronized
    fun connection(ready: Boolean, now: Long): Long? {
        if (ready && start == null) start = now
        return start
    }

    @Synchronized
    fun next(): Int? {
        if (start == null) return null
        val current = sequence
        sequence = (current + 1) and 0xFFFF
        return current
    }
}
