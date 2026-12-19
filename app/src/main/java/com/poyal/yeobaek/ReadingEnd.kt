package com.poyal.yeobaek

import com.poyal.yeobaek.data.DocumentEntry
import com.poyal.yeobaek.data.FolderBookPosition
import com.poyal.yeobaek.data.isReadingBook

data class ReadingEnd(
    val token: String,
    val loading: Boolean = true,
    val opening: Boolean = false,
    val next: DocumentEntry? = null,
    val path: List<DocumentEntry> = emptyList(),
    val entries: List<DocumentEntry> = emptyList(),
    val error: String? = null,
    val folderPosition: FolderBookPosition? = null,
)

/** Use the folder's existing sort order, without wrapping or replaying images in the same book. */
internal fun nextReadingEntry(
    entries: List<DocumentEntry>, currentId: String, containsImages: (DocumentEntry) -> Boolean,
): DocumentEntry? {
    val current = entries.indexOfFirst { it.id == currentId }
    if (current < 0) return null
    return entries.asSequence().drop(current + 1).firstOrNull {
        it.isReadingBook(containsImages)
    }
}
