package com.poyal.yeobaek.rendering

import androidx.compose.foundation.lazy.LazyListState
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

interface TextBlockSource {
    val length: Long
    suspend fun block(start: Long): TextBlock
    suspend fun previous(end: Long): TextBlock
}

/** A measured item is identified by generation + source offset, never its sliding-window index. */
internal data class TextViewport(
    val block: TextBlock,
    val pixels: Int,
    val first: Int,
    val last: Int,
    val visibleStarts: List<Long>,
    val atEnd: Boolean,
    val remainingPx: Int? = if (atEnd) 0 else null,
) {
    val line get() = block.layout.getLineForVerticalPosition(pixels.toFloat())
    val anchor get() = block.start + block.layout.getLineStart(line)
    val fraction: Float get() {
        val top = block.layout.getLineTop(line)
        val height = block.layout.getLineBottom(line) - top
        return ((pixels - top) / height.coerceAtLeast(1f)).coerceIn(0f, 1f)
    }
}

internal class TextWindow(val generation: String, val blocks: List<TextBlock>) {
    val footerKey get() = "$generation:end"
    fun itemKey(block: TextBlock) = "$generation:${block.start}"

    /** A new data set can coexist with the previous layout until the next measure pass. */
    fun viewport(list: LazyListState): TextViewport? {
        val info = list.layoutInfo
        if (blocks.isEmpty() || info.visibleItemsInfo.isEmpty()) return null
        if (info.totalItemsCount !in blocks.size..blocks.size + 1) return null
        val visible = info.visibleItemsInfo.filterNot { it.index == blocks.size && it.key == footerKey }
        if (visible.any { blocks.getOrNull(it.index)?.let(::itemKey) != it.key }) return null
        val last = visible.lastOrNull()
        val bodyHeight = info.viewportEndOffset - info.afterContentPadding
        val atEnd = last == null || (last.index == blocks.lastIndex && last.offset + last.size <= bodyHeight)
        val first = list.firstVisibleItemIndex.coerceAtMost(blocks.lastIndex)
        val starts = visible.map { blocks[it.index].start }.ifEmpty { listOf(blocks.last().start) }
        if (atEnd && info.totalItemsCount == blocks.size + 1) {
            // Clamp the saved top line to the last text-only viewport while the footer scrolls in.
            var index = blocks.lastIndex
            var offset = blocks[index].layout.size.height - bodyHeight
            while (index > 0 && offset < 0) { index--; offset += blocks[index].layout.size.height }
            return TextViewport(blocks[index], offset.coerceAtLeast(0), first, blocks.lastIndex, starts, true)
        }
        return TextViewport(blocks[first], list.firstVisibleItemScrollOffset, first, last?.index ?: first,
            starts, atEnd || !list.canScrollForward,
            if (last != null && last.index == blocks.lastIndex && last.offset < bodyHeight)
                (last.offset + last.size - bodyHeight).coerceAtLeast(0) else null)
    }

    /** Caller owns a single prefetch coroutine and cancels it on seek/layout/book changes. */
    suspend fun prefetch(source: TextBlockSource, current: () -> TextViewport?, isCurrent: () -> Boolean): TextWindow? {
        val initial = current() ?: return null
        val backward = initial.first <= 2 && blocks.first().start > 0
        // A short window can approach both edges at once. Fill the nearer edge
        // first so a forward prefetch cannot strand the reader at the top.
        val forward = initial.last >= blocks.lastIndex - 2 && blocks.last().end < source.length &&
            (!backward || blocks.lastIndex - initial.last < initial.first)
        if (!forward && !backward) return null
        val more = mutableListOf<TextBlock>()
        if (forward) {
            var end = blocks.last().end
            repeat(4) { if (end < source.length) { val block = source.block(end); more += block; end = block.end } }
        } else {
            var start = blocks.first().start
            repeat(4) { if (start > 0) { val block = source.previous(start); more.add(0, block); start = block.start } }
        }
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) return null
        // Disk IO and measurement suspend. The thumb/fling may have crossed the window
        // since the request began; trimming against initial.first can evict visible text.
        val latest = current() ?: return null
        val combined = if (forward) blocks + more else more + blocks
        val first = combined.indexOfFirst { it.start == latest.visibleStarts.first() }
        val last = combined.indexOfFirst { it.start == latest.visibleStarts.last() }
        if (first < 0 || last < first) return null
        // After a seek, uncached predecessors can be single-line blocks. If the
        // viewport fills the retention limit, keeping only the visible blocks
        // discards every prefetch and creates a false document boundary. Reserve
        // four blocks on each side even when more than 24 blocks fit on screen.
        val capacity = maxOf(24, last - first + 1 + 8)
        val maxStart = (combined.size - capacity).coerceAtLeast(0)
        val preferred = if (forward) minOf(maxStart, (first - 4).coerceAtLeast(0))
            else (last + 5 - capacity).coerceAtLeast(0)
        val start = preferred.coerceIn((last - capacity + 1).coerceAtLeast(0), minOf(first, maxStart))
        val retained = combined.subList(start, minOf(combined.size, start + capacity)).toList()
        return if (retained == blocks) null else TextWindow(generation, retained)
    }
}
