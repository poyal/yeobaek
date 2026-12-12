package com.poyal.yeobaek

import com.poyal.yeobaek.data.*
import org.junit.Assert.*
import org.junit.Test

class ComicSeriesTest {
    private fun entry(name: String, directory: Boolean = false) =
        DocumentEntry(name, name, name, directory, null, null, "")

    @Test fun recognizesIndexedEpisodesSpecialsAndMatchingExtractedFolders() {
        val names = listOf("0001 푸른 종이 01권", "0002 푸른 종이 2.5-1화", "0003 푸른 종이 번외편 - 여행")
        val folders = names.map { entry(it, true) }
        val archives = names.map { entry("$it.zip") }
        for (listing in listOf(folders, archives, folders + archives)) {
            assertEquals("푸른 종이", comicSeriesTitle("푸른 종이", listing))
        }
        assertNull(comicSeriesTitle("푸른 종이", folders + entry("0004 다른 작품 1화.zip")))
        assertNull(comicSeriesTitle("푸른 종이", folders + entry("0004 푸른 종이 탐정 1화.zip")))
        assertNull(comicSeriesTitle("완료", listOf(entry("푸른 종이", true), entry("종이별", true))))
        assertEquals("푸른 종이의 여행", comicSeriesTitle("푸른 종이의 여행",
            listOf(entry("0001 푸른 종이의.zip"), entry("0002 푸른 종이의.zip"))))
    }

    @Test fun requiresACommonTitleAcrossUnreadBooksAsWell() {
        val titles = listOf(entry("푸른 종이 01권.cbz"), entry("푸른 종이 02권.zip"), entry("푸른 종이 특별편", true))
        assertEquals("푸른 종이", comicSeriesTitle("보관함", titles))
        assertNull(comicSeriesTitle("보관함", titles + entry("푸른 바다 01권.cbz")))
        assertNull(comicSeriesTitle("보관함", titles + entry("소설.epub")))
        assertEquals("1화", comicSeriesTitle("보관함", listOf(entry("1화.zip"), entry("1화", true))))
    }

    @Test fun mostRecentMatchingVolumeRepresentsOnlyItsOwnFolder() {
        fun book(id: String) = Book(id, id, id, "작품 $id", "보관함")
        val books = listOf(book("b"), book("c"), book("a"), book("d"))
        val group = ComicSeries("provider:one", "작품")
        val series = mapOf("a" to group, "b" to group, "d" to group.copy(parentKey = "provider:two"))
        val rows = recentBookItems(books, series)
        assertEquals(listOf("b", "c", "d"), rows.map { it.book.id })
        assertEquals(listOf(2, 1, 1), rows.map { it.count })
        assertEquals(listOf("b", "a"), rows.first().books.map { it.id })
        assertEquals(books.toSet(), rows.flatMap { it.books }.toSet())
        assertEquals("a", recentBookItems(books.drop(2), series).first().book.id)
    }
}
