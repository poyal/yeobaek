package com.poyal.yeobaek.data

import kotlin.math.roundToInt

/** Source keys are stable across grants. Parent keys are only a hint for skipping unopened folders. */
@ConsistentCopyVisibility
internal data class FolderReading private constructor(
    val byParent: Map<String, Map<String, ReadingStatus>>,
    val started: Map<String, ReadingStatus>,
) {
    val parents get() = byParent.keys

    companion object {
        val Empty = FolderReading(emptyMap(), emptyMap())

        fun from(books: List<Book>, progress: Map<String, ReadingProgress>, parents: Map<String, String>): FolderReading {
            val candidates = hashMapOf<String, MutableMap<String, ReadingStatus>>()
            val started = hashMapOf<String, ReadingStatus>()
            for (book in books) {
                if (book.format == "IMAGE_SINGLE") continue
                val position = progress[book.id] ?: continue
                if (position.status != ReadingStatus.COMPLETED && (position.fraction ?: 0.0) <= 0.0) continue
                started[book.sourceKey] = position.status
                parents[book.id]?.let { parent ->
                    candidates.getOrPut(parent) { hashMapOf() }[book.sourceKey] = position.status
                }
            }
            return FolderReading(candidates, started)
        }
    }
}

data class FolderBookPosition(val number: Int, val total: Int)

/** Use exactly the membership rule used by the next-book button. Loose images are pages. */
internal fun DocumentEntry.isReadingBook(containsImages: (DocumentEntry) -> Boolean) =
    if (directory) containsImages(this) else epub || txt || pdf || archive

internal class FolderBookIndex private constructor(private val sources: List<String>) {
    val size get() = sources.size

    fun position(source: String): FolderBookPosition? {
        val index = sources.indexOf(source)
        return if (index < 0) null else FolderBookPosition(index + 1, size)
    }

    fun percent(started: Map<String, ReadingStatus>): Int? {
        var count = 0
        var completed = 0
        for (source in sources) {
            when (started[source]) {
                ReadingStatus.COMPLETED -> { count++; completed++ }
                ReadingStatus.READING -> count++
                else -> Unit
            }
        }
        if (count == 0) return null
        if (completed == size) return 100
        return (100.0 * count / size).roundToInt().coerceIn(1, 99)
    }

    companion object {
        fun from(entries: List<DocumentEntry>, key: (String) -> String, containsImages: (DocumentEntry) -> Boolean) =
            FolderBookIndex(buildList {
                for (entry in entries) if (entry.isReadingBook(containsImages)) add(key(entry.uri))
            })
    }
}
