package com.poyal.yeobaek.e2e

import android.content.Intent
import android.os.Build
import android.provider.DocumentsContract
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.Until
import com.poyal.yeobaek.testing.JourneyDevice
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import java.io.File
import java.security.MessageDigest
import java.util.regex.Pattern

/** Every method starts with fresh, private bytes and a real DocumentsUI tree grant.
 * All postconditions use the provider's disk or the visible UI, never the app's database.
 */
abstract class LibraryScenario {
    protected val j = JourneyDevice()
    protected val device = j.device
    private val context = j.instrumentation.context
    protected val storage = LibraryProvider.storage(context)
    protected val root = File(storage, "ShelfQA")
    protected val box = File(storage, "BoxQA")
    protected val books = File(root, "Books")
    protected val dest = File(root, "Dest")
    protected val one = File(books, "01.txt")
    protected val two = File(books, "02.txt")
    protected val ten = File(books, "10.txt")
    protected val original = mutableMapOf<String, String>()
    private val config = Configurator.getInstance()
    private val idle = config.waitForIdleTimeout
    private var pickerPackage: String? = null

    @get:Rule val evidence = object : TestWatcher() {
        override fun failed(e: Throwable?, description: Description) {
            j.capture("failure-${description.methodName}")
        }
    }

    @Before fun seed() {
        config.waitForIdleTimeout = 250
        LibraryProvider.fault = null
        check(storage.canonicalFile == storage && storage.parentFile == context.filesDir.canonicalFile)
        check(storage.deleteRecursively())
        for (folder in listOf(books, dest, box)) check(folder.mkdirs())
        one.writeText("FIRST\n")
        two.writeText("SECOND BOOK\n".repeat(4))
        ten.writeText("TEN\n")
        File(books, "notes.dat").writeText("other")
        for ((i, f) in listOf(two, one, ten).withIndex()) check(f.setLastModified(1_700_000_000_000L + i * 60000))
        for (f in books.listFiles()!!) original[f.name] = hash(f)
        j.reset()
        if (Build.VERSION.SDK_INT == 30) {
            // Make this test package visible to Android 11's DocumentsUI after its data reset.
            // Only the picker sees the synthetic root. The app still needs a real tree selection.
            val picker = requireNotNull(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .resolveActivity(context.packageManager)).packageName
            pickerPackage = picker
            context.grantUriPermission(picker, DocumentsContract.buildDocumentUri(LibraryProvider.AUTHORITY, root.name),
                Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.contentResolver.notifyChange(DocumentsContract.buildRootsUri(LibraryProvider.AUTHORITY), null)
        pick(root)
    }

    @After fun reset() {
        pickerPackage?.let { picker ->
            context.revokeUriPermission(picker, DocumentsContract.buildDocumentUri(LibraryProvider.AUTHORITY, root.name),
                Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        LibraryProvider.fault = null
        config.waitForIdleTimeout = idle
        device.unfreezeRotation()
    }

    protected fun hash(f: File) = MessageDigest.getInstance("SHA-256")
        .digest(f.readBytes()).joinToString("") { "%02x".format(it) }
    protected fun tap(tag: String) {
        j.await("Unable to tap $tag") {
            val node = device.findObject(By.res(tag)) ?: return@await false
            if (!node.isEnabled) return@await false
            node.click()
            true
        }
        device.waitForIdle()
    }
    // A destination sheet or progress dialog may temporarily hide the entire list.
    // Check absence only after the owning screen has returned.
    protected fun gone(tag: String) = j.await("Still visible: $tag") {
        val ready = when {
            tag.startsWith("bin_") -> j.exists("empty_trash")
            tag.startsWith("file_") || tag == "folder_Books" -> j.exists("library_list")
            else -> true
        }
        ready && !j.exists(tag)
    }
    protected fun back() { device.pressBack(); device.waitForIdle() }
    protected fun home() { tap("nav_folder"); j.node("home_trash") }
    protected fun pick(tree: File, action: String = "connect_folder") {
        tap(action)
        val picker = By.pkg(Pattern.compile("com\\.(google\\.android|android)\\.documentsui"))
        check(device.wait(Until.hasObject(picker), 30_000)) { "DocumentsUI did not open" }
        // API 30 can restore the current root without its selection bar. Navigate away
        // and back in the picker, without granting the intermediate root.
        if (Build.VERSION.SDK_INT == 30 && action != "connect_folder" && tree == root) {
            chooseRoot(box, picker)
            check(device.wait(Until.hasObject(By.res(Pattern.compile(".*:id/breadcrumb_text")).text(box.name)), 10_000))
        }
        chooseRoot(tree, picker)
        j.confirmTree()
        if (tree == root) j.node("folder_Books")
    }

    private fun chooseRoot(tree: File, picker: androidx.test.uiautomator.BySelector) {
        // DocumentsUI replaces the toolbar once it loads persisted roots. An early tap can be lost.
        val show = By.desc(Pattern.compile("Show roots|표시 위치"))
        // A previously used tree can already be the breadcrumb. Select the drawer
        // entry explicitly so DocumentsUI refreshes its grant action on reconnect.
        val title = By.text(tree.name).apply { if (Build.VERSION.SDK_INT == 30) res("android:id/title") }
        j.await("Missing SAF root ${tree.name}") {
            if (!device.hasObject(title)) {
                val button = device.findObject(show)
                if (button != null) button.click()
                else if (device.hasObject(picker)) {
                    // The API 30 picker can omit its drawer icon while keeping the edge gesture.
                    val y = device.displayHeight / 2
                    device.swipe(2, y, device.displayWidth * 3 / 4, y, 35)
                }
            }
            device.wait(Until.hasObject(title), 2000)
        }
        j.await("Unable to choose ${tree.name}") {
            val row = device.findObject(title) ?: return@await false
            row.click()
            true
        }
        device.waitForIdle()
    }
    protected fun enter() { tap("folder_Books"); j.node("file_02.txt") }
    protected fun target(folder: String = "Dest") {
        tap("target_ShelfQA")
        if (folder.isNotEmpty()) tap("target_$folder")
    }
    protected fun apply() {
        j.await("Destination never became writable") { j.node("target_apply").isEnabled }
        tap("target_apply")
    }
}

class LibraryJourneyTest : LibraryScenario() {
    private fun same(f: File, name: String = f.name) = assertEquals(f.path, original.getValue(name), hash(f))
    private fun intact() {
        assertEquals(original.keys, books.list()!!.toSet())
        for (f in books.listFiles()!!) same(f)
    }
    private fun add() { home(); pick(box, "add_root") }
    private fun manage() { home(); tap("root_ShelfQA_more"); tap("manage_ShelfQA_more") }
    private fun disconnect() {
        manage(); tap("disconnect"); tap("disconnect_confirm")
        gone("manage_ShelfQA"); j.node("add_start_folder"); back()
    }
    private fun restart() {
        val old = j.shell("pidof ${j.pkg}")
        assertTrue(old.isNotBlank())
        j.shell("am force-stop ${j.pkg}")
        j.await("Process survived force-stop") { j.shell("pidof ${j.pkg}").isBlank() }
        j.launch()
        val now = j.shell("pidof ${j.pkg}")
        check(now.isNotBlank() && old != now)
        File(j.out, "library-pids.txt").appendText("$old -> $now\n")
    }
    private fun option(tag: String) {
        tap("folder_options"); j.click(tag); back(); gone(tag)
    }
    private fun read(name: String = "01.txt") {
        j.open(name, "reader"); j.node("reading_end_next"); j.close("reader")
        j.node("file_$name")
    }
    private fun fold() { enter(); read(); option("fold_completed"); j.node("completed_group"); gone("file_01.txt") }
    private fun search(value: String) { j.node("folder_search").text = value; device.waitForIdle() }
    private fun sort(label: String) { tap("folder_sort"); j.text(label).click(); device.waitForIdle() }
    private fun ordered(vararg names: String) {
        j.await("Wrong order: ${names.toList()}") {
            names.map { j.node("file_$it.txt").visibleBounds.top }.zipWithNext().all { it.first < it.second }
        }
    }
    private fun fileMenu(name: String = "01.txt") = tap("file_info_$name")
    private fun dirMenu() = tap("folder_menu_Books")
    private fun edit(name: String) {
        j.node("entry_name").text = name
        j.click("edit_apply")
    }
    private fun create(name: String) {
        tap("folder_options"); j.click("new_folder"); edit(name)
    }
    private fun rename(name: String = "Changed") { j.click("rename_item"); edit(name) }
    private fun move() { j.click("move_item"); j.node("target_ShelfQA") }
    private fun cross() {
        add(); home(); tap("root_ShelfQA"); enter(); fileMenu(); move(); tap("target_BoxQA")
    }
    private fun remove() { j.click("trash_item"); tap("trash_confirm") }
    private fun trashFile() {
        enter(); fileMenu(); remove()
        j.await("Trashed file still present") { !one.exists() && j.exists("file_02.txt") && !j.exists("file_01.txt") }
    }
    private fun bin(name: String = "01.txt") { home(); tap("home_trash"); tap("bin_$name") }
    private fun purge() { j.click("purge"); tap("purge_confirm") }
    private fun bucket() = root.listFiles()!!.single { it.name.startsWith("여백 휴지통 ") }
    private fun selectBoth() { tap("select_files"); tap("file_01.txt"); tap("file_02.txt"); j.text("2개 선택") }
    private fun completeCopy() { cross(); apply(); j.node("original_apply"); same(File(box, one.name)) }

    @Test fun singleTreeLaunchesDirectly() { restart(); enter(); intact() }
    @Test fun multipleTreesLaunchAtOverview() {
        add(); restart(); j.node("root_ShelfQA"); tap("root_BoxQA"); j.node("folder_refresh"); gone("folder_Books")
    }
    @Test fun repeatedTreeHasOneRow() {
        home(); pick(root, "add_root"); home(); j.node("root_ShelfQA")
        assertEquals(1, device.findObjects(By.res("root_ShelfQA")).size)
    }
    @Test fun cancelAddingTreeRetainsFirst() {
        home(); tap("add_root")
        check(device.wait(Until.hasObject(By.pkg("com.android.documentsui")), 10000))
        back(); j.node("root_ShelfQA"); assertFalse(j.exists("root_BoxQA")); intact()
    }
    @Test fun cancelDisconnectDoesNotRevoke() {
        manage(); j.click("disconnect"); tap("file_cancel"); j.node("root_open")
        restart(); enter(); intact()
    }
    @Test fun disconnectLastLeavesBooksOnDisk() {
        disconnect(); restart(); j.node("connect_folder"); intact()
    }
    @Test fun disconnectOneKeepsOtherAtStartup() {
        add(); disconnect(); restart(); j.node("folder_refresh"); gone("folder_Books")
        home(); j.node("root_BoxQA"); gone("root_ShelfQA")
    }
    @Test fun reconnectTreeWithoutDuplicate() {
        manage(); pick(root, "root_reconnect"); home()
        assertEquals(1, device.findObjects(By.res("root_ShelfQA")).size)
    }
    @Test fun offlineTreeDoesNotBlockAnother() {
        add(); LibraryProvider.fault = "offline"; restart(); tap("root_BoxQA")
        j.node("folder_refresh"); create("Works"); j.node("folder_Works"); assertTrue(File(box, "Works").isDirectory)
    }
    @Test fun favoriteFromFolderOpensAfterRestart() {
        enter(); tap("folder_favorite"); restart(); home(); tap("favorite_Books"); j.node("file_01.txt")
    }
    @Test fun favoriteFromMenuCanBeRemoved() {
        dirMenu(); j.click("favorite_item"); home(); tap("favorite_Books_more")
        j.text("즐겨찾기 해제").click(); gone("favorite_Books"); intact()
    }
    @Test fun favoriteFollowsRename() {
        dirMenu(); j.click("favorite_item"); dirMenu(); rename()
        j.node("folder_Changed"); home(); tap("favorite_Changed"); j.node("file_01.txt")
    }
    @Test fun favoriteFollowsMove() {
        enter(); tap("folder_favorite"); tap("folder_up"); dirMenu(); move(); target(); apply()
        gone("folder_Books"); home(); tap("favorite_Books"); j.node("file_01.txt"); same(File(dest, "Books/01.txt"))
    }
    @Test fun favoriteRestoredWithDirectory() {
        dirMenu(); j.click("favorite_item"); dirMenu(); remove(); gone("folder_Books")
        home(); gone("favorite_Books"); tap("home_trash"); tap("bin_Books"); j.click("restore")
        j.await("Restored folder missing") { books.isDirectory && j.exists("empty_trash") && !j.node("empty_trash").isEnabled }
        j.click("page_back"); tap("favorite_Books"); j.node("file_02.txt"); intact()
    }

    @Test fun naturalOrderAfterChangingSort() {
        enter(); sort("큰 파일순"); ordered("02","01","10"); sort("이름순"); ordered("01","02","10")
    }
    @Test fun modifiedTimeNewestFirst() { enter(); sort("최신순"); ordered("10","01","02") }
    @Test fun sizeSurvivesProcessDeath() { enter(); sort("큰 파일순"); ordered("02","01","10"); restart(); enter(); ordered("02","01","10") }
    @Test fun sortingIsLocalToEachFolder() {
        for (f in books.listFiles()!!) f.copyTo(File(dest, f.name))
        enter(); sort("큰 파일순"); ordered("02","01","10"); tap("folder_up"); tap("folder_Dest"); ordered("01","02","10")
        tap("folder_up"); enter(); ordered("02","01","10")
    }
    @Test fun searchPreservesSort() {
        enter(); sort("최신순"); search("1"); gone("file_02.txt"); ordered("10","01")
        search(""); ordered("10","01","02")
    }
    @Test fun foldedEpisodesExpandInOrder() {
        fold(); j.text("다 읽은 회차 1개"); tap("completed_group"); ordered("01","02","10")
        tap("completed_group"); gone("file_01.txt")
    }
    @Test fun searchShowsFoldedAndClearingRestoresGroup() {
        fold(); search("01"); j.node("file_01.txt"); gone("completed_group")
        search(""); j.node("completed_group"); gone("file_01.txt")
    }
    @Test fun selectAllExcludesFoldedAndHidden() {
        fold(); tap("select_files"); tap("select_all"); j.text("2개 선택"); tap("trash_selection"); tap("trash_confirm")
        j.await("Selected books were not both trashed") { !two.exists() && !ten.exists() && j.exists("completed_group") }
        gone("file_02.txt"); gone("file_10.txt"); same(one); same(File(books,"notes.dat"))
    }
    @Test fun expandedSelectAllIncludesCompleted() {
        fold(); tap("completed_group"); tap("select_files"); tap("select_all"); j.text("3개 선택")
        tap("select_all"); assertFalse(j.node("move_selection").isEnabled); intact()
    }
    @Test fun filterChangeClearsSelection() {
        enter(); selectBoth(); search("10"); gone("file_01.txt"); j.text("0개 선택")
        tap("select_all"); j.text("1개 선택"); intact()
    }
    @Test fun foldedNextBookStillOpensInOrder() {
        enter(); read("02.txt"); option("fold_completed"); gone("file_02.txt")
        j.open(one.name, "reader"); j.text("02.txt"); j.click("reading_end_next")
        j.await("Next episode skipped") { j.node("reading_end_filename").text == "10.txt" }
    }
    @Test fun foldSettingSurvivesRestart() { fold(); restart(); enter(); j.node("completed_group"); gone("file_01.txt") }
    @Test fun foldSettingCanBeDisabled() { fold(); option("fold_completed"); gone("completed_group"); ordered("01","02","10") }
    @Test fun allFilesToggleIsLocal() {
        enter(); option("show_all"); j.node("file_notes.dat"); tap("folder_up"); enter(); gone("file_notes.dat")
    }

    @Test fun createFolderWithKoreanAndSpaces() {
        create("새 작품"); tap("folder_새 작품"); j.text("아직 책이 없어요."); assertTrue(File(root,"새 작품").isDirectory)
    }
    @Test fun duplicateNameNeverOverwrites() {
        create("books"); j.text("같은 이름의 항목이 있습니다. 다른 이름을 입력해 주세요."); intact()
        assertFalse(File(root,"books").exists())
    }
    @Test fun rejectBlankAndPathNames() {
        tap("folder_options"); j.click("new_folder")
        j.node("entry_name").text = "  "; assertFalse(j.node("edit_apply").isEnabled)
        val message = "앞뒤 공백, 경로 기호, 빈 이름은 사용할 수 없습니다."
        edit("../escape"); j.text(message); assertFalse(File(storage,"escape").exists())
        j.node("entry_name").text = "Fixed"
        j.await("Stale validation error") { !device.hasObject(By.text(message)) }
        tap("edit_apply"); j.node("folder_Fixed")
        assertTrue(File(root, "Fixed").isDirectory)
        intact()
    }
    @Test fun renameKeepsExtensionAndContents() {
        enter(); fileMenu(); rename("제 1권"); j.node("file_제 1권.txt")
        same(File(books,"제 1권.txt"),one.name); assertFalse(one.exists())
    }
    @Test fun cancelRenameRetainsOriginal() {
        enter(); fileMenu(); j.click("rename_item"); j.node("entry_name").text = "Lost"
        tap("edit_cancel"); gone("entry_name"); intact()
    }
    @Test fun changeNameRetainsReadingStatus() {
        enter(); read(); fileMenu(); rename(); j.node("file_Changed.txt")
        option("fold_completed"); j.node("completed_group"); gone("file_Changed.txt"); same(File(books,"Changed.txt"),one.name)
    }
    @Test fun nativeMoveOnlyChangesSelectedFile() {
        enter(); fileMenu(); move(); target(); apply(); j.node("file_02.txt"); gone("file_01.txt")
        same(File(dest, one.name)); same(two); same(ten); assertFalse(one.exists())
    }
    @Test fun movingMultipleFilesPreservesHashes() {
        enter(); selectBoth(); tap("move_selection"); target(); apply(); j.node("file_10.txt"); gone("file_02.txt")
        same(File(dest, one.name)); same(File(dest,two.name)); same(ten); assertFalse(one.exists() || two.exists())
    }
    @Test fun sameFolderIsNotATarget() {
        enter(); fileMenu(); move(); target("Books"); j.text("같은 폴더로 이동할 수 없습니다.")
        assertFalse(j.node("target_apply").isEnabled); intact()
    }
    @Test fun cannotMoveFolderIntoItself() {
        dirMenu(); move(); target(""); j.text("이동 대상 폴더입니다"); tap("target_Books")
        j.node("target_Dest"); assertFalse(j.node("target_apply").isEnabled); intact()
    }
    @Test fun moveToNewFolder() {
        enter(); fileMenu(); move(); target(); tap("target_new"); edit("Sorted"); tap("target_Sorted"); apply()
        j.node("file_02.txt"); gone("file_01.txt"); same(File(dest,"Sorted/01.txt")); same(two)
    }
    @Test fun collisionSkipKeepsBothFiles() {
        val other = File(dest, one.name); other.writeText("previous")
        enter(); fileMenu(); move(); target(); apply(); j.click("move_skip")
        j.text("0개 완료 · 1개 보류"); intact(); assertEquals("previous",other.readText())
    }
    @Test fun retryUsesNextFreeSuffix() {
        File(dest, one.name).writeText("previous"); File(dest,"01 (1).txt").writeText("occupied")
        enter(); fileMenu(); move(); target(); apply(); j.click("move_retry")
        j.click("original_later"); same(File(dest,"01 (2).txt"),one.name)
        intact(); assertEquals("previous",File(dest,one.name).readText()); assertEquals("occupied",File(dest,"01 (1).txt").readText())
    }
    @Test fun partialFailureDoesNotUndoOrRepeatSuccess() {
        enter(); selectBoth(); tap("move_selection"); target()
        LibraryProvider.fault = "partial"; apply(); j.text("1개 완료 · 1개 보류")
        same(File(dest,one.name)); same(two); assertFalse(one.exists() || File(dest,two.name).exists())
        LibraryProvider.fault = null; tap("files_done"); fileMenu(two.name); move(); target(); apply()
        gone("file_02.txt"); same(File(dest,two.name)); assertEquals(2, dest.list()!!.size)
    }
    @Test fun differentTreeDeferralKeepsBoth() {
        completeCopy(); j.click("original_later"); restart(); intact(); same(File(box,one.name))
    }
    @Test fun differentTreeDeleteNeedsConfirmation() {
        completeCopy(); j.click("delete_original"); j.click("original_apply"); tap("file_cancel"); intact()
        j.click("original_apply"); tap("delete_original_confirm"); gone("file_01.txt")
        assertFalse(one.exists()); same(File(box,one.name)); same(two)
    }
    @Test fun changedDestinationBlocksOriginalDelete() {
        completeCopy(); File(box,one.name).writeText("BROKE\n")
        j.click("delete_original"); j.click("original_apply"); tap("delete_original_confirm")
        j.text("0개 완료 · 1개 보류"); intact(); assertEquals("BROKE\n", File(box,one.name).readText())
    }
    @Test fun storageFullKeepsOriginal() {
        cross(); LibraryProvider.fault = "full"; apply(); j.text("0개 완료 · 1개 보류"); intact()
        assertFalse(j.exists("original_apply"))
    }
    @Test fun readOnlyDirectoryBlocksCreation() {
        LibraryProvider.fault = "readonly"; create("Protected")
        j.text("이 위치에는 폴더를 만들 수 없습니다."); assertFalse(File(root,"Protected").exists())
    }
    @Test fun permissionRevokedDuringMove() {
        enter(); fileMenu(); move(); target(); LibraryProvider.fault = "denied"
        apply(); j.text("0개 완료 · 1개 보류"); intact(); assertTrue(dest.list()!!.isEmpty())
    }
    @Test fun moveUnsupportedFallsBackToVerifiedCopy() {
        enter(); fileMenu(); move(); target(); LibraryProvider.fault = "copy"; apply()
        j.click("original_later"); intact(); same(File(dest,one.name))
    }

    @Test fun cancelTrashLeavesAllBytes() {
        enter(); fileMenu(); j.click("trash_item"); tap("file_cancel"); gone("trash_confirm"); intact()
    }
    @Test fun restoreFileFromBin() {
        trashFile(); same(File(bucket(),one.name)); bin(); j.click("restore"); gone("bin_01.txt"); intact()
    }
    @Test fun restoreAfterNameCollisionPicksAlternateFolder() {
        trashFile(); one.writeText("unrelated"); bin(); j.click("restore"); tap("files_done"); target(); apply()
        gone("bin_01.txt"); assertEquals("unrelated",one.readText()); same(File(dest,one.name))
    }
    @Test fun cancelPurgeLeavesFileRestorable() {
        trashFile(); bin(); j.click("purge"); tap("file_cancel"); tap("bin_01.txt")
        same(File(bucket(),one.name)); j.click("restore"); gone("bin_01.txt"); intact()
    }
    @Test fun purgeOnlyRemovesChosenFile() {
        enter(); selectBoth(); tap("trash_selection"); tap("trash_confirm"); gone("file_02.txt")
        bin(); purge(); gone("bin_01.txt"); j.node("bin_02.txt"); same(File(bucket(),two.name)); same(ten)
    }
    @Test fun emptyBinLeavesUnselectedBooks() {
        enter(); selectBoth(); tap("trash_selection"); tap("trash_confirm"); gone("file_02.txt")
        home(); tap("home_trash"); tap("empty_trash"); tap("purge_confirm")
        j.await("Bin not emptied") { !j.node("empty_trash").isEnabled }
        same(ten); same(File(books,"notes.dat")); assertEquals(setOf("Books","Dest"),root.list()!!.toSet())
    }
    @Test fun unrelatedBucketEntryBlocksPurge() {
        trashFile(); val outsider = File(bucket(),"external.txt"); outsider.writeText("external")
        bin(); purge(); j.text("0개 완료 · 1개 보류")
        assertEquals("external",outsider.readText()); same(File(bucket(),one.name))
    }
    @Test fun newDescendantOfTrashedDirectoryBlocksPurge() {
        dirMenu(); remove()
        j.await("Directory was not trashed") { !books.exists() && j.exists("folder_Dest") && !j.exists("folder_Books") }
        val external = File(bucket(),"Books/new.txt")
        external.writeText("inserted after trash")
        bin("Books"); purge(); j.text("0개 완료 · 1개 보류")
        assertEquals("inserted after trash",external.readText())
        same(File(bucket(),"Books/01.txt"))
    }
    @Test fun copiedFileSurvivesPurgeOfOriginal() {
        completeCopy(); j.click("original_apply"); gone("file_01.txt")
        bin(); purge(); gone("bin_01.txt"); same(File(box,one.name)); assertFalse(one.exists())
    }

    @Test fun killDuringCopyKeepsSourceAndGrants() {
        cross(); LibraryProvider.fault = "stall"; apply()
        j.await("No active copy") { LibraryProvider.stalled }
        restart(); LibraryProvider.fault = null; intact(); tap("root_ShelfQA"); enter()
    }
    @Test fun restartAfterCopyBeforeChoiceDoesNotDelete() {
        completeCopy(); restart(); intact(); same(File(box,one.name)); j.node("root_BoxQA")
    }
    @Test fun trashedFileSurvivesRestartAndRestore() {
        trashFile(); restart(); bin(); j.click("restore"); gone("bin_01.txt"); intact()
    }
    @Test fun movedFolderRetainsSortAndFoldAfterDeath() {
        fold(); sort("최신순"); tap("folder_up"); dirMenu(); move(); target(); apply()
        gone("folder_Books"); restart(); tap("folder_Dest"); enter(); j.node("completed_group"); gone("file_01.txt")
        ordered("10","02"); same(File(dest,"Books/01.txt"))
    }
    @Test fun restoredFolderRetainsReadingRecord() {
        fold(); tap("folder_up"); dirMenu(); remove(); gone("folder_Books")
        bin("Books"); j.click("restore"); gone("bin_Books"); restart(); enter(); j.node("completed_group")
        gone("file_01.txt"); intact()
    }
    @Test fun renameFolderThenReopenRestoresPerFolderSort() {
        enter(); sort("최신순"); ordered("10","01","02")
        tap("folder_up"); dirMenu(); rename(); j.node("folder_Changed"); restart()
        tap("folder_Changed"); ordered("10","01","02")
    }
}
