@file:OptIn(androidx.benchmark.macro.ExperimentalMetricApi::class)
package com.poyal.yeobaek.benchmarks

import androidx.benchmark.macro.*
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import com.poyal.yeobaek.testing.JourneyDevice
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Real DocumentsUI grant and backup import, without opening every volume to seed the DB. */
class HistoryBenchmark {
    @get:Rule val benchmark = MacrobenchmarkRule()
    private val j = JourneyDevice("com.poyal.yeobaek.benchmark")
    private val samples get() = j.args.getString("iterations")?.toInt() ?: 30
    private val compilation = CompilationMode.Full()
    private val first = "recent_series_Story0000"

    @Before fun seed() {
        j.reset()
        j.connect("YeobaekHistory")
        j.click("nav_settings")
        j.click("settings_general")
        j.find("backup_import", "general_settings_options").click()
        j.pickerFolder("YeobaekHistory")
        checkNotNull(j.device.wait(Until.findObject(By.text("history.json")), 10_000)).click()
        j.click("backup_restore_confirm")
        j.await("History import failed") { j.node("backup_status").text.contains("복원했습니다") }
        j.click("page_back")
        j.click("nav_recent")
        j.node(first, 120_000)
        val count = j.shell("ls /sdcard/Download/YeobaekHistory/Comics").lines().size
        check(j.device.wait(Until.hasObject(By.text("${count}개 항목 · 최근 읽은 순서")), 180_000))
        j.click("nav_folder")
    }

    @Test fun historyTab() = tab(false)
    @Test fun historyRestart() = tab(true)

    private fun tab(restart: Boolean) {
        benchmark.measureRepeated(j.pkg, listOf(TraceSectionMetric("HistoryTab")), compilation,
            iterations = samples, setupBlock = {
                if (restart) killProcess()
                startActivityAndWait()
                if (j.exists("recent_list")) j.node("nav_folder").click()
                j.node("continue_card")
            }) {
            j.node("nav_recent").click()
            j.node(first, 120_000)
        }
    }

    @Test fun historySave() {
        val metrics = listOf("HistoryActivate", "HistoryPosition", "HistoryFinalFlush", "HistoryReturn")
            .map { TraceSectionMetric(it) }
        benchmark.measureRepeated(j.pkg, metrics, compilation, iterations = samples, setupBlock = {
            startActivityAndWait()
            if (!j.exists("recent_list")) j.node("nav_recent").click()
            j.node(first, 120_000)
        }) {
            j.node(first).click()
            j.ready("image")
            j.node("image_back").click()
            j.node(first, 120_000)
        }
    }
}
