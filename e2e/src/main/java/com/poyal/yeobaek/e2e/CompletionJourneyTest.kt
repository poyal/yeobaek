package com.poyal.yeobaek.e2e

import androidx.test.uiautomator.Configurator
import com.poyal.yeobaek.testing.JourneyDevice
import org.junit.*
import org.junit.Assert.*

/** End-to-end proof of the persisted flag: folder folding consumes the saved book state.
 * An intentionally generous distance avoids guessing device pixels from a swipe.
 * Exact one-pixel boundaries are checked in the native views.
 */
class CompletionJourneyTest {
    private val j = JourneyDevice()
    private val files = mapOf("reader" to "01.txt", "pdf" to "02.pdf", "image" to "03.cbz", "epub" to "04.epub")
    private val config = Configurator.getInstance()
    private val previous = config.waitForIdleTimeout

    @Before fun prepare() {
        config.waitForIdleTimeout = 300
        j.reset()
        j.click("nav_settings"); j.click("settings_general")
        j.find("completion_px", "general_settings_options")
    }
    @After fun finish() { config.waitForIdleTimeout = previous }

    private fun distance(px: String) {
        j.node("completion_px").text = px
        j.find("completion_apply", "general_settings_options").click()
        j.await("Setting was not committed") { !j.node("completion_apply").isEnabled }
    }

    private fun open(kind: String, px: String) {
        distance(px)
        j.click("page_back"); j.click("nav_folder"); j.connect()
        j.find("folder_Finish").click()
        j.node("file_01.txt")
        j.click("folder_options"); j.click("fold_completed")
        j.device.pressBack()
        j.open(files.getValue(kind), kind)
    }
    private fun reachFinalResource(kind: String) {
        if (kind == "epub") {
            for (chapter in 2..3) {
                j.click("epub_next")
                j.await("Expected chapter $chapter") { j.node("epub_current_chapter").text.startsWith("${chapter}장") }
                j.ready(kind)
            }
        }
        val area = j.body(kind).visibleBounds
        assertTrue(j.device.swipe(area.centerX(), area.centerY() + area.height() / 6,
            area.centerX(), area.centerY() - area.height() / 6, 70))
        j.device.waitForIdle()
        j.chrome(kind)
        j.settledViewport(kind)
    }
    private fun checkList(kind: String, done: Boolean, restarted: Boolean = false) {
        val name = files.getValue(kind)
        j.close(kind)
        if (restarted) {
            // A fresh process opens at its start folder, independent of the resumed book's parent.
            j.click("nav_folder")
            j.find("root_YeobaekQA").click()
            j.find("folder_Finish").click()
        }
        j.node("folder_options")
        if (done) {
            j.node("completed_group")
            assertFalse("Completed title remained unfolded", j.exists("file_$name"))
            j.click("completed_group"); j.node("file_$name")
        } else {
            j.node("file_$name")
            assertFalse("Unexpected early completion", j.exists("completed_group"))
        }
        j.click("nav_recent"); j.click("recent_filter")
        j.text(if (done) "완독" else "읽는 중").click()
        j.node("recent_$name")
    }
    private fun near(kind: String) {
        open(kind, "200000"); reachFinalResource(kind)
        assertFalse("Footer shown before content ends", j.exists("reading_end_next"))
        checkList(kind, true)
    }
    private fun exact(kind: String) {
        open(kind, "0"); reachFinalResource(kind)
        assertFalse(j.exists("reading_end_next"))
        checkList(kind, false)
    }
    private fun resume(kind: String) {
        open(kind, "200000"); reachFinalResource(kind)
        val before = j.settledViewport(kind)
        j.capture("completion-$kind-before")
        j.killAndResume(kind)
        try {
            j.assertViewportRestored(kind, before)
        } finally {
            j.capture("completion-$kind-after")
        }
        assertFalse("Jumped to bottom", j.exists("reading_end_next"))
        checkList(kind, true, restarted = true)
    }

    @Test fun textDistanceCompletesBeforeFooter() = near("reader")
    @Test fun imageDistanceCompletesBeforeFooter() = near("image")
    @Test fun pdfDistanceCompletesBeforeFooter() = near("pdf")
    @Test fun epubDistanceCompletesBeforeFooter() = near("epub")
    @Test fun textZeroRequiresBottom() = exact("reader")
    @Test fun imageZeroRequiresBottom() = exact("image")
    @Test fun pdfZeroRequiresBottom() = exact("pdf")
    @Test fun epubZeroRequiresBottom() = exact("epub")
    @Test fun textRestoresActualViewport() = resume("reader")
    @Test fun imageRestoresActualViewport() = resume("image")
    @Test fun pdfRestoresActualViewport() = resume("pdf")
    @Test fun epubRestoresActualViewport() = resume("epub")

    @Test fun hugeThresholdNeverCompletesFirstEpubChapter() {
        open("epub", "200000"); j.swipe("epub", true); j.chrome("epub")
        assertTrue(j.node("epub_current_chapter").text.startsWith("1장"))
        checkList("epub", false)
    }
    @Test fun reverseScrollReopensCompletedImage() {
        open("image", "75")
        for (attempt in 1..18) {
            if (j.exists("reading_end_next")) break
            j.swipe("image", true)
        }
        j.node("reading_end_next"); j.close("image")
        j.click("completed_group"); j.open("03.cbz", "image")
        repeat(2) { j.swipe("image", false) }
        j.chrome("image")
        assertFalse(j.exists("reading_end_next"))
        checkList("image", false)
    }
    @Test fun invalidDistanceCannotReplaceSavedValue() {
        distance("75")
        for (value in listOf("", "-1", "1.5", "2147483648")) {
            j.node("completion_px").text = value
            j.device.waitForIdle()
            assertFalse("Accepted invalid value $value", j.node("completion_apply").isEnabled)
        }
        j.click("page_back"); j.click("settings_general")
        assertEquals("75", j.find("completion_px","general_settings_options").text)
    }
    @Test fun restoreDefaultDistance() {
        distance("0")
        j.click("completion_default")
        assertEquals("100", j.node("completion_px").text)
        j.click("completion_apply"); j.click("page_back"); j.click("settings_general")
        assertEquals("100", j.find("completion_px","general_settings_options").text)
    }
    @Test fun unappliedEditExpiresWhenLeavingSettings() {
        distance("75")
        j.node("completion_px").text = "42"
        j.click("page_back"); j.click("settings_general")
        assertEquals("75", j.find("completion_px", "general_settings_options").text)
    }
}
