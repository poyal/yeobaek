package com.poyal.yeobaek

import com.poyal.yeobaek.data.*
import com.poyal.yeobaek.drive.*
import com.poyal.yeobaek.image.CropRect
import java.io.ByteArrayInputStream
import java.io.InputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DriveTest {
    @get:Rule val temp = TemporaryFolder()
    private val root = DriveRoot("personal", "test@example.invalid", "selected", "만화")
    private val album = DriveItem("album", "1화", DIRECTORY, listOf(root.id))
    private val page = DriveItem("a", "01.jpg", "image/jpeg", listOf(album.id), size = "4",
        version = "1", capabilities = Capabilities(true))
    private val second = page.copy(id = "b", name = "02.jpg")
    private val folder = root.uri + "/album"
    private val entry = page.entry("$folder/a")
    private val data = byteArrayOf(1, 2, 3, 4)
    private val api = object : DriveApi {
        val items = listOf(DriveItem(root.id, root.name, DIRECTORY), album, page, second).associateBy { it.id }.toMutableMap()
        val reads = mutableListOf<String>()
        val offsets = mutableListOf<Long>()
        var listing: (String, String?) -> DrivePage = { parent, _ -> DrivePage(items.values.filter { parent in it.parents }) }
        var content: (Long) -> InputStream = { data.inputStream() }
        var requests = 0
        override fun item(id: String) = items.getValue(id.also(reads::add))
        override fun list(parent: String, page: String?, imagesOnly: Boolean): DrivePage {
            requests++
            return listing(parent, page)
        }
        override fun media(id: String, offset: Long): InputStream {
            offsets.add(offset)
            return content(offset)
        }
    }
    private var time = 0L
    private val tree = DriveTree(root, api) { time }
    @Volatile private var cellular = false
    private var limit = GIB
    private val downloads by lazy { DriveDownloads(temp.root, { cellular }, { limit }) }
    private suspend fun load(book: DocumentEntry = entry, permit: DownloadPermit = DownloadPermit(book.name)) =
        downloads.obtain(tree, book, permit) { true }

    @Test fun acceptsOnlySpecificFolderLinksAndThePersonalMarker() {
        val url = "https://drive.google.com/drive/"
        assertEquals(FolderLink("A_M-3", "key"), FolderLink.parse(url + "u/2/folders/A_M-3?usp=sharing&resourcekey=key"))
        assertEquals(root.id, FolderLink.parse(root.link).id)
        for (bad in listOf("https://drive.google.com.example/drive/folders/1", "http://drive.google.com/drive/folders/1",
            url + "my-drive", url + "folders/root", url + "folders/a%2Fb", url + "folders/a?resourcekey=a%0a")) {
            assertThrows(DriveError::class.java) { FolderLink.parse(bad) }
        }
        assertFalse(isDriveActivation("""{"kind":"yeobaek.private.drive","version":1,"installation":"${"0".repeat(64)}"}""".toByteArray()))
        assertFalse(isDriveActivation(ByteArray(1025)))
    }

    @Test fun rejectsOutsidePathsShortcutsMovedAndDeletedFilesBeforeReading() {
        for (bad in listOf(root.uri + "Other", root.uri + "/../a", root.uri + "/album/album", "drive://other/selected/a"))
            assertThrows(DriveError::class.java) { tree.resolve(bad) }
        assertTrue(api.reads.isEmpty())
        for (unsafe in listOf(album.copy(parents = listOf("other")), album.copy(trashed = true),
            album.copy(mimeType = "application/vnd.google-apps.shortcut"))) {
            api.items[album.id] = unsafe
            assertThrows(DriveError::class.java) { runBlocking { load() } }
            assertFalse(page.id in api.reads)
        }
        assertTrue(api.offsets.isEmpty())
    }

    @Test fun pagingColdAndWarmDoesNotFetchBooksOrDuplicateConcurrentRequests() = runBlocking {
        for (n in listOf(1000, 10000)) {
            tree.invalidate()
            api.requests = 0
            api.listing = { _, token ->
                val start = token?.toInt() ?: 0
                val rows = List(1000) { page.copy(id = "p${start + it}") }
                DrivePage(rows + listOf(rows.first(), page.copy(trashed = true), page.copy(parents = listOf("outside")),
                    second.copy(mimeType = "application/vnd.google-apps.shortcut")), (start + 1000).takeIf { it < n }?.toString())
            }
            val results = List(4) { async(Dispatchers.IO) { tree.children(folder) {} } }.awaitAll()
            assertEquals(n, results.first().size)
            assertSame(results.first(), tree.children(folder) {})
            assertEquals(n / 1000, api.requests)
            time += 301_000_000_000L
            assertEquals(n, tree.children(folder) {}.size)
            assertEquals(n / 500, api.requests)
            assertTrue(api.offsets.isEmpty())
        }
    }

    @Test fun incompleteOrCyclicListingIsNeverPublished() {
        api.listing = { _, _ -> DrivePage(listOf(page), incompleteSearch = true) }
        assertThrows(DriveError::class.java) { tree.children(folder) {} }
        api.listing = { _, _ -> DrivePage(listOf(page), "repeat") }
        assertThrows(DriveError::class.java) { tree.children(folder) {} }
        api.listing = { _, _ -> DrivePage(listOf(second)) }
        assertEquals(listOf("b"), tree.children(folder) {}.map { it.id })
    }

    @Test fun declineLeavesNoContentAndOneApprovalCoversTheWholeEpisode() = runBlocking {
        cellular = true
        val transfer = downloads
        val rejected = async { load() }
        withTimeout(3000) { transfer.question.filterNotNull().first() }.answer.complete(false)
        rejected.join()
        assertTrue(rejected.isCancelled)
        assertTrue(api.offsets.isEmpty())
        assertFalse(temp.root.walk().any { it.isFile })
        val pass = DownloadPermit("1화", true, 8)
        val accepted = async { load(permit = pass) }
        val question = withTimeout(3000) { transfer.question.filterNotNull().first() }
        assertEquals(8L, question.size)
        question.answer.complete(true)
        val saved = accepted.await()
        assertArrayEquals(data, saved.readBytes())
        withTimeout(3000) {
            load(second.entry("$folder/b"), pass)
            assertEquals(saved, load())
        }
        assertEquals(listOf(0L, 0L), api.offsets)
        assertNull(transfer.question.value)
    }

    @Test fun changingNetworkPausesThenResumesAtTheLastWrittenByte() = runBlocking {
        api.content = { offset ->
            if (offset == 0L) object : ByteArrayInputStream(data) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    cellular = true
                    Thread.sleep(180)
                    return super.read(b, off, 2)
                }
            } else data.inputStream(offset.toInt(), data.size - offset.toInt())
        }
        val transfer = downloads
        val result = async { load() }
        val question = withTimeout(3000) { transfer.question.filterNotNull().first() }
        assertEquals(2L, question.size)
        question.answer.complete(true)
        assertArrayEquals(data, result.await().readBytes())
        assertEquals(listOf(0L, 2L), api.offsets)
    }

    @Test fun cacheRechecksAccessAndVersionEvictsOldContentAndRecoversCorruption() = runBlocking {
        val file = load()
        file.writeBytes(data.reversedArray())
        assertArrayEquals(data, load().readBytes())
        assertEquals(2, api.offsets.size)
        api.items["a"] = page.copy(capabilities = Capabilities(false))
        assertTrue(runCatching { load() }.exceptionOrNull() is DriveError)
        api.items["a"] = page.copy(version = "2")
        limit = 5
        assertNotEquals(file, load())
        assertFalse(file.exists())
        assertEquals(4L, downloads.usage.value)
        downloads.clear()
        assertEquals(0L, downloads.usage.value)
    }

    @Test fun incompleteOrChangedDownloadIsDiscarded() = runBlocking {
        api.content = { byteArrayOf(0).inputStream() }
        assertTrue(runCatching { load() }.exceptionOrNull() is DriveError)
        api.content = { api.items["a"] = page.copy(version = "2"); data.inputStream() }
        assertTrue(runCatching { load() }.exceptionOrNull() is DriveError)
        assertFalse(temp.root.walk().any { it.isFile })
        assertNull(downloads.progress.value)
    }

    @Test fun backupsKeepDeviceDataAndExcludeEveryDriveTableAndSetting() {
        val remote = Book("cloud", driveKey(entry.uri), entry.uri, "private", "private", openedAt = 1)
        val local = Book("local", "device", "content://device", "local", "local", openedAt = 1)
        val snapshot = LibrarySnapshot(listOf(local, remote), listOf(ReadingPosition("local", "", 0), ReadingPosition("cloud", "", 1)),
            listOf(Bookmark("1", "cloud", "", 0, "", "", "")), listOf(PdfPosition("cloud", "")),
            listOf(PdfBookmark("2", "cloud", "", 0)), listOf(ImagePosition("cloud", "", entry.uri)),
            listOf(ImageBookmark("3", "cloud", "", entry.uri, 0, "")), listOf(EpubPosition("cloud", "", "")),
            listOf(EpubBookmark("4", "cloud", "", "", "", "")))
        val settings = ReaderSettings(folders = mapOf("cloud" to driveKey(folder)),
            overrides = listOf("book:cloud:IMAGE", "folder:${driveKey(folder)}:IMAGE", "common:IMAGE").associateWith { emptyMap() },
            crops = mapOf("cloud:0" to CropRect()))
        val before = ReadingBackup(library = snapshot, settings = settings, theme = AppTheme.SYSTEM)
        val after = before.deviceOnly()
        validateBackup(after)
        assertEquals(LibrarySnapshot(listOf(local), listOf(ReadingPosition("local", "", 0))), after.library)
        assertEquals(ReaderSettings(overrides = mapOf("common:IMAGE" to emptyMap())), after.settings)
        assertFalse(DriveOptions().visible(remote))
        assertTrue(DriveOptions(enabled = true, root = root).visible(remote))
        assertFalse(DriveOptions(enabled = true, root = root.copy(id = "elsewhere")).visible(remote))
    }
}
