package com.poyal.yeobaek.e2e

import android.view.accessibility.AccessibilityNodeInfo
import android.os.SystemClock
import androidx.test.uiautomator.Direction
import com.poyal.yeobaek.testing.JourneyDevice
import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Requires the default YeobaekHistory fixture (100 folders of ten volumes), without backup import. */
class FolderProgressJourneyTest {
    private val j = JourneyDevice()

    /** Both APKs run the same UI actions. Includes UI Automator latency, not a first-frame trace. */
    @Test fun browseRestoredLibrary() = j.step("folder-list") {
        j.reset()
        j.connect("YeobaekHistory")
        j.click("nav_settings")
        j.click("settings_general")
        j.find("backup_import", "general_settings_options").click()
        j.pickerFolder("YeobaekHistory")
        j.text("history.json").click()
        j.click("backup_restore_confirm")
        j.await("History import failed", 120_000) { j.node("backup_status").text.contains("복원했습니다") }
        j.click("page_back")
        j.click("nav_folder")
        val samples = File(j.out, "folder-latency.txt")
        samples.writeText("")
        val iterations = j.args.getString("iterations")?.toInt() ?: 30
        repeat(iterations + 1) { i ->
            val folder = j.find("folder_Comics")
            val start = SystemClock.elapsedRealtime()
            folder.click()
            j.node("folder_Story0000")
            if (i > 0) samples.appendText("${SystemClock.elapsedRealtime() - start}\n")
            if (i < iterations) j.click("folder_up")
        }
        j.capture("restored-folders")
        j.shell("dumpsys gfxinfo ${j.pkg} reset")
        val list = j.node("library_list").visibleBounds
        repeat(12) {
            val top = list.top + list.height() / 5
            val bottom = list.bottom - list.height() / 5
            val down = it % 6 < 3
            j.device.swipe(list.centerX(), if (down) bottom else top, list.centerX(), if (down) top else bottom, 60)
            SystemClock.sleep(400)
        }
        File(j.out, "folder-frames.txt").writeText(j.shell("dumpsys gfxinfo ${j.pkg}"))
        File(j.out, "folder-memory.txt").writeText(j.shell("dumpsys meminfo ${j.pkg}"))
        j.find("folder_Story0000", direction = Direction.UP).click()
        j.open("Story0000 0001권.cbz", "image")
        j.close("image")
    }

    private fun hasProgress(node: AccessibilityNodeInfo?, description: String): Boolean {
        node ?: return false
        if (node.stateDescription?.toString()?.contains(description) == true) return true
        return (0 until node.childCount).any { hasProgress(node.getChild(it), description) }
    }

    @Test fun lastVolumeIsOneStartedBookAndSurvivesRestart() = j.step("folder-progress") {
        j.reset()
        j.connect("YeobaekHistory")
        fun comics() {
            j.find("folder_Comics").click()
            j.node("folder_Story0000")
        }
        fun checkPercent() {
            // On short screens the row can be present while the progress ring is below the fold.
            j.find("folder_Story0000")
            j.await("Expected one started book out of ten") {
                hasProgress(j.instrumentation.uiAutomation.rootInActiveWindow, "폴더 진행률 10%")
            }
        }
        comics()
        assertFalse(j.exists("status_Story0000"))
        j.click("folder_Story0000")
        j.open("Story0000 0010권.cbz", "image")
        assertEquals("폴더 10권 중 10번째", j.node("image_volume").contentDescription)
        j.movePage("image", 4)
        assertEquals(4, j.page("image"))
        j.close("image")
        j.click("folder_up")
        checkPercent()
        val pid = j.shell("pidof ${j.pkg}")
        assertTrue(pid.isNotBlank())
        j.shell("am force-stop ${j.pkg}")
        j.launch()
        assertNotEquals(pid, j.shell("pidof ${j.pkg}"))
        comics()
        checkPercent()
    }
}
