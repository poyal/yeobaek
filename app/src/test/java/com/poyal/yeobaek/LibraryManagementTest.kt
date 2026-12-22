package com.poyal.yeobaek

import com.poyal.yeobaek.data.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class LibraryManagementTest {
    private val item = DocumentEntry("13", "u", "13.cbz", false, 42, null, "application/zip")
    private val book = Book("b", "s", "u", "13.cbz", "series", format = "IMAGE_ARCHIVE")

    @Test fun defaultDistanceIncludesBoundaryButRequiresLastContent() {
        val limit = ReaderSettings().completionPx
        assertEquals(100, limit)
        for (px in listOf(0f, 99f, 100f, -5f)) assertTrue(withinReadingEnd(px, limit, true))
        for (px in listOf(100.1f, 101f, Float.NaN)) assertFalse(withinReadingEnd(px, limit, true))
        assertFalse(withinReadingEnd(1f, 0, true))
        assertTrue(withinReadingEnd(0f, 0, true))
        assertFalse(withinReadingEnd(2f, 1000, false))
    }

    @Test fun foldOnlyCompletedBooksAndImageVolumes() {
        val done = ReadingProgress.at(.97, true)
        assertTrue(canFoldEpisode(item, book, done, false))
        assertFalse(canFoldEpisode(item, book, ReadingProgress.at(1.0), false))
        val folder = item.copy(directory = true)
        val volume = book.copy(format = "IMAGE_FOLDER")
        assertTrue(canFoldEpisode(folder, volume, done, false))
        assertFalse(canFoldEpisode(folder, volume, done, true))
        assertFalse(canFoldEpisode(item.copy(name = "1.jpg", mime = "image/jpeg"), volume, done, false))
    }

    @Test fun oldSettingsAreFallbackAndExplicitChoicesSurviveBackup() {
        val legacy = Json.decodeFromString<ReaderSettings>("""{"sort":"SIZE"}""")
        val local = legacy.copy(folderSorts = mapOf("a" to FolderSort.NAME), foldCompleted = mapOf("b" to false),
            completionPx = 0, explicitFields = setOf("completionPx"))
        val other = ReaderSettings(folderSorts = mapOf("a" to FolderSort.MODIFIED, "b" to FolderSort.MODIFIED),
            foldCompleted = mapOf("b" to true))
        val merged = local.mergeDisplaySettings(other)
        assertEquals(FolderSort.NAME, merged.sortFor("a"))
        assertEquals(FolderSort.MODIFIED, merged.sortFor("b"))
        assertEquals(FolderSort.SIZE, merged.sortFor("c"))
        assertEquals(false, merged.foldCompleted["b"])
        assertEquals(0, merged.completionPx)
    }

    @Test fun conflictsKeepExtensionsAndDirectoriesIntact() {
        assertEquals("13 (2).cbz", alternateName(item, setOf("13.cbz", "13 (1).CBZ")))
        assertEquals("13.cbz (1)", alternateName(item.copy(directory = true), emptySet()))
        listOf("", " ", "..", ".", "../a", "a\\b", "a\n").forEach { name ->
            assertThrows(LibraryProblem::class.java) { checkLibraryName(name) }
        }
    }

    @Test fun trashInventoryIgnoresOrderAndChangedIdsButDetectsNewOrModifiedDescendants() {
        val first = mapOf(listOf("Books") to item.copy(directory = true), listOf("Books","13.cbz") to item)
        val moved = first.entries.reversed().associate { it.key to it.value.copy(id = "new", uri = "other") }
        assertEquals(inventoryDigest(first), inventoryDigest(moved))
        assertNotEquals(inventoryDigest(first), inventoryDigest(moved + (listOf("Books","14.txt") to item)))
        assertNotEquals(inventoryDigest(first), inventoryDigest(moved + (listOf("Books","13.cbz") to item.copy(size = 0L))))
        assertNotEquals(inventoryDigest(first), inventoryDigest(moved.filterKeys { it.size == 1 }))
    }

    @Test fun trashAndFavoritesSurviveRoundTripWithoutLosingUris() {
        val path = LibraryPath(listOf(item.copy(directory = true)))
        val trash = TrashItem(item, path, path.path.first(), item, 42, hiddenBooks = setOf("b"))
        val storage = LibraryFolders(listOf(LibraryRoot("u", "책")), listOf(path), listOf(trash))
        assertEquals(storage, Json.decodeFromString<LibraryFolders>(Json.encodeToString(storage)))
    }
}
