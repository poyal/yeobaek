package com.poyal.yeobaek.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Accessed on the main dispatcher. Only the delay is cancellable by a new position. */
internal class TextPositionSaver(
    private val scope: CoroutineScope,
    private val write: suspend (ReadingPosition) -> Boolean,
) {
    private val writer = Mutex()
    private var timer: Job? = null
    private var pending: ReadingPosition? = null
    var latest: ReadingPosition? = null
        private set

    fun reset(initial: ReadingPosition? = null) {
        timer?.cancel()
        timer = null
        latest = initial
        pending = initial
    }

    fun report(value: ReadingPosition) {
        reset(value)
        timer = scope.launch {
            delay(300)
            timer = null
            flush()
        }
    }

    suspend fun flush() {
        timer?.cancel()
        timer = null
        writer.withLock {
            val position = pending ?: return
            if (write(position) && pending === position) pending = null
        }
    }
}
