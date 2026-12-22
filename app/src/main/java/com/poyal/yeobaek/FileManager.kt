package com.poyal.yeobaek

import com.poyal.yeobaek.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal sealed interface FilePanel {
    data object Roots : FilePanel
    data object Trash : FilePanel
    data class Folder(val path: List<DocumentEntry>) : FilePanel
    data class Menu(val batch: FileBatch, val book: Book?) : FilePanel
    data class Edit(val path: List<DocumentEntry>, val item: DocumentEntry? = null, val back: Destination? = null,
        val error: String? = null, val draft: String? = null) : FilePanel
    data class Destination(val batch: FileBatch, val path: List<DocumentEntry> = emptyList(),
        val restore: TrashItem? = null) : FilePanel
    data class Busy(val title: String, val detail: String) : FilePanel
    data class Conflict(val transfer: Transfer, val entry: DocumentEntry, val proposed: String) : FilePanel
    data class Originals(val transfer: Transfer) : FilePanel
    data class Remove(val batch: FileBatch) : FilePanel
    data class Purge(val items: List<TrashItem>) : FilePanel
    data class Result(val title: String, val message: String, val back: FilePanel? = null) : FilePanel
}

internal data class Transfer(
    val to: FilePanel.Destination, val remaining: List<DocumentEntry> = to.batch.items,
    val done: Int = 0, val copies: List<VerifiedCopy> = emptyList(), val errors: List<String> = emptyList(),
)

/** Own the batch across rotations. Every write claims Busy synchronously, before launching IO. */
internal class FileManager(
    private val scope: CoroutineScope,
    val files: LibraryFiles,
    private val mutex: Mutex,
    private val message: (Exception) -> String,
    private val refresh: suspend () -> Unit,
) {
    val panel = MutableStateFlow<FilePanel?>(null)
    fun show(next: FilePanel?) {
        if (panel.value !is FilePanel.Busy) panel.value = next
    }

    private fun work(title: String, fallback: FilePanel? = null, run: suspend () -> FilePanel?) {
        if (panel.value is FilePanel.Busy) return
        panel.value = FilePanel.Busy(title, "")
        scope.launch {
            val next = try {
                mutex.withLock { withContext(Dispatchers.IO) { run() } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (fallback is FilePanel.Edit) fallback.copy(error = message(e))
                else FilePanel.Result("작업을 완료하지 못했습니다", message(e), fallback)
            }
            panel.value = next
            refresh()
        }
    }

    fun edit(form: FilePanel.Edit, name: String) = work("저장 중", form.copy(draft = name)) {
        if (form.item == null) files.create(form.path.last(), name)
        else files.rename(FileBatch(form.path, listOf(form.item)), name)
        form.back
    }

    fun move(transfer: Transfer, alternate: String? = null) = work("이동 중") {
        val batch = transfer.to.batch
        val path = transfer.to.path
        val copies = transfer.copies.toMutableList()
        val errors = transfer.errors.toMutableList()
        var done = transfer.done
        fun state(left: List<DocumentEntry>) = transfer.copy(remaining = left, done = done, copies = copies, errors = errors)
        for ((index, entry) in transfer.remaining.withIndex()) {
            panel.value = FilePanel.Busy("이동 중", "${done + copies.size + errors.size + 1} / ${batch.items.size} · ${entry.name}")
            try {
                val proposed = alternate.takeIf { index == 0 }
                val names = files.names(path.last())
                if (names.any { it.equals(proposed ?: entry.name, true) }) {
                    return@work FilePanel.Conflict(state(transfer.remaining.drop(index)), entry, alternateName(entry, names))
                }
                val copy = files.move(batch, entry, path, proposed)
                if (copy == null) done++ else copies += copy
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { errors += "${entry.name} · ${message(e)}" }
        }
        if (copies.isNotEmpty()) FilePanel.Originals(state(emptyList())) else result(done, errors)
    }

    fun skip(conflict: FilePanel.Conflict) {
        val transfer = conflict.transfer
        move(transfer.copy(remaining = transfer.remaining.drop(1),
            errors = transfer.errors + "${conflict.entry.name} · 건너뜀"))
    }

    private fun result(done: Int, errors: List<String>, back: FilePanel? = null): FilePanel? =
        if (errors.isEmpty()) back else FilePanel.Result("${done}개 완료 · ${errors.size}개 보류",
            errors.joinToString("\n"), back)

    private suspend fun <T> process(items: List<T>, name: (T) -> String, back: FilePanel? = null,
        done: Int = 0, errors: List<String> = emptyList(), operation: suspend (T) -> Unit): FilePanel? {
        val failed = errors.toMutableList()
        var successes = done
        for ((index, item) in items.withIndex()) {
            panel.value = FilePanel.Busy("처리 중", "${index + 1} / ${items.size} · ${name(item)}")
            try {
                operation(item)
                successes++
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { failed += "${name(item)} · ${message(e)}" }
        }
        return result(successes, failed, back)
    }

    fun finish(transfer: Transfer, delete: Boolean) = work("복사본 재확인 중") {
        process(transfer.copies, { it.source.name }, done = transfer.done, errors = transfer.errors) {
            files.finishCopy(transfer.to.batch, it, delete)
        }
    }

    fun trash(batch: FileBatch) = work("휴지통으로 이동 중") {
        process(batch.items, { it.name }) { files.trash(batch, it) }
    }

    fun restore(item: TrashItem, path: List<DocumentEntry>? = null) = work("복원 중", FilePanel.Trash) {
        try {
            files.restore(item, path ?: item.parent.path)
            FilePanel.Trash
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            val choose = FilePanel.Destination(FileBatch(listOf(item.bucket), listOf(item.original)), restore = item)
            FilePanel.Result("복원할 폴더를 선택해 주세요", message(e), choose)
        }
    }

    fun purge(items: List<TrashItem>) = work("영구 삭제 중", FilePanel.Trash) {
        process(items, { it.original.name }, FilePanel.Trash) { files.purge(it) }
    }
}
