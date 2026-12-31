package com.poyal.yeobaek.image

import com.poyal.yeobaek.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

class ImageReaderController(private val scope: CoroutineScope, private val dao: LibraryDao, private val activate: suspend (Book) -> Long = dao::activate, private val error: (String) -> Unit) {
    var opened: OpenImages? = null; private set
    val zoomReset = MutableStateFlow(0L)
    fun resetZoom() { zoomReset.value++ }
    val locator = MutableStateFlow(ImageLocator())
    val seek = MutableStateFlow<ImageSeek?>(null)
    val marks = MutableStateFlow<List<ImageBookmark>>(emptyList())
    private var revision = 0L
    private var sequence = 0L
    private val writer = Mutex()
    private var pending: ImageLocator? = null
    private var activation: Job? = null
    private var saveJob: Job? = null
    private var marksJob: Job? = null
    fun show(value: OpenImages) {
        opened = value; locator.value = value.initial; seek.value = null; marks.value = emptyList()
        revision = 0; sequence = 0; pending = null; activation = null
        saveJob?.cancel()
        marksJob?.cancel()
        marksJob = scope.launch {
            val pageNumbers by lazy { value.source.pages.value.withIndex().associate { it.value.key to it.index } }
            dao.imageBookmarks(value.book.id).collect { saved ->
                marks.value = if (value.book.format != "IMAGE_FOLDER") saved else saved.map { mark ->
                    // The folder version changes on unrelated additions and removals.
                    val page = pageNumbers[mark.pageKey]
                    if (page == null) mark else mark.copy(version = value.book.version, page = page)
                }.distinctBy { Triple(it.version, it.pageKey, it.segment) }
            }
        }
    }
    fun ready(token: String) {
        val doc = opened?.takeIf { it.token == token } ?: return
        if (revision != 0L || activation?.isActive == true) return
        activation = scope.launch {
            try {
                val next = activate(doc.book)
                if (opened !== doc) { dao.consumeRevision(next); return@launch }
                revision = next
                writePending(doc)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (opened === doc) error("이미지 독서 기록을 시작하지 못했습니다. 다시 열어 주세요.") }
        }
    }
    fun position(token: String, value: ImageLocator) {
        val doc = opened?.takeIf { it.token == token } ?: return
        val position = value.constrained(doc.source.pages.value)
        locator.value = position
        pending = position
        saveJob?.cancel()
        saveJob = scope.launch {
            delay(300)
            // Further scrolling may cancel a timer, never a database write.
            saveJob = null
            writePending(doc)
        }
    }
    suspend fun flush() {
        val doc = opened ?: return
        saveJob?.cancel()
        saveJob = null
        activation?.join()
        writePending(doc)
    }
    private suspend fun writePending(doc: OpenImages) = writer.withLock {
        if (opened !== doc || revision == 0L) return@withLock
        val p = pending ?: return@withLock
        try {
            HistoryTiming.measure("HistoryPosition") {
                dao.saveImage(ImagePosition(doc.book.id, doc.book.version, p.key, p.page, p.x, p.y, p.zoom,
                    p.completed, revision, ++sequence, p.segment, p.secondHalf))
            }
            if (pending === p) pending = null
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { if (opened === doc) error("이미지 읽기 위치를 저장하지 못했습니다.") }
    }
    suspend fun close() {
        val doc = opened ?: return
        flush()
        if (opened !== doc) return
        opened = null
        pending = null
        revision = 0
        saveJob?.cancel(); marksJob?.cancel(); doc.source.close()
    }
    fun move(value: ImageLocator) { opened?.let { seek.value = ImageSeek(value.constrained(it.source.pages.value)) } }
    fun toggleBookmark() {
        val doc = opened ?: return; val p = locator.value
        scope.launch {
            try {
                val existing = marks.value.firstOrNull { it.matches(doc.book.version, p) }
                if (existing != null) removeBookmark(doc.book, existing)
                else dao.addImageBookmark(ImageBookmark(UUID.randomUUID().toString(), doc.book.id, doc.book.version, p.key, p.page,
                    doc.source.pages.value[p.page].name, p.x, p.y, p.zoom, segment = p.segment))
            } catch (_: Exception) { error("책갈피를 저장하지 못했습니다.") }
        }
    }
    private suspend fun removeBookmark(book: Book, mark: ImageBookmark) {
        // A visible folder bookmark may represent the same image in several previous listings.
        if (book.format == "IMAGE_FOLDER" && mark.version == book.version) {
            dao.deleteFolderPageBookmarks(book.id, mark.pageKey, mark.segment)
        } else dao.deleteImageBookmark(mark.id)
    }
    fun deleteBookmark(mark: ImageBookmark) {
        val book = opened?.book?.takeIf { it.id == mark.bookId } ?: return
        scope.launch {
            try { removeBookmark(book, mark) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error("책갈피를 삭제하지 못했습니다.") }
        }
    }
    fun openBookmark(mark: ImageBookmark): Boolean {
        val doc = opened ?: return false
        if (mark.version != doc.book.version && (doc.book.format == "IMAGE_ARCHIVE" || doc.source.pages.value.none { it.key == mark.pageKey })) {
            error("변경 전 이미지의 책갈피입니다. 현재 파일에서 위치를 확인할 수 없습니다."); return false
        }
        move(ImageLocator(mark.page, mark.pageKey, mark.x, mark.y, mark.zoom, segment = mark.segment)); return true
    }
}

internal fun ImageBookmark.matches(currentVersion: String, locator: ImageLocator) =
    version == currentVersion && pageKey == locator.key && segment == locator.segment
