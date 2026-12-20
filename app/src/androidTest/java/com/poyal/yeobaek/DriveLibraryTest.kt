package com.poyal.yeobaek

import androidx.activity.ComponentActivity
import android.graphics.Bitmap
import android.graphics.pdf.PdfDocument
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.poyal.yeobaek.data.AppTheme
import com.poyal.yeobaek.data.Book
import com.poyal.yeobaek.data.LibrarySnapshot
import com.poyal.yeobaek.data.ReadingPosition
import com.poyal.yeobaek.drive.*
import com.poyal.yeobaek.ui.YeobaekApp
import com.poyal.yeobaek.ui.YeobaekTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Synthetic files only. No Google authentication, network storage or real account. */
class DriveLibraryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val root = DriveRoot("test", "drive@example.invalid", "selected", "서재")
    private val bytes = "첫 번째 이야기\n".repeat(200).toByteArray()
    private val api = object : DriveApi {
        var downloads = 0
        val directory = DriveItem(root.id, root.name, DIRECTORY)
        val book = DriveItem("novel", "sample.txt", "text/plain", listOf(root.id), size = bytes.size.toString(),
            version = "1", capabilities = Capabilities(true))
        override fun item(id: String) = if (id == root.id) directory else book
        override fun list(parent: String, page: String?, imagesOnly: Boolean) = DrivePage(listOf(book))
        override fun media(id: String, offset: Long) = bytes.inputStream().also { downloads++ }
    }

    private fun model(source: DriveApi) = compose.runOnUiThread {
            val app = compose.activity.application
            ViewModelProvider.create(compose.activity, viewModelFactory {
                initializer { AppViewModel(app) { source } }
            })[AppViewModel::class]
    }

    @Test fun privateMenuChoiceAndHomeOnlyShowAfterExplicitConfirmation() {
        val vm = model(api)
        compose.waitUntil(20000) { vm.drive.ready.isCompleted }
        check(!vm.drive.options.value.enabled) { "Run in an unused test profile" }
        compose.setContent { YeobaekTheme(AppTheme.LIGHT) { YeobaekApp(vm) } }
        compose.runOnIdle { vm.screen("general_settings") }
        compose.onNodeWithTag("drive_settings").assertDoesNotExist()
        compose.runOnIdle { vm.drive.activate.value = true }
        compose.onNodeWithTag("drive_enable").performClick()
        compose.waitUntil(10000) { vm.drive.options.value.enabled }
        compose.onNodeWithTag("drive_link").performScrollTo().performTextInput("https://drive.google.com/drive/my-drive")
        compose.onNodeWithTag("drive_connect").performScrollTo().performClick()
        compose.waitUntil(10000) { "붙여" in vm.drive.status.value }
        assertNull(vm.drive.options.value.root)
        compose.onNodeWithTag("drive_always").performScrollTo().performClick()
        compose.waitUntil(10000) { !vm.drive.options.value.wifi }
        compose.runOnIdle { vm.drive.preview.value = root }
        compose.onNodeWithTag("drive_confirm").performClick()
        compose.waitUntil(15000) { vm.ui.value.entries.size == 1 && !vm.drive.busy.value }
        compose.runOnIdle { vm.screen("folder") }
        assertEquals(0, api.downloads)
        compose.onNodeWithTag("storage_device").performClick()
        compose.waitUntil(10000) { !vm.drive.options.value.selected }
        compose.onNodeWithTag("storage_drive").performClick()
        compose.waitUntil(10000) { vm.ui.value.entries.size == 1 }
        val answer = CompletableDeferred<Boolean>()
        compose.runOnIdle { vm.drive.downloads.question.value = DownloadQuestion("1화", 5000, answer) }
        compose.onNodeWithTag("drive_allow_cancel").performClick()
        assertTrue(answer.isCompleted)
        compose.runOnIdle {
            vm.drive.downloads.question.value = null
            vm.enter(vm.ui.value.entries.single())
        }
        compose.waitUntil(20000) { vm.ui.value.reader != null || vm.ui.value.error != null }
        assertNull(vm.ui.value.error)
        compose.onNodeWithTag("reader_txt").assertExists()
        assertEquals(1, api.downloads)
        compose.runOnIdle { vm.closeReader() }
        compose.waitUntil(10000) { !vm.ui.value.hasReader }
        compose.runOnIdle { vm.screen("general_settings") }
        compose.onNodeWithTag("drive_disable").performScrollTo().performClick()
        compose.onNodeWithTag("drive_remove_confirm").performClick()
        compose.waitUntil(20000) { !vm.drive.busy.value && !vm.drive.options.value.enabled }
        compose.onNodeWithTag("drive_settings").assertDoesNotExist()
        assertFalse(vm.drive.directory.exists())
        assertTrue(vm.books.value.none { it.uri.startsWith(PREFIX) })
    }

    @Test fun folderPercentIsReadyOffscreenAndVisibleWhileDraggingInBothDirections() {
        val series = List(80) { DriveItem("s$it", "Series$it", DIRECTORY, listOf(root.id)) }
        val requests = ConcurrentHashMap<String, Int>()
        val vm = model(object : DriveApi {
            override fun item(id: String) = if (id == root.id) api.directory else series.first { it.id == id }
            override fun list(parent: String, page: String?, imagesOnly: Boolean): DrivePage {
                if (parent == root.id) return DrivePage(series)
                val visit = requests.merge(parent, 1, Int::plus)
                return DrivePage(List(if (visit == 1) 2 else 3) {
                    DriveItem("${parent}_$it", "$it.txt", "text/plain", listOf(parent))
                })
            }
            override fun media(id: String, offset: Long) = error("Listing must not download books")
        })
        compose.waitUntil(10000) { vm.drive.ready.isCompleted }
        check(!vm.drive.options.value.enabled)
        val app = compose.activity.application as YeobaekApplication
        val dao = app.database.library()
        val books = series.take(70).map {
            val uri = "${root.uri}/${it.id}/${it.id}_0"
            Book("list-${it.id}", driveKey(uri), uri, "0.txt", it.name, length = 10, openedAt = 1)
        }
        val parents = books.associate { it.id to driveKey(it.uri.substringBeforeLast('/')) }
        runBlocking {
            dao.importMissing(LibrarySnapshot(books, books.map { ReadingPosition(it.id, it.version, 1) }))
            vm.settingsStore.update { it.copy(folders = it.folders + parents) }
        }
        compose.setContent { YeobaekTheme(AppTheme.LIGHT) { YeobaekApp(vm) } }
        compose.runOnIdle { vm.drive.enable() }
        compose.waitUntil(10000) { vm.drive.options.value.enabled && !vm.drive.busy.value }
        try {
            compose.runOnIdle {
                vm.drive.preview.value = root
                vm.drive.confirm(vm::driveChanged)
            }
            compose.waitUntil(15000) { vm.ui.value.entries.size == series.size && !vm.drive.busy.value }
            val last = vm.folderBooks.progress.percent("${root.uri}/s69")
            compose.waitUntil(20000) { requests.size == 70 && last.value == 50 }
            compose.onNodeWithTag("folder_Series69").assertDoesNotExist()
            val list = compose.onNodeWithTag("library_list")
            val row = SemanticsMatcher("series folder") {
                it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("folder_Series") == true
            }
            fun visible() = compose.onAllNodes(row, useUnmergedTree = true).fetchSemanticsNodes()
                .filter { it.boundsInRoot.height > 0f }
                .map { it.config[SemanticsProperties.TestTag].removePrefix("folder_") }.toSet()
            fun drag(from: Float, to: Float) {
                val before = visible()
                list.performTouchInput {
                    down(percentOffset(.5f, from))
                    moveTo(percentOffset(.5f, (from + to) / 2), 50)
                    moveTo(percentOffset(.5f, to), 50)
                }
                try {
                    val added = visible() - before
                    assertTrue("No rows entered during drag", added.isNotEmpty())
                    for (name in added) {
                        compose.onNodeWithTag("status_$name", useUnmergedTree = true)
                            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "폴더 진행률 50%"))
                    }
                } finally { list.performTouchInput { cancel() } }
            }
            list.performScrollToNode(hasTestTag("folder_Series30"))
            drag(.85f, .15f)
            drag(.15f, .85f)
            assertEquals(70, requests.values.sum())
            compose.runOnIdle { vm.refresh() }
            compose.waitUntil(20000) { last.value == 33 }
            assertFalse(requests.containsKey("s70"))
        } finally {
            compose.runOnUiThread { vm.drive.disconnect(true, vm::driveChanged) }
            compose.waitUntil(10000) { !vm.drive.busy.value }
            runBlocking {
                books.forEach { dao.forget(it.id) }
                vm.settingsStore.update { it.copy(folders = it.folders - parents.keys) }
            }
        }
    }

    @Test fun selectedFilesUseTheirOwnReadersAndAnEpisodeOnlyFetchesTheOpenedPage() {
        val png = ByteArrayOutputStream().apply {
            val bitmap = Bitmap.createBitmap(160, 240, Bitmap.Config.ARGB_8888)
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, this)
            bitmap.recycle()
        }.toByteArray()
        val archive = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                zip.putNextEntry(ZipEntry("1.png"))
                zip.write(png)
                zip.closeEntry()
            }
        }.toByteArray()
        val pdf = ByteArrayOutputStream().apply {
            val doc = PdfDocument()
            try {
                doc.finishPage(doc.startPage(PdfDocument.PageInfo.Builder(320, 480, 1).create()))
                doc.writeTo(this)
            } finally { doc.close() }
        }.toByteArray()
        val fixture = File(compose.activity.cacheDir, "drive-test.epub")
        val epub = try { EpubFixtures.write(fixture, chapters = 1, paragraphs = 3).readBytes() }
        finally { fixture.delete() }
        val content = mapOf("pdf" to pdf, "epub" to epub, "cbz" to archive, "first" to png, "second" to png)
        val episode = DriveItem("episode", "1화", DIRECTORY, listOf(root.id))
        val items = content.map { (id, data) ->
            val image = id == "first" || id == "second"
            DriveItem(id, if (image) "$id.png" else "file.$id", "application/octet-stream",
                listOf(if (image) episode.id else root.id), size = data.size.toString(), version = "1", capabilities = Capabilities(true))
        } + episode + api.directory
        val reads = mutableListOf<String>()
        val vm = model(object : DriveApi {
            override fun item(id: String) = items.first { it.id == id }
            override fun list(parent: String, page: String?, imagesOnly: Boolean) = DrivePage(items.filter { parent in it.parents })
            override fun media(id: String, offset: Long) = content.getValue(id).inputStream().also { reads.add(id) }
        })
        compose.waitUntil(10000) { vm.drive.ready.isCompleted }
        check(!vm.drive.options.value.enabled)
        compose.runOnUiThread { vm.drive.enable() }
        compose.waitUntil(10000) { vm.drive.options.value.enabled && !vm.drive.busy.value }
        compose.runOnUiThread { vm.drive.wifi(false) }
        compose.waitUntil(10000) { !vm.drive.options.value.wifi && !vm.drive.busy.value }
        compose.runOnUiThread {
            vm.drive.preview.value = root
            vm.drive.confirm(vm::driveChanged)
        }
        compose.waitUntil(15000) { vm.ui.value.entries.size == 4 }
        try {
            for ((id, format) in mapOf("pdf" to "PDF", "epub" to "EPUB", "cbz" to "IMAGE_ARCHIVE", "episode" to "IMAGE_FOLDER")) {
                compose.runOnUiThread { vm.open(vm.ui.value.entries.single { it.id == id }) }
                compose.waitUntil(30000) { vm.ui.value.hasReader || vm.ui.value.error != null }
                val state = vm.ui.value
                assertNull("$format · ${state.error}", state.error)
                assertEquals(format, (state.imageReader?.book ?: state.epubReader?.book ?: state.pdfReader?.book)?.format)
                compose.runOnUiThread { vm.closeReader() }
                compose.waitUntil(10000) { !vm.ui.value.hasReader }
            }
            assertEquals(listOf("pdf", "epub", "cbz", "first"), reads)
        } finally {
            compose.runOnUiThread { vm.drive.disconnect(true, vm::driveChanged) }
            compose.waitUntil(10000) { !vm.drive.busy.value }
        }
    }
}
