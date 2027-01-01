package com.skripsi.smarthiking.service

// Keep the sequence on BLE reconnect. A different dashboard session restarts it.
internal class SessionCounter {
    private var start: Long? = null
    private var sequence = 1
    private var sessionId: Long? = null

    @Synchronized
    fun select(id: Long?) {
        if (id != null && id != sessionId) {
            sessionId = id
            start = null
            sequence = 1
        }
    }

    @Synchronized
    fun connection(ready: Boolean, now: Long): Long? {
        if (ready && start == null) start = now
        return start
    }

    @Synchronized
    fun next(expected: Long? = start): Int? {
        if (start == null || start != expected) return null
        val current = sequence
        sequence = (current + 1) and 0xFFFF
        return current
    }
}
