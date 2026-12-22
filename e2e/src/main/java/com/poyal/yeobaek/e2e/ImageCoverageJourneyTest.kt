package com.poyal.yeobaek.e2e

import android.graphics.Color
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.poyal.yeobaek.testing.JourneyDevice
import org.json.JSONObject
import org.junit.Test
import java.io.File
import java.util.UUID

/** Visual diagnostic only. Never pool recording runs with Macrobenchmark frame samples. */
class ImageCoverageJourneyTest {
    private val j = JourneyDevice()

    @Test fun scrollArchive() = record("archive")
    @Test fun scrollFolder() = record("folder")
    @Test fun scrollTallPage() = record("tall")

    private fun record(source: String) = j.step("coverage-$source") {
        j.reset()
        j.connect()
        when (source) {
            "archive" -> j.open("04-comic.cbz", "image")
            "folder" -> { j.find("folder_Images").click(); j.open("1.png", "image") }
            else -> { j.find("folder_Finish").click(); j.open("03.cbz", "image") }
        }
        if (source != "tall") j.movePage("image", 8)
        j.settledViewport("image")
        val body = j.body("image")
        val area = body.visibleBounds
        val file = File(j.out, "coverage-$source.mp4")
        // UiAutomation executes argv directly. Shell and test app have different storage access.
        val temporary = "/data/local/tmp/yeobaek-coverage-${UUID.randomUUID()}.mp4"
        fun command(argv: String) = ParcelFileDescriptor.AutoCloseInputStream(
            j.instrumentation.uiAutomation.executeShellCommand(argv))
        var gestures = 0
        try {
            val capture = command("screenrecord --verbose --size 360x720 --time-limit 20 $temporary")
            val message = capture.bufferedReader().use { output ->
                val start = SystemClock.elapsedRealtime()
                SystemClock.sleep(1000)
                while (SystemClock.elapsedRealtime() - start < 18_000L) {
                    val sign = if (gestures % 4 < 2) 1 else -1
                    val dy = area.height() * sign / 6
                    check(j.device.swipe(area.centerX(), area.centerY() + dy,
                        area.centerX(), area.centerY() - dy, if (gestures % 2 == 0) 12 else 38))
                    if (++gestures % 8 == 0) {
                        body.pinchOpen(.45f, 800)
                        body.pinchClose(.65f, 800)
                    }
                }
                output.readText()
            }
            command("cat $temporary").use { input -> file.outputStream().use { input.copyTo(it) } }
            check(file.length() > 0L) { "Screen capture failed: $message" }
        } finally {
            command("rm -f $temporary").use { it.readBytes() }
        }
        check(gestures >= 8) { "Only $gestures swipes during capture. Pinch sequence incomplete." }
        check(!j.exists("image_retry")) { "Reader reported a loading failure" }
        inspect(source, file, gestures)
    }

    private fun inspect(source: String, file: File, gestures: Int) {
        val times = mutableListOf<Long>()
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            extractor.selectTrack(0)
            while (extractor.sampleTime >= 0) {
                times.add(extractor.sampleTime)
                if (!extractor.advance()) break
            }
        } finally { extractor.release() }
        times.sort()
        check(times.size >= 60 && times.last() - times.first() >= 15_000_000L) { "Short recording" }
        val reader = MediaMetadataRetriever()
        var longest = 0
        var missing = 0
        var consecutive = 0
        var valid = 0
        try {
            reader.setDataSource(file.path)
            check(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toInt() == times.size)
            File(j.out, "coverage-$source.csv").bufferedWriter().use { rows ->
                rows.appendLine("timestamp_us,colored_pixels,total_pixels")
                for (index in times.indices step 6) {
                    val count = minOf(6, times.size - index)
                    val images = reader.getFramesAtIndex(index, count)
                    check(images.size == count)
                    for ((offset, image) in images.withIndex()) {
                        var colored = 0
                        var total = 0
                        // All three fixtures have a solid colored center and neutral page margins.
                        for (y in image.height / 4 until image.height * 3 / 4 step 9)
                            for (x in image.width / 4 until image.width * 3 / 4 step 9) {
                                val pixel = image.getPixel(x,y)
                                val r = Color.red(pixel)
                                val g = Color.green(pixel)
                                val b = Color.blue(pixel)
                                if (maxOf(r,g,b) - minOf(r,g,b) > 12 && maxOf(r,g,b) > 140) colored++
                                total++
                            }
                        image.recycle()
                        rows.appendLine("${times[index + offset]},$colored,$total")
                        if (colored * 2 >= total) valid++
                        if (colored * 20 < total) {
                            missing++
                            longest = maxOf(longest, ++consecutive)
                        } else consecutive = 0
                    }
                }
            }
        } finally { reader.release() }
        File(j.out, "coverage-$source.json").writeText(JSONObject().put("frames", times.size)
            .put("gestures", gestures).put("near_blank", missing).put("max_consecutive", longest).toString())
        check(valid * 2 > times.size) { "Invalid color reference or large-scale coverage loss" }
        check(longest < 2) { "Repeated near-blank frames: $longest" }
    }
}
