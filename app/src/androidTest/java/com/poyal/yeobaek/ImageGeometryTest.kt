package com.poyal.yeobaek

import android.graphics.*
import android.net.Uri
import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.platform.app.InstrumentationRegistry
import com.poyal.yeobaek.data.DocumentEntry
import com.poyal.yeobaek.data.FolderSource
import com.poyal.yeobaek.image.*
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ImageGeometryTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var dir: File
    private lateinit var view: ImageDocumentView
    private lateinit var source: ImageSource

    private fun fixture(sizes: List<Pair<Int, Int>>, archived: Boolean) {
        dir = File.createTempFile("reader-geometry", null, context.cacheDir).also { it.delete(); it.mkdir() }
        val images = sizes.mapIndexed { index, (w, h) ->
            val file = File(dir, "$index.jpg")
            val image = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
            val canvas = Canvas(image)
            val paint = Paint()
            canvas.drawColor(Color.WHITE)
            paint.color = Color.DKGRAY
            canvas.drawRect(w * .12f, h * .08f, w * .88f, h * .92f, paint)
            paint.color = Color.RED
            for (x in listOf(.28f, .68f)) canvas.drawRect(w * x, h * .08f, w * (x + .06f), h * .92f, paint)
            paint.color = Color.BLUE
            for (y in h / 10 until h * 9 / 10 step 101) canvas.drawRect(w * .42f, y.toFloat(), w * .58f, y + 8f, paint)
            file.outputStream().use { image.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            image.recycle()
            file
        }
        val store = ImageStore(File(dir, "cache"))
        source = runBlocking {
            if (archived) {
                val zip = File(dir, "mixed.cbz")
                ZipOutputStream(zip.outputStream().buffered()).use { out ->
                    for (file in images) {
                        out.putNextEntry(ZipEntry(file.name)); file.inputStream().use { it.copyTo(out) }; out.closeEntry()
                    }
                }
                ImageSource.archive(context, store, { zip.inputStream() })
            } else {
                val entries = images.map { DocumentEntry(it.name, Uri.fromFile(it).toString(), it.name, false,
                    it.length(), null, "image/jpeg") }
                ImageSource.folder(context, store, entries, FolderSource(context.contentResolver))
            }
        }
    }

    private fun open(prefs: ImagePreferences, hold: Long? = null, initial: ImageLocator = ImageLocator()) {
        ui.setContent { AndroidView(factory = { ctx -> ImageDocumentView(ctx).also {
            view = it
            it.setContentInsets(0, 0)
            it.configure(prefs, Color.WHITE)
            if (hold != null) touch(MotionEvent.ACTION_DOWN, hold, .8f)
            it.open(source, initial)
        } }, modifier = Modifier.fillMaxSize()) }
    }
    private fun touch(action: Int, down: Long, y: Float) {
        MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, view.width / 2f, view.height * y, 0)
            .also { view.onTouchEvent(it); it.recycle() }
    }
    private fun settle() = ui.waitUntil(20_000) { ui.runOnUiThread {
        view.renderStatus().let { it.settled && it.visible > 0 && it.visible == it.complete }
    } }

    // Width in a 256-pixel scan line, independent of scroll position within the bars.
    private fun markerSpan(): Int {
        val bitmap = Bitmap.createBitmap(256, 1, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.scale(256f / view.width, 1f)
        canvas.translate(0f, -view.height * .24f)
        view.draw(canvas)
        val red = (0 until 256).filter {
            val c = bitmap.getPixel(it, 0)
            Color.red(c) > Color.green(c) + 80 && Color.red(c) > Color.blue(c) + 80
        }
        bitmap.recycle()
        return if (red.size >= 4) red.last() - red.first() else 0
    }

    @Test fun firstPixelsKeepTheirScaleWhenAutoCropArrivesDuringTouch() {
        fixture(listOf(757 to 1080, 900 to 627, 755 to 1080), archived = true)
        val down = SystemClock.uptimeMillis()
        open(ImagePreferences(cropMode = CropMode.AUTO), down)
        var during = 0
        try {
            ui.waitUntil(15_000) { ui.runOnUiThread {
                during = markerSpan()
                during > 0
            } }
        } finally { ui.runOnUiThread { touch(MotionEvent.ACTION_CANCEL, down, .8f) } }
        settle()
        ui.runOnIdle {
            val after = markerSpan()
            android.util.Log.i("ImageGeometryTest", "Marker span at first paint and after settling: $during -> $after")
            assertEquals("First pixels and final tiles must have the same scale", after.toDouble(), during.toDouble(), 4.0)
            assertEquals(1f, view.locator().zoom, .001f)
        }
    }

    @Test fun widePagePreviewKeepsItsAspectUntilSharpTilesArrive() {
        fixture(listOf(1441 to 1093), archived = true)
        val down = SystemClock.uptimeMillis()
        open(ImagePreferences(mode = ImageMode.PAGED, pagedFit = ImageFit.PAGE), down)
        fun redBounds(): Rect {
            val bitmap = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.scale(160f / view.width, 160f / view.height)
            view.draw(canvas)
            val pixels = IntArray(160 * 160)
            bitmap.getPixels(pixels, 0, 160, 0, 0, 160, 160)
            bitmap.recycle()
            val bounds = Rect()
            for (i in pixels.indices) {
                val c = pixels[i]
                if (Color.red(c) > Color.green(c) + 100 && Color.red(c) > Color.blue(c) + 100) {
                    val x = i % 160
                    val y = i / 160
                    bounds.union(x, y, x + 1, y + 1)
                }
            }
            return bounds
        }
        var first = Rect()
        try {
            ui.waitUntil(15_000) { ui.runOnUiThread { first = redBounds(); !first.isEmpty } }
        } finally { ui.runOnUiThread { touch(MotionEvent.ACTION_CANCEL, down, .8f) } }
        settle()
        ui.runOnIdle {
            val sharp = redBounds()
            android.util.Log.i("ImageGeometryTest", "Wide page marker bounds at first paint and after settling: $first -> $sharp")
            assertEquals("Marker width", sharp.width().toDouble(), first.width().toDouble(), 3.0)
            assertEquals("Marker height", sharp.height().toDouble(), first.height().toDouble(), 3.0)
            assertEquals(1f, view.locator().zoom, .001f)
        }
    }

    @Test fun zoomedTwoPageSpreadMeasuresItsOffscreenPartner() {
        fixture(listOf(757 to 1080, 755 to 1080), archived = true)
        open(ImagePreferences(mode = ImageMode.PAGED, spread = ImageSpread.DOUBLE,
            coverAlone = false, cropMode = CropMode.AUTO), initial = ImageLocator(zoom = 4f))
        settle()
        ui.runOnIdle {
            assertTrue(source.pages.value.all { it.measured })
            assertEquals(4f, view.locator().zoom, .001f)
        }
    }

    @Test fun mixedFolderKeepsZoomThroughFlingsFitsSpreadsAndReversal() {
        val sizes = listOf(757 to 1080, 900 to 627, 755 to 1080, 1441 to 1093, 1420 to 1023,
            800 to 3685, 800 to 1192, 600 to 11286, 835 to 11904, 4120 to 3035)
        fixture(sizes, archived = false)
        open(ImagePreferences())
        settle()
        for (fit in ImageFit.entries) for (split in listOf(false, true)) {
            ui.runOnIdle { view.configure(ImagePreferences(verticalFit = fit, splitWide = split), Color.WHITE) }
            for (page in listOf(0, 3, 5, 7, 8, 9)) {
                ui.runOnIdle { view.move(ImageLocator(page = page, y = .25f, zoom = 1.5f)) }
                settle()
                val down = SystemClock.uptimeMillis()
                ui.runOnUiThread { touch(MotionEvent.ACTION_DOWN, down, .8f); touch(MotionEvent.ACTION_MOVE, down, .65f) }
                ui.runOnUiThread { touch(MotionEvent.ACTION_MOVE, down, .23f); touch(MotionEvent.ACTION_UP, down, .12f) }
                val stop = SystemClock.uptimeMillis()
                ui.runOnUiThread { touch(MotionEvent.ACTION_DOWN, stop, .3f); touch(MotionEvent.ACTION_MOVE, stop, .7f) }
                ui.runOnUiThread { touch(MotionEvent.ACTION_CANCEL, stop, .7f) }
                settle()
                ui.runOnIdle { assertEquals("page $page fit $fit split $split", 1.5f, view.locator().zoom, .001f) }
            }
        }
        for (direction in ImageDirection.entries) {
            ui.runOnIdle {
                view.configure(ImagePreferences(mode = ImageMode.PAGED, spread = ImageSpread.DOUBLE,
                    direction = direction, coverAlone = false), Color.WHITE)
                view.move(ImageLocator(page = 5))
            }
            settle()
            ui.runOnIdle { view.turn(1) }
            settle()
            ui.runOnIdle { assertEquals(1f, view.locator().zoom, .001f); assertTrue(view.locator().page > 5) }
        }
    }

    @After fun close() {
        if (::view.isInitialized) ui.runOnIdle { view.dispose() }
        if (::source.isInitialized) source.close()
        if (::dir.isInitialized) dir.deleteRecursively()
    }
}
