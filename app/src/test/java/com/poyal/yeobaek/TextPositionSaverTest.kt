package com.poyal.yeobaek

import com.poyal.yeobaek.data.ReadingPosition
import com.poyal.yeobaek.data.TextPositionSaver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TextPositionSaverTest {
    private fun at(offset: Long) = ReadingPosition("book", "v", offset)

    @Test fun closingDuringIdleWriteWaitsAndDoesNotDuplicateTheWrite() = runTest {
        val written = mutableListOf<Long>()
        val unblock = CompletableDeferred<Unit>()
        val saver = TextPositionSaver(this) {
            if (it.offset == 400L) unblock.await()
            written.add(it.offset)
        }
        saver.report(at(11))
        saver.flush()
        saver.report(at(400))
        advanceTimeBy(301)
        val close = launch { saver.flush() }
        runCurrent()
        assertFalse(close.isCompleted)
        unblock.complete(Unit)
        close.join()
        assertEquals(listOf(11L, 400L), written)
    }

    @Test fun newPositionDuringWriteIsNotMarkedSavedByTheOlderWrite() = runTest {
        val written = mutableListOf<Long>()
        val unblock = CompletableDeferred<Unit>()
        val saver = TextPositionSaver(this) {
            unblock.await()
            written.add(it.offset)
        }
        saver.report(at(11))
        saver.report(at(400))
        advanceTimeBy(301)
        saver.report(at(700))
        unblock.complete(Unit)
        saver.flush()
        advanceUntilIdle()
        assertEquals(listOf(400L, 700L), written)
    }

    @Test fun failedWriteCanBeRetriedAndResetDiscardsPendingTimer() = runTest {
        var attempts = 0
        val saver = TextPositionSaver(this) { ++attempts > 1 }
        saver.report(at(400))
        advanceUntilIdle()
        saver.flush()
        saver.flush()
        saver.report(at(700))
        saver.reset()
        advanceUntilIdle()
        assertEquals(2, attempts)
        assertNull(saver.latest)
    }
}
