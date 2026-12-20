package com.poyal.yeobaek.e2e

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Base64
import com.poyal.yeobaek.testing.JourneyDevice
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AnimationJourneyTest {
    private val j = JourneyDevice()

    // Synthetic 16 x 32 solid red and blue frames, 360 ms each, repeating indefinitely.
    private val gif = "R0lGODlhEAAgAIEAAP8AAAAAAAAAAAAAACH/C05FVFNDQVBFMi4wAwEAAAAh+QQAJAAAACwAAAAAEAAgAAAIJwABCBxIsKDBgwgTKlzIsKHDhxAjSpxIsaLFixgzatzIsaPHjxADAgAh+QQBJAABACwAAAAAEAAgAIEAAP8AAAAAAAAAAAAIJwABCBxIsKDBgwgTKlzIsKHDhxAjSpxIsaLFixgzatzIsaPHjxADAgA7"
    private val webp = "UklGRoQAAABXRUJQVlA4WAoAAAACAAAADwAAHwAAQU5JTQYAAAAAAAAAAABBTk1GKAAAAAAAAAAAAA8AAB8AAGgBAAJWUDhMDwAAAC8PwAcABxD9j/4HIqL/AQBBTk1GKAAAAAAAAAAAAA8AAB8AAGgBAABWUDhMDwAAAC8PwAcABxDR//4HIqL/AQA="

    private fun center(): Int {
        val shot = checkNotNull(j.instrumentation.uiAutomation.takeScreenshot())
        try {
            val color = shot.getPixel(shot.width / 2, shot.height / 2)
            return when {
                Color.red(color) > 220 && Color.blue(color) < 40 && Color.green(color) < 40 -> Color.RED
                Color.blue(color) > 220 && Color.red(color) < 40 && Color.green(color) < 40 -> Color.BLUE
                Color.green(color) > 220 && Color.blue(color) < 40 && Color.red(color) < 40 -> Color.GREEN
                else -> color
            }
        } finally { shot.recycle() }
    }

    private fun playing(format: String) {
        for (color in listOf(Color.BLUE, Color.RED, Color.BLUE)) {
            j.await("Missing $format frame $color", 8_000) { center() == color }
        }
    }

    @Test fun folderImagesAnimateAfterZoomAndNavigation(): Unit = j.step("animated-folder") {
        j.reset()
        val folder = "Anim" + SystemClock.elapsedRealtime()
        val resolver = j.instrumentation.context.contentResolver
        val files = mutableListOf<Uri>()
        try {
            for ((name, bytes) in listOf("1.gif" to gif, "2.webp" to webp)) {
                val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/$folder/")
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/" + name.substringAfterLast('.'))
                }))
                files.add(uri)
                checkNotNull(resolver.openOutputStream(uri)).use { it.write(Base64.decode(bytes, Base64.DEFAULT)) }
            }
            j.connect(folder)
            j.open("1.gif", "image")
            playing("folder GIF")
            j.movePage("image", 2)
            playing("folder WebP")
            j.body("image").pinchOpen(.55f)
            j.await("Pinch did not enlarge WebP") {
                j.body("image").contentDescription.substringAfterLast("· ").removeSuffix("%").toInt() > 100
            }
            playing("zoomed WebP")
            j.movePage("image", 1)
            playing("return to folder GIF")
            j.close("image")
        } finally {
            files.forEach { resolver.delete(it, null, null) }
            j.shell("rmdir /sdcard/Download/$folder")
        }
    }

    @Test fun animatedPagesAndStaticWebpRespectAutoplay(): Unit = j.step("animated-images") {
        j.reset()
        val context = j.instrumentation.context
        val archive = File(context.cacheDir, "external-comic.cbz")
        ZipOutputStream(archive.outputStream()).use { zip ->
            for ((name, bytes) in listOf("1.gif" to gif, "2.webp" to webp)) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(Base64.decode(bytes, Base64.DEFAULT))
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry("3.webp"))
            val green = Bitmap.createBitmap(16, 32, Bitmap.Config.ARGB_8888)
            green.eraseColor(Color.GREEN)
            check(green.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, zip))
            green.recycle()
            zip.closeEntry()
        }
        val uri = Uri.parse("content://com.poyal.yeobaek.e2e.inputs/${archive.name}")
        context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/zip")
            .setClassName(j.pkg, "com.poyal.yeobaek.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
        j.ready("image")
        playing("GIF")
        j.settings("image")
        j.click("scope_BOOK")
        j.find("image_mode_PAGED", "image_options").click()
        j.endSettings("image")
        j.movePage("image", 2)
        playing("WebP")
        j.settings("image")
        j.click("scope_BOOK")
        j.click("image_autoplay")
        j.endSettings("image")
        j.await("WebP first frame") { center() == Color.RED }
        repeat(10) { SystemClock.sleep(125); assertEquals(Color.RED, center()) }
        j.movePage("image", 1)
        j.await("GIF first frame") { center() == Color.RED }
        repeat(10) { SystemClock.sleep(125); assertEquals(Color.RED, center()) }
        j.settings("image")
        j.click("scope_BOOK")
        j.click("image_autoplay")
        j.endSettings("image")
        playing("GIF after enabling autoplay")
        j.movePage("image", 3)
        j.await("Static WebP") { center() == Color.GREEN }
        j.movePage("image", 2)
        playing("WebP after turning back")
        j.close("image")
    }
}
