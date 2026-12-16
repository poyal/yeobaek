package com.poyal.yeobaek

import com.poyal.yeobaek.data.*
import org.junit.Assert.*
import org.junit.Test

class RecentHistoryTest {
    private val pair = listOf(book("2"), book("1"))
    private val parents = pair.associate { it.id to "root:folder" }
    private val index = mapOf("root:folder" to FolderSeries("작품", pair.associate { it.sourceKey to true }))

    private fun book(id: String) = Book(id, "source:$id", "content://test/$id", "권 $id.zip", "서재",
        openedAt = 1, format = "IMAGE_ARCHIVE")
    private fun entry(title: String, id: String) =
        DocumentEntry(id, "source:$id", title, false, null, null, "application/zip")

    @Test fun failedFirstParentDoesNotHideOtherVolumesOrSwallowCancellation() {
        val parent = entry("작품", "root")
        assertEquals(parent, pair.firstAvailableParent {
            if (it == pair.first()) throw java.io.FileNotFoundException()
            parent
        })
        assertNull(pair.firstAvailableParent { throw SecurityException() })
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            pair.firstAvailableParent { throw java.util.concurrent.CancellationException() }
        }
    }

    @Test fun newViewportTakesPriorityBeforePendingParentsAndSkipsDuplicates() {
        val parents = (1..8).associate { "book$it" to "folder$it" } + ("series:folder8" to "folder8")
        val checked = mutableSetOf<String>()
        val updated = mutableSetOf<String>()
        assertEquals("folder1", nextVisibleParent(parents.keys, parents, checked, updated))
        checked.add("folder1")
        val scrolled = setOf("book1", "book8", "series:folder8")
        assertEquals("folder8", nextVisibleParent(scrolled, parents, checked, updated))
        updated.add("folder8")
        assertNull(nextVisibleParent(scrolled, parents, checked, updated))
    }

    @Test fun parentIncludesUnreadAndSourceMembershipIsChecked() {
        val files = listOf(entry("작품 1권.zip", "1"), entry("작품 3권.zip", "3"))
        val single = classifySeries("작품", files, pair) { it }
        assertEquals("작품", single.title)
        assertEquals(mapOf("source:1" to true, "source:2" to false), single.sources)
        val mixed = classifySeries("작품", files + entry("다른 작품 4권.zip", "4"), pair) { it }
        assertNull(mixed.title)
        assertEquals(2, mixed.sources.size)
        val rows = RecentCatalog(pair, parents, mapOf("root:folder" to mixed)).rows
        assertEquals(pair, rows.map { it.book })
        assertTrue(rows.all { it.series == null })
    }

    @Test fun cachedSeriesDoesNotOverrideHistoryOrApplyToMovedBooks() {
        val reordered = pair.reversed().map { it.copy(openedAt = 1234L) }
        assertEquals(reordered, RecentCatalog(reordered, parents, index).rows.single().books)
        assertNull(RecentCatalog(pair.drop(1), parents, index).rows.single().series)
        assertTrue(RecentCatalog(emptyList(), parents, index).rows.isEmpty())
        val moved = parents + ("1" to "other:folder")
        assertTrue(RecentCatalog(pair, moved, index).rows.all { it.series == null })
        val changed = listOf(pair.first().copy(sourceKey = "another"), pair.last())
        assertNull(RecentCatalog(changed, parents, index).rows.first().series)
        assertTrue(RecentCatalog(pair.map { it.copy(format = "TXT") }, parents, index).rows.all { it.series == null })
    }

    @Test fun currentOrderAndProgressDetermineTheMatchingRepresentative() {
        val catalog = RecentCatalog(pair, parents, index)
        val progress = mapOf("1" to ReadingProgress.at(.8), "2" to ReadingProgress.at(1.0, true))
        assertEquals("2", catalog.filter("작품", "ALL", progress).single().book.id)
        assertEquals("1", catalog.filter("작품", "READING", progress).single().book.id)
        assertEquals("2", catalog.filter("", "COMPLETED", progress).single().book.id)
        assertTrue(catalog.filter("권 1", "COMPLETED", progress).isEmpty())
        assertSame(catalog.rows, catalog.filter("", "ALL", progress))
    }

    @Test fun largeMixedLibrariesKeepEveryBookExactlyOnce() {
        for ((folders, count) in listOf(1 to 10, 10 to 10, 100 to 10, 1000 to 10, 1 to 1000)) {
            val books = List(folders * count) { book(it.toString()) }
            val keys = books.associate { it.id to (it.id.toInt() / count).toString() }
            val cache = books.groupBy { keys.getValue(it.id) }.mapValues { (key, group) ->
                FolderSeries("작품 $key", group.associate { it.sourceKey to true })
            }
            val catalog = RecentCatalog(books, keys, cache)
            assertEquals(folders, catalog.rows.size)
            assertEquals(books, catalog.rows.flatMap { it.books })
            assertEquals(books.last(), catalog.filter("권 ${books.last().id}.zip", "ALL", emptyMap()).single().book)
        }
    }
}
