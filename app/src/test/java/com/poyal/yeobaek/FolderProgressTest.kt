package com.poyal.yeobaek

import com.poyal.yeobaek.data.*
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class FolderProgressTest {
    private val folders = List(1000) { DocumentEntry("$it", "folder$it", "작품 $it", true, null, null, "") }
    private fun reading(count: Int, completed: Int = -1): FolderReading {
        val books = List(count) { Book("$it", "source$it", "", "", "") }
        return FolderReading.from(books, books.associate { it.id to ReadingProgress.at(.5, it.id == "$completed") },
            books.associate { it.id to "folder${it.id}" })
    }

    @Test fun countsOffscreenFoldersOnceAndReusesResultsAfterMembershipIndexEviction() = runBlocking {
        val calls = ConcurrentHashMap<String, Int>()
        val progress = FolderProgress({ it }) { folder, snapshot ->
            calls.merge(folder.uri, 1, Int::plus)
            if (snapshot.started["source${folder.id}"] == ReadingStatus.COMPLETED) 100 else 99
        }
        val before = progress.percent("folder0")
        // More than the 256 membership indexes held by FolderBooks.
        progress.load(folders, reading(400))
        assertEquals(400, calls.size)
        assertEquals(99, before.value)
        assertEquals(99, progress.percent("folder399").value)
        assertNull(progress.percent("folder400").value)
        assertFalse("folder400" in calls.keys)
        repeat(3) { progress.load(folders.asReversed(), reading(400)) }
        assertSame(before, progress.percent("folder0"))
        assertEquals(400, calls.values.sum())
        progress.load(folders, reading(400, completed = 2))
        assertEquals(100, progress.percent("folder2").value)
        assertEquals(401, calls.values.sum())
        progress.invalidate("folder399")
        progress.load(folders, reading(400, completed = 2))
        assertEquals(2, calls["folder399"])
        assertEquals(402, calls.values.sum())
    }

    @Test fun refreshKeepsPreviousPercentAndIgnoresAnOlderResult() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val progress = FolderProgress({ it }) { _, _ ->
            when (calls.incrementAndGet()) {
                1 -> 51
                2 -> { entered.complete(Unit); finish.await(); 99 }
                3 -> 25
                else -> null
            }
        }
        val badge = progress.percent("folder0")
        val list = folders.take(1)
        progress.load(list, reading(1))
        progress.clear(keepProgress = true)
        val older = launch { progress.load(list, reading(1)) }
        withTimeout(5000) { entered.await() }
        assertEquals(51, badge.value)
        progress.clear(keepProgress = true)
        progress.load(list, reading(1))
        finish.complete(Unit)
        older.join()
        assertEquals(25, badge.value)
        progress.invalidate("folder0")
        progress.load(list, reading(1))
        assertNull(badge.value)
    }

    @Test fun limitsConcurrencyAndRetriesOnlyTheFailedFolderOnReentry() = runBlocking {
        val calls = ConcurrentHashMap<String, Int>()
        val twoStarted = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val progress = FolderProgress({ it }) { folder, _ ->
            val count = calls.merge(folder.uri, 1, Int::plus)
            if (calls.size == 2) twoStarted.complete(Unit)
            resume.await()
            if (folder.id == "1" && count == 1) throw IOException()
            10
        }
        val job = launch { progress.load(folders, reading(10), firstVisible = "folder6") }
        withTimeout(5000) { twoStarted.await() }
        assertEquals(setOf("folder6", "folder7"), calls.keys)
        resume.complete(Unit)
        job.join()
        assertNull(progress.percent("folder1").value)
        assertEquals(10, progress.percent("folder9").value)
        progress.load(folders, reading(10))
        assertEquals(10, progress.percent("folder1").value)
        assertEquals(11, calls.values.sum())
    }

    @Test fun leavingAListingCancelsWorkAndClearingDropsTheLastPercent() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val progress = FolderProgress({ it }) { _, _ ->
            if (calls.incrementAndGet() <= 2) {
                started.complete(Unit)
                awaitCancellation()
            }
            33
        }
        val job = launch { progress.load(folders, reading(1000)) }
        withTimeout(5000) { started.await() }
        job.cancelAndJoin()
        assertTrue(calls.get() <= 2)
        calls.set(2)
        progress.load(folders, reading(1))
        assertEquals(33, progress.percent("folder0").value)
        progress.clear(keepProgress = false)
        assertNull(progress.percent("folder0").value)
    }
}
