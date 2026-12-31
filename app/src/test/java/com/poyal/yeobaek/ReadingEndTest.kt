package com.poyal.yeobaek

import com.poyal.yeobaek.data.DocumentEntry
import com.poyal.yeobaek.data.naturalCompare
import org.junit.Assert.*
import org.junit.Test
import java.text.Collator
import java.util.Locale

class ReadingEndTest {
    private fun file(name: String, id: String = name, folder: Boolean = false) =
        DocumentEntry(id, "content://test/$id", name, folder, null, null, if (folder) "vnd.android.document/directory" else "")

    @Test fun nextUsesNaturalFolderOrderAcrossFormatsAndSkipsUnsupportedFiles() {
        val entries = listOf(file("10.cbz"), file("2.pdf"), file("1.txt"), file("1.png"), file("1.exe"))
            .sortedWith { a, b -> naturalCompare(a.name, b.name, Collator.getInstance(Locale.KOREAN)) }
        assertEquals("2.pdf", nextReadingEntry(entries, "1.txt") { false }?.name)
        assertEquals("10.cbz", nextReadingEntry(entries, "2.pdf") { false }?.name)
    }
    @Test fun noWrappingOrGuessingWhenCurrentEntryIsMissing() {
        val entries = listOf(file("1.txt"), file("2.txt"))
        assertNull(nextReadingEntry(entries, "2.txt") { false })
        assertNull(nextReadingEntry(entries, "removed.txt") { false })
    }
    @Test fun identityIsTheDocumentIdEvenWhenNamesAreEqual() {
        val entries = listOf(file("same.txt", "first"), file("same.txt", "second"))
        assertEquals("second", nextReadingEntry(entries, "first") { false }?.id)
    }
    @Test fun aQueuedTapOnlyOpensTheDisplayedFileInTheSameReader() {
        val file = file("2.zip")
        val refresh = ReadingEnd("reader", next = file)
        val queued = refresh.copy(opening = true)
        val result = ReadingEnd("reader", loading = false, next = file)
        assertTrue(refresh.canOpen)
        assertFalse(queued.canOpen)
        assertTrue(queued.confirmsQueuedOpen(result))
        assertFalse(refresh.confirmsQueuedOpen(result))
        assertFalse(queued.confirmsQueuedOpen(result.copy(token = "other")))
        assertFalse(queued.confirmsQueuedOpen(result.copy(next = null)))
        assertFalse(queued.confirmsQueuedOpen(result.copy(next = file.copy(id = "another"))))
        assertFalse(queued.confirmsQueuedOpen(result.copy(next = file.copy(uri = "content://another/2.zip"))))
        assertFalse(queued.confirmsQueuedOpen(result.copy(error = "unavailable")))
    }
    @Test fun imageFoldersAreBooksButEmptyFoldersAndLooseImagePagesAreNotNextBooks() {
        val entries = listOf(file("Volume 1", folder = true), file("Empty", folder = true),
            file("Volume 2", folder = true), file("1.png"), file("Volume 3.cbz"))
        assertEquals("Volume 2", nextReadingEntry(entries, "Volume 1") { it.name == "Volume 2" }?.name)
        assertEquals("Volume 3.cbz", nextReadingEntry(entries, "Volume 2") { false }?.name)
    }
}
