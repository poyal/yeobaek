package com.poyal.yeobaek

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import com.poyal.yeobaek.data.*
import com.poyal.yeobaek.image.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class ImagePersistenceTest {
    @Test fun finalSaveWaitsForActivationAndCannotWriteAnOldViewIntoAnotherVolume() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        val dao = db.library()
        val gate = CompletableDeferred<Unit>()
        val dir = java.io.File(context.cacheDir, "image-session-${UUID.randomUUID()}")
        val controller = ImageReaderController(this, dao, { book -> gate.await(); dao.activate(book) }) { fail(it) }
        suspend fun open(id: String): OpenImages {
            val entries = (0..2).map { DocumentEntry("$it", "content://test/$id/$it", "$it.png", false, null, null, "image/png") }
            val source = ImageSource.folder(context, ImageStore(dir), entries, FolderSource(context.contentResolver))
            val book = Book(id, id, "content://test/$id", id, "", version = source.version, format = "IMAGE_FOLDER")
            return OpenImages(book, source, ImageLocator()).also { controller.show(it) }
        }
        try {
            val first = open("first")
            controller.position(first.token, ImageLocator(page = 1))
            controller.ready(first.token)
            val closing = async(start = CoroutineStart.UNDISPATCHED) { controller.close() }
            assertFalse(closing.isCompleted)
            gate.complete(Unit)
            withTimeout(10_000) { closing.await() }
            assertEquals(1, dao.imagePosition("first", first.book.version)?.page)

            val second = open("second")
            controller.position(second.token, ImageLocator(page = 0))
            controller.ready(second.token)
            controller.flush()
            val locked = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val transaction = launch {
                db.withTransaction { locked.complete(Unit); withTimeout(10_000) { release.await() } }
            }
            locked.await()
            controller.position(second.token, ImageLocator(page = 1))
            delay(400) // The timer has fired and the writer is waiting on the database.
            controller.position(second.token, ImageLocator(page = 2, completed = true))
            controller.position(first.token, ImageLocator(page = 0))
            controller.ready(first.token)
            release.complete(Unit)
            transaction.join()
            controller.close()
            val saved = requireNotNull(dao.imagePosition("second", second.book.version))
            assertEquals(2, saved.page)
            assertTrue(saved.completed)
            assertEquals("second", dao.session()?.bookId)
        } finally {
            gate.complete(Unit)
            controller.close()
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test fun movingFolderPreservesPagePositionBookmarksAndBookId() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        try {
            val dao = db.library()
            val book = Book("id", "src", "content://local/old", "old", "A", version = "v", format = "IMAGE_FOLDER")
            val session = dao.activate(book)
            val old = "content://local/old/page.png"
            val new = "content://local/new/page.png"
            dao.saveImage(ImagePosition(book.id, "v", old, y = .37f, completed = true, session = session, sequence = 1))
            dao.addImageBookmark(ImageBookmark("mark", book.id, "v", old, 0, "page.png", segment = 1))
            val updated = requireNotNull(dao.book(book.id)).copy(sourceKey = "dest", uri = "content://local/new", name = "new", folder = "B")
            dao.relocate(listOf(updated), mapOf(old to new))
            assertNull(dao.source("src"))
            assertEquals(updated, dao.source("dest"))
            val saved = requireNotNull(dao.imagePosition(book.id, "v"))
            assertEquals(new, saved.pageKey)
            assertEquals(.37f, saved.y, .001f)
            assertTrue(saved.completed)
            val mark = dao.imageBookmarks(book.id).first().single()
            assertEquals(new, mark.pageKey)
            assertEquals(1, mark.segment)
        } finally { db.close() }
    }

    private fun legacyDatabase(version: Int, seed: (SQLiteDatabase) -> Unit): String {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        val name = "image-migration-${UUID.randomUUID()}"
        val path = context.getDatabasePath(name).apply { parentFile!!.mkdirs() }
        val schema = JSONObject(instrument.context.assets.open("com.poyal.yeobaek.data.LibraryDatabase/$version.json").bufferedReader().use { it.readText() }).getJSONObject("database")
        SQLiteDatabase.openOrCreateDatabase(path, null).use { old ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val e = entities.getJSONObject(i); val table = e.getString("tableName")
                old.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = e.optJSONArray("indices") ?: org.json.JSONArray()
                for (j in 0 until indices.length()) old.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
            }
            seed(old)
            old.version = version
        }
        return name
    }
    @Test fun migrationKeepsOldHalfAndAllowsTheOtherHalfWithoutDuplicates() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = legacyDatabase(5) { old ->
            old.execSQL("INSERT INTO image_positions VALUES ('book','v','art',2,0.0,0.6,1.0,0,1,1,0)")
            old.execSQL("INSERT INTO image_bookmarks VALUES ('left','book','v','art',2,'art.png',0.0,0.6,1.0,1,0)")
        }
        val db = Room.databaseBuilder(context, LibraryDatabase::class.java, name).addMigrations(LibraryDatabase.MIGRATION_5_6).build()
        try {
            val dao = db.library()
            val saved = requireNotNull(dao.imagePosition("book", "v"))
            assertEquals(.6f, saved.y, .001f)
            assertEquals(0, saved.segment)
            val left = dao.imageBookmarks("book").first().single()
            dao.addImageBookmark(left.copy(id = "right", segment = 1))
            dao.addImageBookmark(left.copy(id = "duplicate", segment = 1))
            assertEquals(setOf("left", "right"), dao.imageBookmarks("book").first().map { it.id }.toSet())
            dao.addImageBookmark(left.copy(id = "previous", version = "old"))
            dao.addImageBookmark(left.copy(id = "another", bookId = "other"))
            dao.addImageBookmark(left.copy(id = "next", pageKey = "next"))
            dao.deleteFolderPageBookmarks("book", "art", 0)
            assertEquals(setOf("right", "next"), dao.imageBookmarks("book").first().map { it.id }.toSet())
            assertEquals("another", dao.imageBookmarks("other").first().single().id)
        } finally { db.close(); context.deleteDatabase(name) }
    }
    @Test fun migrationKeepsTextPdfAndRejectsStaleImageWrites() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = legacyDatabase(2) { old ->
            old.execSQL("INSERT INTO books VALUES ('pdf','pdf-key','content://test/pdf','기존.pdf','폴더','',NULL,'old','hash',1000,12,'PDF',500)")
            old.execSQL("INSERT INTO pdf_positions VALUES ('pdf','old',321,0.1,0.2,2.0,0,1,2)")
            old.execSQL("INSERT INTO pdf_bookmarks VALUES ('mark','pdf','old',123,0.0,0.0,1.0,12)")
        }
        val db = Room.databaseBuilder(context, LibraryDatabase::class.java, name).addMigrations(LibraryDatabase.MIGRATION_2_3, LibraryDatabase.MIGRATION_3_4, LibraryDatabase.MIGRATION_4_5, LibraryDatabase.MIGRATION_5_6).build()
        try {
            val dao = db.library()
            assertEquals(321, dao.pdfPosition("pdf", "old")!!.page)
            assertEquals(1, dao.pdfBookmarks("pdf").first().size)
            val book = Book("image", "image-key", "content://test/image", "만화.cbz", "폴더", version = "v1", format = "IMAGE_ARCHIVE", length = 10, pageCount = 10)
            val first = dao.activate(book)
            dao.saveImage(ImagePosition("image", "v1", "p9", 9, .1f, .3f, 2f, session = first, sequence = 2))
            dao.saveImage(ImagePosition("image", "v1", "p1", 1, session = first, sequence = 1))
            assertEquals(9, dao.imagePosition("image", "v1")!!.page)
            val second = dao.activate(book)
            dao.saveImage(ImagePosition("image", "v1", "p3", 3, session = second, sequence = 1))
            dao.saveImage(ImagePosition("image", "v1", "p7", 7, session = first, sequence = 3))
            assertEquals(3, dao.imagePosition("image", "v1")!!.page)
            dao.addImageBookmark(ImageBookmark("a", "image", "v1", "p3", 3, "3.jpg"))
            dao.addImageBookmark(ImageBookmark("b", "image", "v1", "p3", 3, "3.jpg"))
            assertEquals(1, dao.imageBookmarks("image").first().size)
            dao.forget("image")
            dao.saveImage(ImagePosition("image", "v1", "p1", 1, session = second, sequence = 2))
            assertNull(dao.imagePosition("image", "v1")); assertTrue(dao.imageBookmarks("image").first().isEmpty())
            assertEquals(321, dao.pdfPosition("pdf", "old")!!.page)
        } finally { db.close(); context.deleteDatabase(name) }
    }
    @Test fun imageResetIsIndependentFromPdfTextAndApp() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as YeobaekApplication
        val prefs = app.preferences
        val image = prefs.image.first(); val pdf = prefs.pdf.first(); val txt = prefs.txt.first(); val general = prefs.app.first()
        try {
            prefs.setImage(ImagePreferences(mode = ImageMode.PAGED, spread = ImageSpread.LANDSCAPE, inverted = true))
            assertTrue(prefs.image.first().inverted)
            prefs.resetImage(); assertEquals(ImagePreferences(), prefs.image.first())
            assertEquals(pdf, prefs.pdf.first()); assertEquals(txt, prefs.txt.first()); assertEquals(general, prefs.app.first())
        } finally { prefs.setImage(image) }
    }
}
