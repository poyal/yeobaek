package com.poyal.yeobaek

import android.os.SystemClock
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.poyal.yeobaek.data.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test

class RecentHistoryDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val folders = FolderSource(context.contentResolver)
    private fun entry(id: String, name: String, directory: Boolean) = DocumentEntry(id,
        "content://test/tree/root/document/$id", name, directory, null, null, "")

    @Test fun standaloneVolumesRequireTheExactParentInTheConnectedTree() {
        val parent = entry("opaque", "작품", true)
        val key = folders.key(parent.uri)
        val unrelated = entry("other", parent.name, true)
        val otherProvider = parent.copy(uri = "content://another/tree/root/document/opaque")
        val books = listOf("first", "second").map {
            val uri = "content://test/document/$it"
            Book(it, folders.key(uri), uri, "$it.zip", parent.name, format = "IMAGE_ARCHIVE")
        }
        assertEquals(parent, folders.seriesParent(key, books, listOf(parent, unrelated)))
        assertNull(folders.seriesParent(key, books, listOf(unrelated, otherProvider)))
        assertNull(folders.seriesParent(key, books, listOf(parent.copy(directory = false))))
        assertNull(folders.seriesParent(key, books, emptyList()))
    }

    @Test fun cacheSurvivesRestartAndNeverSuppliesHistoryOrRestoresDeletedRecords() = runBlocking {
        val dir = File(context.cacheDir, "series-test-${UUID.randomUUID()}").apply { mkdirs() }
        val storage = SeriesFile(dir)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val root = entry("opaque", "작품", true)
            val key = folders.key(root.uri)
            val entries = listOf(entry("first", "작품 1권.zip", false), entry("second", "작품 2권.zip", false))
            val books = MutableStateFlow(entries.map {
                Book(it.id, folders.key(it.uri), it.uri, it.name, root.name, openedAt = 10, format = "IMAGE_ARCHIVE")
            })
            val settings = MutableStateFlow(ReaderSettings(folders = books.value.associate { it.id to key }))
            val history = RecentHistory(scope, folders, storage, books, settings)
            history.rememberListing(root, entries)
            val job = scope.launch { history.observe(false, listOf(root)) }
            withTimeout(5000) { history.catalog.first { it.rows.singleOrNull()?.count == 2 } }
            withTimeout(5000) { while (storage.read()[key]?.title != "작품") delay(50) }
            job.cancelAndJoin()
            val restored = RecentHistory(scope, folders, SeriesFile(dir), books, settings)
            withTimeout(5000) { restored.catalog.first { it.rows.singleOrNull()?.count == 2 } }
            val refresh = scope.launch { restored.observe(false, listOf(root)) }
            restored.rememberListing(root, entries + entry("other", "다른 작품 3권.zip", false))
            withTimeout(5000) { restored.catalog.first { it.rows.size == 2 && it.rows.all { row -> row.series == null } } }
            books.value = books.value.drop(1)
            withTimeout(5000) { restored.catalog.first { it.rows.singleOrNull()?.book?.id == "second" } }
            refresh.cancelAndJoin()
            restored.clear()
            delay(500)
            assertTrue(storage.read().isEmpty())
            assertEquals(1, restored.catalog.value.books.size)
            storage.write(mapOf(key to FolderSeries("작품", emptyMap())))
            dir.listFiles()!!.single().writeText("{broken")
            assertTrue(storage.read().isEmpty())
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            dir.deleteRecursively()
        }
        Unit
    }

    /** Real file-backed Room commits. Exclude the reader's intentional 300ms idle delay. */
    @Test fun savesAndBookmarksAcrossFormatsWithAndWithoutCacheWrites() = runBlocking {
        val name = "history-test-${UUID.randomUUID()}"
        val db = Room.databaseBuilder(context, LibraryDatabase::class.java, name).build()
        val dir = File(context.cacheDir, name).apply { mkdirs() }
        val dao = db.library()
        try {
            val disk = SeriesFile(dir)
            val cache = (0 until 100).associate { folder ->
                "parent-$folder" to FolderSeries("제목 $folder", (0 until 10).associate { "source-$folder-$it" to true })
            }
            for (busy in listOf(false, true)) {
                val writes = if (!busy) null else launch(Dispatchers.IO) {
                    var count = 0
                    while (isActive) {
                        disk.write(cache + ("one" to FolderSeries("제목 ${count++}", emptyMap())))
                        delay(50)
                    }
                }
                try {
                    for (format in listOf("TXT", "PDF", "EPUB", "IMAGE_ARCHIVE", "IMAGE_FOLDER")) {
                        val id = "test-$format"
                        val book = Book(id, id, "content://test/$id", id, "", format = format, version = "v", length = 500, pageCount = 500)
                        val times = mutableMapOf<String, MutableList<Long>>()
                        suspend fun <T> timed(metric: String, block: suspend () -> T): T {
                            val start = SystemClock.elapsedRealtimeNanos()
                            val value = block()
                            val duration = SystemClock.elapsedRealtimeNanos() - start
                            times.getOrPut(metric) { mutableListOf() }.add(duration)
                            return value
                        }
                        repeat(30) { i ->
                            val session = timed("activate") { dao.activate(book) }
                            val page = i + 1
                            timed("position") {
                                when (format) {
                                    "TXT" -> dao.save(ReadingPosition(id, "v", page.toLong(), session = session, sequence = 1))
                                    "PDF" -> dao.savePdf(PdfPosition(id, "v", page, session = session, sequence = 1))
                                    "EPUB" -> dao.saveEpub(EpubPosition(id, "v", "{}", page / 100.0, session = session, sequence = 1))
                                    else -> dao.saveImage(ImagePosition(id, "v", "page$page", page, session = session, sequence = 1))
                                }
                            }
                            timed("add") {
                                when (format) {
                                    "TXT" -> dao.addBookmark(Bookmark(id, id, "v", page.toLong(), "", "", ""))
                                    "PDF" -> dao.addPdfBookmark(PdfBookmark(id, id, "v", page))
                                    "EPUB" -> dao.addEpubBookmark(EpubBookmark(id, id, "v", "key", "{}", "제목"))
                                    else -> dao.addImageBookmark(ImageBookmark(id, id, "v", "page$page", page, "page"))
                                }
                            }
                            timed("remove") {
                                when (format) {
                                    "TXT" -> dao.deleteBookmark(id)
                                    "PDF" -> dao.deletePdfBookmark(id)
                                    "EPUB" -> dao.deleteEpubBookmark(id)
                                    else -> dao.deleteImageBookmark(id)
                                }
                            }
                            val actual = when (format) {
                                "TXT" -> dao.position(id, "v")?.session
                                "PDF" -> dao.pdfPosition(id, "v")?.session
                                "EPUB" -> dao.epubPosition(id, "v")?.session
                                else -> dao.imagePosition(id, "v")?.session
                            }
                            assertEquals(session, actual)
                        }
                        for ((metric, samples) in times) {
                            val sorted = samples.sorted()
                            println("HISTORY_NS $format busy=$busy $metric n=${sorted.size} p50=${sorted[14]} p95=${sorted[28]} max=${sorted.last()}")
                        }
                    }
                    assertEquals(0, dao.snapshot().bookmarkCount)
                } finally { writes?.cancelAndJoin() }
            }
        } finally {
            db.close()
            context.deleteDatabase(name)
            dir.deleteRecursively()
        }
        Unit
    }
}
