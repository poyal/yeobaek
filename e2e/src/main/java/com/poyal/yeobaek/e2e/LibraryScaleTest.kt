package com.poyal.yeobaek.e2e

import android.os.SystemClock
import androidx.test.uiautomator.Direction
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** UI-observed latency includes DocumentsProvider IPC and UIAutomator. Use an isolated AVD. */
class LibraryScaleTest : LibraryScenario() {
    @Test fun browse100() = browse(100)
    @Test fun browse1000() = browse(1000)
    @Test fun browse5000() = browse(5000)
    @Test fun browse10000() = browse(10000)
    @Test fun move10() = moveFiles(10)
    @Test fun move100() = moveFiles(100)
    @Test fun move1000() = moveFiles(1000)

    private fun populate(count: Int) {
        check(File(books, "notes.dat").delete())
        for (i in 4..count) File(books,"Vol$i.txt").writeText(if (i == count) "Last".repeat(60) else "Vol $i")
        check(books.list()!!.size == count)
    }
    private fun measure(count: Int, action: String, block: () -> Unit) {
        val start = SystemClock.elapsedRealtimeNanos()
        block()
        val elapsed = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0
        File(j.out,"scale.ndjson").appendText(JSONObject().put("items",count).put("action",action)
            .put("ms",elapsed).toString() + "\n")
    }
    private fun browse(count: Int) {
        populate(count)
        enter(); tap("folder_up")
        val iterations = (j.args.getString("iterations") ?: "30").toInt()
        require(iterations > 0)
        repeat(iterations) {
            val row = j.node("folder_Books")
            measure(count,"first_row") { row.click(); j.node("file_01.txt",60_000) }
            tap("folder_up")
        }
        enter()
        j.open("01.txt","reader"); j.node("reading_end_next"); j.close("reader")
        tap("folder_options")
        measure(count,"fold") { j.click("fold_completed"); back(); j.node("completed_group"); gone("file_01.txt") }
        tap("folder_sort")
        measure(count,"sort") { j.text("큰 파일순").click(); j.node("file_Vol$count.txt") }
        measure(count,"search") {
            j.node("folder_search").text = "Vol$count"
            j.node("file_Vol$count.txt"); gone("file_02.txt")
        }
        j.node("folder_search").text = ""
        j.node("completed_group")
        tap("select_files")
        measure(count,"select") { tap("select_all"); j.text("${count-1}개 선택") }
        tap("exit_selection")
        j.shell("dumpsys gfxinfo ${j.pkg} reset")
        val list = j.node("library_list")
        repeat(6) { list.scroll(Direction.DOWN,.75f) }
        repeat(6) { list.scroll(Direction.UP,.75f) }
        File(j.out,"scale-$count-gfx.txt").writeText(j.shell("dumpsys gfxinfo ${j.pkg}"))
        File(j.out,"scale-$count-memory.txt").writeText(j.shell("dumpsys meminfo ${j.pkg}"))
    }
    private fun moveFiles(count: Int) {
        populate(count)
        val hashes = books.listFiles()!!.associate { it.name to hash(it) }
        enter(); tap("select_files"); tap("select_all"); j.text("${count}개 선택")
        tap("move_selection"); target()
        measure(count,"move") {
            apply()
            j.await("Batch incomplete", 1_800_000) {
                check(!j.exists("files_done")) { "Unexpected deferred items" }
                books.list()!!.isEmpty() && j.exists("folder_options") && !j.exists("file_01.txt")
            }
        }
        assertEquals(hashes, dest.listFiles()!!.associate { it.name to hash(it) })
    }
}
