package com.poyal.yeobaek

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.test.platform.app.InstrumentationRegistry
import com.poyal.yeobaek.data.AppTheme
import com.poyal.yeobaek.data.DocumentEntry
import com.poyal.yeobaek.data.FolderSource
import com.poyal.yeobaek.ui.ReadingEndFooter
import com.poyal.yeobaek.ui.YeobaekTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ReadingEndFooterTest {
    @get:Rule val ui = createComposeRule()
    @Test fun standaloneGrantSkipsAnUnavailableFolderFromAnotherProvider() {
        val folders = FolderSource(InstrumentationRegistry.getInstrumentation().targetContext.contentResolver)
        val previous = DocumentEntry("drive", "content://com.example.offline/tree/drive/document/drive",
            "이전 폴더", true, null, null, "")
        assertTrue(folders.parentPath("content://media/external/downloads/1", listOf(previous)).isEmpty())
    }
    @Test fun pagedFooterKeepsItsHeightWhileResolvingTheLastPage() {
        var state by mutableStateOf(ReadingEnd("test"))
        var visible by mutableStateOf(false)
        val longName = "문고본 다음 파일 이름 ".repeat(12) + ".cbz"
        val entry = DocumentEntry("next", "content://test/next", longName, false, null, null, "application/zip")
        ui.setContent { YeobaekTheme(AppTheme.LIGHT) {
            ReadingEndFooter(state, Modifier.testTag("end_area"), visible, {}, {}, reserveSpace = true)
        } }
        fun height() = ui.onNodeWithTag("end_area").fetchSemanticsNode().boundsInRoot.height
        val initial = height()
        ui.onNodeWithTag("reading_end_next").assertDoesNotExist()
        ui.runOnIdle { state = state.copy(loading = false, next = entry); visible = true }
        ui.onNodeWithText(longName).assertIsDisplayed()
        assertEquals("The filename must not resize the last image or repaginate the EPUB", initial, height(), 0f)
        ui.runOnIdle { state = state.copy(next = null) }
        ui.onNodeWithTag("reading_end_next").assertIsNotEnabled()
        assertEquals(initial, height(), 0f)
    }
    @Test fun loadingAndOpeningDisableTheNextAction() {
        var state by mutableStateOf<ReadingEnd?>(ReadingEnd("test"))
        var next = 0
        val entry = DocumentEntry("next", "content://test/next", "아주 긴 다음 파일의 이름을 표시하고 이동할 수 있는지 확인하는 문서.pdf", false, null, null, "application/pdf")
        ui.setContent { YeobaekTheme(AppTheme.LIGHT) { state?.let {
            ReadingEndFooter(it, Modifier, true, { next++ }, {})
        } } }
        ui.onNodeWithTag("reading_end_next").assertIsNotEnabled()
        ui.runOnIdle { state = ReadingEnd("test", loading = false, next = entry) }
        ui.onNodeWithText(entry.name).assertIsDisplayed()
        ui.runOnIdle { state = state!!.copy(loading = true) }
        ui.onNodeWithTag("reading_end_next").assertTextEquals("다음 책으로").performClick()
        ui.runOnIdle { assertEquals(1, next); state = state!!.copy(opening = true) }
        ui.onNodeWithTag("reading_end_next").assertTextEquals("다음 책 여는 중").assertIsNotEnabled()
    }
    @Test fun lastBookIsDisabledAndLookupFailureCanRetry() {
        var state by mutableStateOf(ReadingEnd("test", loading = false))
        var retries = 0
        ui.setContent { YeobaekTheme(AppTheme.DARK) { ReadingEndFooter(state, Modifier, true, {}, { retries++ }) } }
        ui.onNodeWithTag("reading_end_next").assertTextEquals("마지막입니다").assertIsNotEnabled()
        ui.runOnIdle { state = state.copy(error = "폴더 접근 권한을 확인해 주세요.") }
        ui.onNodeWithText("폴더 접근 권한을 확인해 주세요.").assertIsDisplayed()
        ui.onNodeWithTag("reading_end_next").assertTextEquals("다시 시도").performClick()
        ui.runOnIdle { assertEquals(1, retries) }
    }
}
