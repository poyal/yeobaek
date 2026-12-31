package com.poyal.yeobaek.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.poyal.yeobaek.AppViewModel
import com.poyal.yeobaek.ReadingEnd

@Composable
internal fun ReadingEndFooter(vm: AppViewModel, token: String, modifier: Modifier = Modifier, visible: Boolean = true,
                             reserveSpace: Boolean = false, preload: Boolean = false) {
    val state by vm.ui.collectAsStateWithLifecycle()
    if (preload || visible) LifecycleResumeEffect(token) {
        vm.loadReadingEnd(token)
        onPauseOrDispose {}
    }
    ReadingEndFooter(state.readingEnd?.takeIf { it.token == token }, modifier, visible,
        next = { vm.readNext(token) }, retry = { vm.loadReadingEnd(token) }, reserveSpace = reserveSpace)
}

@Composable
internal fun ReadingEndFooter(end: ReadingEnd?, modifier: Modifier, visible: Boolean, next: () -> Unit, retry: () -> Unit, reserveSpace: Boolean = false) {
    // Measure before laying out the reader. Offscreen actions have no hit target or accessibility node.
    val placement = if (!visible && reserveSpace) Modifier.clearAndSetSemantics {}.layout { measurable, constraints ->
        val child = measurable.measure(constraints)
        layout(child.width, child.height) {}
    } else Modifier
    Column(modifier.then(placement).fillMaxWidth().background(LocalPaper.current.surface).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val label = when {
            end == null -> "다음 책 확인 중"
            end.opening -> "다음 책 여는 중"
            end.loading && !end.canOpen -> "다음 책 확인 중"
            end.error != null -> "다시 시도"
            end.next != null -> "다음 책으로"
            else -> "마지막입니다"
        }
        val detail = end?.error ?: end?.next?.name
        val enabled = visible && end != null && (end.canOpen || (!end.loading && !end.opening && end.error != null))
        val click = if (end?.error != null) retry else next
        val window = LocalWindowInfo.current.containerSize
        if (reserveSpace && window.width > window.height && window.height < with(LocalDensity.current) { 480.dp.roundToPx() }) {
            PaperButton("reading_end_next", Modifier.fillMaxWidth(), enabled = enabled, onClick = click) {
                Text(label)
                if (detail != null) {
                    Spacer(Modifier.width(12.dp))
                    Text(detail, Modifier.weight(1f, fill = false).testTag("reading_end_filename"),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        } else {
            if (detail != null || reserveSpace) Text(detail.orEmpty(),
                if (detail != null) Modifier.testTag("reading_end_filename") else Modifier.clearAndSetSemantics {},
                color = LocalPaper.current.muted, minLines = if (reserveSpace) 2 else 1, maxLines = 2, overflow = TextOverflow.Ellipsis)
            PaperButton(label, "reading_end_next", Modifier.fillMaxWidth(), enabled = enabled, onClick = click)
        }
    }
}
