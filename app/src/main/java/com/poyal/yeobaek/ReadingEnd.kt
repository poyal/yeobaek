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
) {
    val canOpen get() = next != null && error == null && !opening

    /** A tap during a refresh applies only to the file the reader saw. */
    fun confirmsQueuedOpen(result: ReadingEnd): Boolean =
        loading && opening && token == result.token && next != null && result.next != null &&
            result.canOpen && !result.loading && next.id == result.next.id && next.uri == result.next.uri
}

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
