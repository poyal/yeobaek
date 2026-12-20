package com.poyal.yeobaek.data

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Derived metadata only. A full folder listing never outlives the caller here. */
internal class FolderBooks(private val folders: FolderSource) {
    val progress = FolderProgress(folders::key, ::percent)
    private val slots = Semaphore(2)
    private val indexes = LinkedHashMap<String, FolderBookIndex>(16, .75f, true)
    private val images = LinkedHashMap<String, Boolean>(16, .75f, true)
    private var members = 0
    @Volatile private var generation = 0L

    @Synchronized fun clear(keepProgress: Boolean = false) {
        generation++
        progress.clear(keepProgress)
        indexes.clear()
        images.clear()
        members = 0
    }

    @Synchronized private fun store(uri: String, index: FolderBookIndex?, request: Long) {
        if (request != generation) return
        members -= indexes.remove(uri)?.size ?: 0
        if (index == null) return
        indexes[uri] = index
        members += index.size
        while (indexes.size > 256 || members > 40_000) {
            members -= indexes.remove(indexes.keys.first())!!.size
        }
    }

    @Synchronized private fun imageHint(uri: String, contains: Boolean, request: Long) {
        if (request != generation) return
        images[uri] = contains
        if (images.size > 20_000) images.remove(images.keys.first())
    }

    /** Browsing already read these entries. Avoid a second query when returning to the parent. */
    fun visited(folder: DocumentEntry, entries: List<DocumentEntry>) {
        val request = generation
        imageHint(folder.uri, entries.any { !it.directory && it.image }, request)
        val index = if (entries.none { it.directory }) FolderBookIndex.from(entries, folders::key) { false } else null
        store(folder.uri, index, request)
        progress.invalidate(folder.uri)
    }

    fun containsImages(folder: DocumentEntry, check: () -> Unit): Boolean {
        check()
        val request = generation
        synchronized(this) { images[folder.uri] }?.let { return it }
        val contains = folders.hasImages(folder, check)
        check()
        imageHint(folder.uri, contains, request)
        return contains
    }

    /** entries are already in the next-book order when called by the viewer. */
    private fun build(folder: DocumentEntry, entries: List<DocumentEntry>, request: Long, check: () -> Unit): FolderBookIndex {
        val index = FolderBookIndex.from(entries, folders::key) { containsImages(it, check) }
        check()
        store(folder.uri, index, request)
        return index
    }

    private suspend fun percent(folder: DocumentEntry, reading: FolderReading): Int? = slots.withPermit {
        withContext(Dispatchers.IO) {
            val cached = synchronized(this@FolderBooks) { indexes[folder.uri] }
            val index = cached ?: run {
                val request = generation
                val entries = folders.children(folder.uri, folder.id) { ensureActive() }
                build(folder, entries, request) { ensureActive() }
            }
            index.percent(reading.started)
        }
    }

    suspend fun position(folder: DocumentEntry, entries: List<DocumentEntry>, source: String): FolderBookPosition? =
        slots.withPermit {
            withContext(Dispatchers.IO) {
                val index = build(folder, entries, generation) { ensureActive() }
                progress.invalidate(folder.uri)
                index.position(source)
            }
        }
}
