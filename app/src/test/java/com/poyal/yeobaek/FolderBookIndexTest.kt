package com.poyal.yeobaek

import com.poyal.yeobaek.data.*
import org.junit.Assert.*
import org.junit.Test

class FolderBookIndexTest {
    private fun entry(name: String, id: String = name, directory: Boolean = false, size: Long = 0) =
        DocumentEntry(id, "provider:$id", name, directory, size, size, "")

    private val hundred = (1..100).map { entry("$it.cbz") }
    private fun index(entries: List<DocumentEntry>) = FolderBookIndex.from(entries, { it }) { false }

    @Test fun startedVolumesCountOnceRegardlessOfOrderAndOnlyCompletionReaches100() {
        val books = index(hundred)
        val progress = hundred.take(50).associate { it.uri to ReadingStatus.COMPLETED }.toMutableMap()
        progress[hundred[79].uri] = ReadingStatus.READING
        assertEquals(51, books.percent(progress))
        progress.remove(hundred[79].uri)
        assertEquals(50, books.percent(progress))
        hundred.forEach { progress[it.uri] = ReadingStatus.COMPLETED }
        assertEquals(100, books.percent(progress))
        progress[hundred.last().uri] = ReadingStatus.READING
        assertEquals(99, books.percent(progress))
        assertEquals(100, index(hundred.dropLast(1)).percent(progress))
        assertEquals(50, index(listOf(hundred.first(), entry("new.pdf"))).percent(progress))
        assertNull(index(emptyList()).percent(progress))
        assertNull(books.percent(emptyMap()))
    }

    @Test fun onlyPositivePositionsOrCompletionTriggerFolderLookups() {
        val books = (1..5).map { Book("id$it", "source$it", "", "", "", format = if (it == 5) "IMAGE_SINGLE" else "TXT") }
        val progress = mapOf("id1" to ReadingProgress.Unknown, "id2" to ReadingProgress.Unread,
            "id3" to ReadingProgress.at(.01), "id4" to ReadingProgress.at(0.0, true), "id5" to ReadingProgress.at(.5))
        val snapshot = FolderReading.from(books, progress, books.associate { it.id to "parent${it.id}" })
        assertEquals(setOf("parentid3", "parentid4"), snapshot.parents)
        assertEquals(mapOf("source3" to ReadingStatus.READING, "source4" to ReadingStatus.COMPLETED), snapshot.started)
    }

    @Test fun orderMatchesNextBookAndCountsOnlyOneLevelOfImageFolders() {
        val items = listOf(entry("10.cbz", size = 9), entry("2.pdf", size = 2), entry("1.txt", size = 3),
            entry("12.epub", size = 4), entry("cover.jpg"), entry("skip.exe"),
            entry("1", directory = true), entry("empty", directory = true), entry("2", directory = true))
        fun images(item: DocumentEntry) = item.id in setOf("1", "2")
        for (sort in FolderSort.entries) {
            val ordered = sortEntries(items, sort)
            val index = FolderBookIndex.from(ordered, { it }, ::images)
            var current = ordered.first { it.directory && images(it) }
            for (i in 1..6) {
                assertEquals(FolderBookPosition(i, 6), index.position(current.uri))
                val next = nextReadingEntry(ordered, current.id, ::images)
                if (i == 6) assertNull(next) else current = requireNotNull(next)
            }
            assertNull(index.position("provider:missing"))
            assertNull(index.position("provider:cover.jpg"))
        }
    }

    @Test fun largeFoldersUseSourceIdentityAndClampOnlyAtTheEnds() {
        val entries = (1..10_000).map { entry("same.zip", it.toString()) }
        val index = index(entries)
        assertEquals(1, index.percent(mapOf(entries.last().uri to ReadingStatus.READING)))
        assertEquals(99, index.percent(entries.dropLast(1).associate { it.uri to ReadingStatus.COMPLETED }))
        assertEquals(FolderBookPosition(10_000, 10_000), index.position("provider:10000"))
    }
}
