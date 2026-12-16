package com.poyal.yeobaek.data

import android.util.AtomicFile
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString

/** Only the result for previously opened sources is retained, never a directory listing. */
@Serializable
internal data class FolderSeries(val title: String?, val sources: Map<String, Boolean>)

internal fun classifySeries(parent: String, entries: List<DocumentEntry>, volumes: List<Book>,
                            key: (String) -> String): FolderSeries {
    val title = comicSeriesTitle(parent, entries)
    val members = if (title == null) emptySet() else entries.mapTo(hashSetOf()) { key(it.uri) }
    return FolderSeries(title, volumes.associate { it.sourceKey to (it.sourceKey in members) })
}

internal fun Book.isVolume() = format == "IMAGE_FOLDER" || format == "IMAGE_ARCHIVE"

/** A standalone document grant cannot enumerate siblings. Reuse an exact match in the connected tree. */
internal fun FolderSource.seriesParent(parentKey: String, group: List<Book>, knownPath: List<DocumentEntry>): DocumentEntry? =
    group.firstAvailableParent { recordedParent(it.uri, parentKey) }
        ?: knownPath.lastOrNull { it.directory && key(it.uri) == parentKey }

internal fun List<Book>.firstAvailableParent(lookup: (Book) -> DocumentEntry?): DocumentEntry? =
    firstNotNullOfOrNull {
        try { lookup(it) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
    }

internal fun nextVisibleParent(rows: Set<String>, parents: Map<String, String>, checked: Set<String>,
                               updated: Set<String>): String? = rows.firstNotNullOfOrNull { row ->
    parents[row]?.takeUnless { it in checked || it in updated }
}

internal class RecentCatalog(val books: List<Book>, parents: Map<String, String>, index: Map<String, FolderSeries>) {
    private val series = buildMap<String, ComicSeries> {
        val volumes = books.filter { it.isVolume() }
        if (volumes.size < 2 || index.isEmpty()) return@buildMap
        val recovered = if (volumes.any { it.id !in parents }) index.sourceParents() else emptyMap()
        volumes.groupBy { parents[it.id] ?: recovered[it.sourceKey] }.forEach { (parent, group) ->
            if (parent == null || group.size < 2) return@forEach
            val result = index[parent] ?: return@forEach
            val item = ComicSeries(parent, result.title ?: return@forEach)
            for (book in group) if (result.sources[book.sourceKey] == true) put(book.id, item)
        }
    }
    val rows = recentBookItems(books, series)

    fun filter(query: String, filter: String, progress: Map<String, ReadingProgress>): List<RecentBookItem> {
        if (query.isEmpty() && filter == "ALL") return rows
        return recentBookItems(books.filter {
            (it.name.contains(query, ignoreCase = true) || series[it.id]?.title?.contains(query, ignoreCase = true) == true) &&
                (filter == "ALL" || progress[it.id]?.status?.name == filter)
        }, series)
    }
}

private fun Map<String, FolderSeries>.sourceParents() = buildMap {
    for ((parent, result) in this@sourceParents) for (source in result.sources.keys) put(source, parent)
}

/** AtomicFile needs external serialization, including during cache cleanup. */
internal class SeriesFile(directory: File) {
    private val file = AtomicFile(File(directory, "recent-series-v1.json"))
    private val lock = Mutex()
    private val limit = 8 * 1024 * 1024

    suspend fun read(): Map<String, FolderSeries> = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                file.openRead().use {
                    require(it.channel.size() <= limit)
                    Json.decodeFromString<Map<String, FolderSeries>>(it.bufferedReader().readText())
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { emptyMap() }
        }
    }

    suspend fun write(value: Map<String, FolderSeries>) = withContext(Dispatchers.IO) {
        lock.withLock {
            ensureActive()
            try {
                val bytes = Json.encodeToString(value).toByteArray()
                if (value.isEmpty() || bytes.size > limit) {
                    file.delete()
                    return@withLock
                }
                val out = file.startWrite()
                try {
                    out.write(bytes)
                    file.finishWrite(out)
                } catch (e: Exception) {
                    file.failWrite(out)
                    throw e
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* A cache failure must not affect reading or saving. */ }
        }
    }
}

/** No reader save path depends on this object. State changes are owned by the main dispatcher. */
internal class RecentHistory(
    private val scope: CoroutineScope, private val folders: FolderSource, private val disk: SeriesFile,
    private val books: Flow<List<Book>>, settings: Flow<ReaderSettings>,
) {
    private val parents = settings.map { it.folders }.distinctUntilChanged()
    private val index = MutableStateFlow<Map<String, FolderSeries>>(emptyMap())
    private val checked = mutableSetOf<String>()
    private val listing = MutableStateFlow<Pair<DocumentEntry, List<DocumentEntry>>?>(null)
    private val loaded = scope.async { index.value = disk.read() }
    val visibleKeys = MutableStateFlow<Set<String>>(emptySet())
    private var writer: Job? = null
    private var generation = 0L

    val catalog = combine(books, parents, index.onStart { loaded.await() }) { all, keys, saved -> RecentCatalog(all, keys, saved) }
        .flowOn(Dispatchers.Default).stateIn(scope, SharingStarted.Eagerly, RecentCatalog(emptyList(), emptyMap(), emptyMap()))

    fun rememberListing(parent: DocumentEntry, entries: List<DocumentEntry>) {
        checked.remove(folders.key(parent.uri))
        listing.value = parent to entries
    }

    fun background() {
        generation++
        checked.clear()
        listing.value = null
    }

    private fun publish(value: Map<String, FolderSeries>) {
        if (index.value == value) return
        index.value = value
        writer?.cancel()
        writer = scope.launch { delay(400); disk.write(value) }
    }

    suspend fun clear() {
        loaded.await()
        background()
        writer?.cancelAndJoin()
        index.value = emptyMap()
        disk.write(emptyMap())
    }

    /** Called only while a library surface is visible. Reuse the list obtained by browsing or Next. */
    suspend fun observe(recent: Boolean, knownPath: List<DocumentEntry>) {
        loaded.await()
        combine(books, parents, listing) { all, keys, hint -> Triple(all, keys, hint) }
            .collectLatest { (all, keys, hint) ->
                val request = ++generation
                val saved = index.value
                val hintKey = hint?.let { folders.key(it.first.uri) }
                val groups = withContext(Dispatchers.IO) {
                    val volumes = all.filter { it.isVolume() }
                    val recovered = if (volumes.any { it.id !in keys }) saved.sourceParents() else emptyMap()
                    val byParent = linkedMapOf<String, MutableList<Book>>()
                    for (book in volumes) {
                        ensureActive()
                        val key = keys[book.id] ?: recovered[book.sourceKey] ?: if (!recent || volumes.size < 2) null else try {
                            folders.parentPath(book.uri, knownPath) { ensureActive() }.lastOrNull()?.let { folders.key(it.uri) }
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { null }
                        if (key != null) byParent.getOrPut(key) { mutableListOf() }.add(book)
                    }
                    byParent.filterValues { it.size > 1 }
                }
                if (generation != request) return@collectLatest
                val current = saved.filterKeys { it in groups }.toMutableMap()
                val rowParents = mutableMapOf<String, String>()
                val pending = linkedSetOf<String>()
                checked.retainAll(current.keys)
                for ((key, group) in groups) {
                    val old = current[key]
                    if (old == null || old.sources.size != group.size || group.any { it.sourceKey !in old.sources }) {
                        checked.remove(key)
                        if (recent) pending.add(key)
                    }
                    if (recent && key !in checked) {
                        rowParents["series:$key"] = key
                        for (book in group) rowParents[book.id] = key
                    }
                }
                if (hintKey != null && hintKey in groups) pending.add(hintKey)
                if (saved.size != current.size) publish(current.toMap())
                // On a warm visit validate only visible parents. Scrolling costs O(visible rows).
                // On the first visit prioritize visible groups before filling the remaining gaps.
                val visible = if (recent) visibleKeys else flowOf(emptySet())
                visible.collect {
                    if (generation != request) return@collect
                    var viewport = emptySet<String>()
                    var checkingVisible = false
                    var batch = 0
                    val updated = mutableSetOf<String>()
                    fun commit() {
                        if (updated.isEmpty()) return
                        publish(current.toMap())
                        checked.addAll(updated)
                        updated.clear()
                    }
                    while (true) {
                        // A slow provider may have finished after the user scrolled elsewhere.
                        val rows = if (recent) visibleKeys.value else emptySet()
                        if (viewport != rows) { viewport = rows; checkingVisible = true; batch = 0 }
                        val priority = if (checkingVisible) nextVisibleParent(rows, rowParents, checked, updated) else null
                        if (priority == null && checkingVisible) {
                            commit()
                            checkingVisible = false
                        }
                        val key = priority ?: pending.firstOrNull() ?: break
                        pending.remove(key)
                        if (key in checked) continue
                        val result = resolve(key, groups.getValue(key), knownPath, hint?.takeIf { hintKey == key })
                        currentCoroutineContext().ensureActive()
                        if (generation != request) return@collect
                        val old = current[key]
                        if (result == null) current.remove(key) else current[key] = result
                        if (old == result) checked.add(key) else {
                            updated.add(key)
                            if (++batch == 1 || batch % 16 == 0) commit()
                        }
                    }
                    if (generation == request) commit()
                }
            }
    }

    private suspend fun resolve(key: String, group: List<Book>, knownPath: List<DocumentEntry>,
                                hint: Pair<DocumentEntry, List<DocumentEntry>>?) =
        withContext(Dispatchers.IO) {
            try {
                val (parent, entries) = hint ?: run {
                    val parent = folders.seriesParent(key, group, knownPath)
                        ?: return@withContext null
                    parent to folders.children(parent.uri, parent.id) { ensureActive() }
                }
                classifySeries(parent.name, entries, group, folders::key)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        }
}
