package com.poyal.yeobaek

import com.poyal.yeobaek.data.*
import com.poyal.yeobaek.image.CropRect
import org.junit.Assert.*
import org.junit.Test

class ReadingBackupPolicyTest {
    private val settings = ReaderSettings(
        overrides = mapOf("book:a:IMAGE" to mapOf("mode" to "PAGED"), "common:IMAGE" to emptyMap()),
        folders = mapOf("a" to "folder", "ab" to "folder"),
        crops = mapOf("a:0" to CropRect(), "a:1" to CropRect(), "ab:0" to CropRect()),
    )

    @Test fun forgetOmitsMetadataAndSettingsButPreservesLegacyBooksWithPositions() {
        val books = listOf("a", "ab", "c").map { Book(it, it, it, it, "folder", openedAt = if (it == "c") 1L else 0L) }
        val library = LibrarySnapshot(books, listOf(ReadingPosition("ab", "v1", 7)))
        val exported = ReadingBackup(library = library, settings = settings, theme = AppTheme.SYSTEM).withoutForgottenBooks()
        assertEquals(books.drop(1), exported.library.books)
        assertEquals(library.positions, exported.library.positions)
        assertEquals(setOf("ab"), exported.settings.folders.keys)
        assertEquals(setOf("ab:0"), exported.settings.crops.keys)
        assertEquals(setOf("common:IMAGE"), exported.settings.overrides.keys)
        assertEquals(3, settings.crops.size)
    }

    @Test fun onlyResettingAnImageBookClearsItsOwnPageCrops() {
        assertEquals(settings.crops, settings.resetScope("common:IMAGE").crops)
        assertEquals(settings.crops, settings.resetScope("book:a:TXT").crops)
        val reset = settings.resetScope("book:a:IMAGE")
        assertEquals(setOf("ab:0"), reset.crops.keys)
        assertEquals(setOf("common:IMAGE"), reset.overrides.keys)
    }

    @Test fun mergeRespectsEachLocalValueIncludingExplicitDefaults() {
        val incoming = ReaderSettings(screen = ScreenSettings(.6f, "LANDSCAPE", true), sort = FolderSort.SIZE)
        val local = ReaderSettings(screen = ScreenSettings(awake = true))
        assertEquals(incoming.screen, local.mergeDisplaySettings(incoming.copy(screen = incoming.screen.copy(awake = false))).screen)
        val defaults = ReaderSettings(explicitFields = setOf("brightness", "awake", "sort"))
        val merged = defaults.mergeDisplaySettings(incoming)
        assertEquals(ScreenSettings(rotation = "LANDSCAPE"), merged.screen)
        assertEquals(FolderSort.NAME, merged.sort)
        assertEquals(merged, merged.mergeDisplaySettings(incoming))
    }
}
