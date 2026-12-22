@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.poyal.yeobaek.ui

import androidx.core.net.toUri
import android.provider.DocumentsContract
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.poyal.yeobaek.*
import com.poyal.yeobaek.data.*
import com.poyal.yeobaek.drive.PREFIX
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun rootCaption(root: LibraryRoot): String {
    val uri = root.tree.toUri()
    return if (uri.authority == "com.android.externalstorage.documents")
        DocumentsContract.getTreeDocumentId(uri).replace("primary:", "내장 저장소 / ").replace(":", " / ")
    else uri.authority.orEmpty()
}

private fun List<DocumentEntry>.location(): String {
    val root = firstOrNull() ?: return ""
    val caption = rootCaption(LibraryRoot(treeUri(root), root.name))
    return (listOf(if (caption.endsWith("/" + root.name) || caption.endsWith("/ " + root.name)) caption
        else "$caption / ${root.name}") + drop(1).map { it.name }).joinToString(" / ")
}
private fun List<DocumentEntry>.summary() = first().name + if (size > 1) " 외 ${size - 1}개" else ""
private fun amount(bytes: Long?): String = when {
    bytes == null -> "용량 미상"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> "%.1f MB".format(bytes / 1048576.0)
}
private fun List<TrashItem>.total() = amount(if (any { it.bytes == null }) null else sumOf { it.bytes!! })

@Composable internal fun CompletionSetting(vm: AppViewModel) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    // The page keeps saveable state across navigation. A draft belongs only to this visit.
    val draft = remember(vm) {
        Saver<String, String>(save = { text -> text.takeIf { vm.ui.value.screen == "general_settings" } },
            restore = { it })
    }
    var value by rememberSaveable(settings.completionPx, stateSaver = draft) {
        mutableStateOf(settings.completionPx.toString())
    }
    val parsed = value.toIntOrNull()?.takeIf { it >= 0 }
    SettingsSection("읽기", Icons.Outlined.MenuBook) {
        Text("완독으로 인정할 남은 거리", fontWeight = FontWeight.Medium)
        Small("이미지 · TXT · PDF · EPUB 스크롤 공통")
        OutlinedTextField(value, { value = it }, Modifier.fillMaxWidth().testTag("completion_px"),
            suffix = { Text("px") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            isError = parsed == null)
        Small(if (parsed == null) "0 이상의 정수를 입력해 주세요." else
            "본문이 ${parsed}px 이하로 남으면 100%로 표시합니다. 0px이면 끝까지 읽어야 합니다. 이어 읽기는 실제 위치에서 시작합니다.")
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PaperButton("기본값", "completion_default", Modifier.weight(1f), outlined = true) { value = "100" }
            PaperButton("적용", "completion_apply", Modifier.weight(1f), enabled = parsed != null && parsed != settings.completionPx) {
                parsed?.let(vm::setCompletionPx)
            }
        }
    }
}

@Composable internal fun LibraryLink(name: String, detail: String, tag: String, favorite: Boolean,
    open: () -> Unit, menu: () -> Unit) {
    val p = LocalPaper.current
    Surface(onClick = open, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag(tag),
        color = p.alt, shape = RoundedCornerShape(6.dp)) {
        Row(Modifier.heightIn(min = 66.dp).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (favorite) Icons.Outlined.Star else Icons.Outlined.FolderOpen, null, tint = p.accent)
            Column(Modifier.weight(1f).padding(12.dp)) {
                Text(name, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                if (detail.isNotEmpty()) Small(detail)
            }
            Box {
                var expanded by remember { mutableStateOf(false) }
                Tool(Icons.Outlined.MoreVert, "$name 더보기", "${tag}_more") {
                    if (favorite) expanded = true else menu()
                }
                DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                    DropdownMenuItem(text = { Text("즐겨찾기 해제") }, onClick = { expanded = false; menu() })
                }
            }
        }
    }
}

@Composable private fun ToggleLine(text: String, tag: String, checked: Boolean, action: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = action)
        .testTag(tag).heightIn(min = 54.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f).padding(end = 12.dp))
        Switch(checked, onCheckedChange = null)
    }
}

@Composable private fun Sheet(close: () -> Unit, body: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = LocalPaper.current.raised, contentColor = LocalPaper.current.ink,
        modifier = Modifier.semantics { testTagsAsResourceId = true }) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
            .padding(start = 22.dp, end = 22.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = body)
    }
}

@Composable private fun FilePage(title: String, back: () -> Unit, body: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }, color = LocalPaper.current.surface,
            contentColor = LocalPaper.current.ink) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                PageHeader(title, back)
                Column(Modifier.fillMaxWidth().weight(1f).padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = body)
            }
        }
    }
}

@Composable private fun Confirm(title: String, detail: String, label: String, tag: String,
    close: () -> Unit, apply: () -> Unit) {
    AlertDialog(onDismissRequest = close, modifier = Modifier.semantics { testTagsAsResourceId = true }, title = { Text(title) },
        text = { Text(detail, Modifier.verticalScroll(rememberScrollState())) },
        dismissButton = { PaperButton("취소", "file_cancel", outlined = true, onClick = close) },
        confirmButton = { PaperButton(label, tag, destructive = true, onClick = apply) })
}

@Composable internal fun FilePanels(vm: AppViewModel, app: AppPreferences,
    addRoot: () -> Unit, reconnect: (LibraryRoot) -> Unit) {
    val manager = vm.fileManager
    val current by manager.panel.collectAsStateWithLifecycle()
    val close = { manager.show(null) }
    when (val panel = current) {
        null -> Unit
        FilePanel.Roots -> RootManager(vm, app.library.roots, addRoot, reconnect, close)
        FilePanel.Trash -> TrashPage(manager, app.library.trash, close)
        is FilePanel.Folder -> Sheet(close) {
            val folder = panel.path.last()
            val settings by vm.settings.collectAsStateWithLifecycle()
            val ui by vm.ui.collectAsStateWithLifecycle()
            Heading(folder.name)
            Small("이 폴더에만 적용됩니다.")
            Rule()
            ToggleLine("다 읽은 회차 접기", "fold_completed",
                settings.foldCompleted[vm.entryKey(folder.uri)] == true, vm::foldCompleted)
            Small("완독한 책과 한 권으로 읽는 이미지 폴더를 한 줄로 모읍니다.")
            Rule()
            ToggleLine("모든 파일 보기", "show_all", ui.showAll) { vm.showAll() }
            if (!folder.uri.startsWith(PREFIX)) {
                WriteAccess(manager, folder) {
                    PaperButton("새 폴더 만들기", "new_folder", Modifier.fillMaxWidth(), outlined = true) {
                        manager.show(FilePanel.Edit(panel.path))
                    }
                }
            }
        }
        is FilePanel.Menu -> Sheet(close) {
            val batch = panel.batch
            val item = batch.items.single()
            Heading(item.name)
            if (!item.directory) {
                Small(fileMetadata(item))
                SettingsRow(Icons.Outlined.Info, "파일 정보", "", "file_info_${item.name}_info") { close(); vm.info(item) }
            } else {
                val favorite = app.library.favorites.any { vm.entryKey(it.path.last().uri) == vm.entryKey(item.uri) }
                SettingsRow(Icons.Outlined.Star, if (favorite) "즐겨찾기 해제" else "즐겨찾기 추가", "", "favorite_item") {
                    vm.favorite(batch.parent + item)
                    close()
                }
            }
            panel.book?.let { book ->
                SettingsRow(Icons.Outlined.Schedule, "독서 기록 관리", "", "file_info_${item.name}_records") {
                    close()
                    vm.sheet("forget:${book.id}")
                }
            }
            Rule()
            WriteAccess(manager, item) {
                SettingsRow(Icons.Outlined.Edit, "이름 변경", "", "rename_item") { manager.show(FilePanel.Edit(batch.parent, item)) }
                SettingsRow(Icons.Outlined.FolderOpen, "이동", "", "move_item") { manager.show(FilePanel.Destination(batch)) }
                PaperButton("휴지통으로", "trash_item", Modifier.fillMaxWidth(), outlined = true, destructive = true) {
                    manager.show(FilePanel.Remove(batch))
                }
            }
        }
        is FilePanel.Edit -> NameEditor(manager, panel)
        is FilePanel.Destination -> DestinationPage(manager, panel)
        is FilePanel.Busy -> AlertDialog(onDismissRequest = {}, title = { Text(panel.title) },
            text = { Column { Small(panel.detail); LinearProgressIndicator(Modifier.fillMaxWidth()) } }, confirmButton = {})
        is FilePanel.Result -> AlertDialog(onDismissRequest = close,
            modifier = Modifier.semantics { testTagsAsResourceId = true }, title = { Text(panel.title) },
            text = { Text(panel.message, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { PaperButton(if (panel.back is FilePanel.Destination) "폴더 선택" else "확인", "files_done") {
                manager.show(panel.back)
            } })
        is FilePanel.Remove -> Confirm("휴지통으로 이동할까요?",
            panel.batch.items.summary() + "\n" + panel.batch.parent.location() +
                (if (panel.batch.items.any { it.directory }) "\n폴더 안의 모든 항목을 포함합니다." else "") +
                "\n직접 비우기 전까지 원래 저장소의 공간을 사용합니다.", "휴지통으로", "trash_confirm", close) {
            manager.trash(panel.batch)
        }
        is FilePanel.Purge -> Confirm("영구 삭제할까요?",
            "${panel.items.size}개 · ${panel.items.total()}\n" + panel.items.joinToString("\n") {
                it.parent.path.location() + " / " + it.original.name + if (it.original.directory) " (하위 항목 포함)" else ""
            } + "\n여백에서 복원할 수 없습니다. 다른 저장소에 옮긴 사본은 유지됩니다.",
            "영구 삭제", "purge_confirm", { manager.show(FilePanel.Trash) }) { manager.purge(panel.items) }
        is FilePanel.Originals -> OriginalDecision(manager, panel.transfer, close)
        is FilePanel.Conflict -> {
            val transfer = panel.transfer
            Sheet({ manager.show(if (transfer.copies.isNotEmpty()) FilePanel.Originals(transfer) else null) }) {
                Heading("같은 이름이 있습니다")
                Small("${transfer.done}개 이동 완료 · ${transfer.copies.size}개 복사 확인 · ${transfer.remaining.size}개 보류")
                Text(panel.entry.name)
                Small("기존 파일과 원본을 유지했습니다. 새 이름으로 복사한 뒤 원본 처리 방법을 선택할 수 있습니다.")
                Text(panel.proposed, fontWeight = FontWeight.Medium)
                PaperButton("새 이름으로 재시도", "move_retry", Modifier.fillMaxWidth()) { manager.move(transfer, panel.proposed) }
                PaperButton("건너뛰기", "move_skip", Modifier.fillMaxWidth(), outlined = true) { manager.skip(panel) }
            }
        }
    }
}

@Composable private fun WriteAccess(manager: FileManager, entry: DocumentEntry, body: @Composable () -> Unit) {
    val writable by produceState<Boolean?>(null, entry) {
        value = withContext(Dispatchers.IO) { manager.files.writable(entry) }
    }
    if (writable == true) body()
    else if (writable == false) {
        Small("쓰기 권한이 없습니다. 시작 폴더를 다시 연결해 주세요.")
        PaperButton("시작 폴더 관리", "grant_write_access") { manager.show(FilePanel.Roots) }
    }
}

@Composable private fun RootManager(vm: AppViewModel, roots: List<LibraryRoot>, add: () -> Unit,
    reconnect: (LibraryRoot) -> Unit, close: () -> Unit) {
    var selected by remember { mutableStateOf<LibraryRoot?>(null) }
    var confirming by remember { mutableStateOf(false) }
    val readable by produceState<Set<String>?>(null, roots) {
        value = withContext(Dispatchers.IO) { vm.fileManager.files.readableRoots() }
    }
    FilePage("시작 폴더 관리", close) {
        Small("폴더가 하나면 바로 열고, 여러 개면 홈에 모아서 보여 드립니다.")
        LazyColumn(Modifier.weight(1f)) {
            items(roots, key = { it.tree }) { root ->
                val expired = readable?.contains(root.tree) == false
                LibraryLink(root.name, if (expired) "접근 권한이 필요합니다 · 다시 연결" else rootCaption(root),
                    "manage_" + root.name, false, {
                        close()
                        if (expired) reconnect(root) else vm.openRoot(root.tree)
                    }, { selected = root })
            }
        }
        PaperButton("시작 폴더 추가", "add_start_folder", Modifier.fillMaxWidth(), outlined = true) { close(); add() }
    }
    selected?.let { root ->
        if (confirming) Confirm("시작 폴더 연결을 해제할까요?",
            "${root.name}\n즐겨찾기에서 이 경로도 제거합니다. 원본과 독서 기록, 휴지통은 유지됩니다.",
            "연결 해제 확인", "disconnect_confirm", { confirming = false }) {
            selected = null
            confirming = false
            vm.disconnect(root.tree)
        } else Sheet({ selected = null }) {
            Heading(root.name)
            Small(rootCaption(root))
            PaperButton("폴더 열기", "root_open", Modifier.fillMaxWidth()) { close(); vm.openRoot(root.tree) }
            PaperButton("다시 연결", "root_reconnect", Modifier.fillMaxWidth(), outlined = true) { close(); reconnect(root) }
            PaperButton("시작 폴더 연결 해제", "disconnect", Modifier.fillMaxWidth(), outlined = true, destructive = true) {
                confirming = true
            }
            Small("연결을 해제해도 원본과 독서 기록은 유지됩니다.")
        }
    }
}

@Composable private fun TrashPage(manager: FileManager, trash: List<TrashItem>, close: () -> Unit) {
    var selected by remember { mutableStateOf<TrashItem?>(null) }
    FilePage("휴지통", close) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${trash.size}개 · ${trash.total()}", Modifier.weight(1f))
            PaperButton("비우기", "empty_trash", outlined = true, enabled = trash.isNotEmpty(), destructive = true) {
                manager.show(FilePanel.Purge(trash))
            }
        }
        Small("직접 비울 때까지 원래 저장소에 보관합니다. 앱을 삭제하면 여백에서 복원할 수 없습니다.")
        LazyColumn(Modifier.weight(1f)) {
            items(trash, key = { it.bucket.uri }) { row ->
                val item = row.original
                SettingsRow(if (item.directory) Icons.Outlined.FolderOpen else Icons.Outlined.Description,
                    item.name, row.parent.path.location() + " · " + amount(row.bytes), "bin_" + item.name) { selected = row }
                Rule()
            }
        }
    }
    selected?.let { item ->
        Sheet({ selected = null }) {
            Heading(item.original.name)
            Small(item.parent.path.location() + if (item.moved) " · 다른 저장소로 옮긴 원본" else "")
            PaperButton("원래 폴더로 복원", "restore", Modifier.fillMaxWidth()) { manager.restore(item) }
            PaperButton("영구 삭제", "purge", Modifier.fillMaxWidth(), outlined = true, destructive = true) {
                manager.show(FilePanel.Purge(listOf(item)))
            }
        }
    }
}

@Composable private fun NameEditor(manager: FileManager, form: FilePanel.Edit) {
    val item = form.item
    val dot = item?.name?.lastIndexOf('.')?.takeIf { it > 0 && !item.directory }
    val ext = if (dot != null) item.name.substring(dot) else ""
    val title = if (item == null) "새 폴더 만들기" else "이름 변경"
    var name by rememberSaveable(item?.uri) { mutableStateOf((form.draft ?: item?.name)?.removeSuffix(ext).orEmpty()) }
    var changed by rememberSaveable { mutableStateOf(false) }
    // Fast validation can return before Compose draws the busy state. Associate the
    // failure with the submitted name even if this editor was never disposed.
    val error = form.error?.takeIf { form.draft == name + ext }
    val close = { manager.show(form.back) }
    Sheet(close) {
        Heading(title)
        Small(form.path.location())
        OutlinedTextField(name, { name = it; changed = true }, Modifier.fillMaxWidth().testTag("entry_name"),
            singleLine = true, label = { Text(if (item == null || item.directory) "폴더 이름" else "파일 이름") },
            suffix = { Text(ext) }, isError = (changed && name.isBlank()) || error != null)
        if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
        else if (name.isBlank() && changed) Small("이름을 입력해 주세요.")
        else if (ext.isNotEmpty()) Small("파일 확장자는 그대로 유지됩니다.")
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PaperButton("취소", "edit_cancel", Modifier.weight(1f), outlined = true, onClick = close)
            PaperButton(if (item == null) "만들기" else "이름 변경", "edit_apply", Modifier.weight(1f), enabled = name.isNotBlank()) {
                manager.edit(form, name + ext)
            }
        }
    }
}

@Composable private fun DestinationPage(manager: FileManager, form: FilePanel.Destination) {
    val path = form.path
    val parent = path.lastOrNull()
    val restoring = form.restore != null
    val close = { manager.show(if (restoring) FilePanel.Trash else null) }
    val up = { if (parent == null) close() else manager.show(form.copy(path = path.dropLast(1))) }
    var entries by remember(form) { mutableStateOf<List<DocumentEntry>?>(null) }
    var error by remember(form) { mutableStateOf<String?>(null) }
    LaunchedEffect(form) {
        try {
            val (found, reason) = withContext(Dispatchers.IO) {
                manager.files.destinations(path) to manager.files.destinationError(form.batch, path)
            }
            entries = found
            error = reason
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "이 폴더에 접근할 수 없습니다. 시작 폴더를 다시 연결해 주세요." }
    }
    FilePage(if (restoring) "복원할 폴더" else "이동할 폴더", up) {
        Text(form.batch.items.summary(), fontWeight = FontWeight.Medium, maxLines = 2)
        Small(if (restoring) "휴지통" else form.batch.parent.location())
        Rule()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(path.location().ifEmpty { "시작 폴더" }, Modifier.weight(1f), maxLines = 3)
            if (parent != null && entries != null && error == null) PaperButton("새 폴더", "target_new", outlined = true) {
                manager.show(FilePanel.Edit(path, back = form))
            }
        }
        LazyColumn(Modifier.weight(1f)) {
            items(entries.orEmpty(), key = { it.uri }) { entry ->
                val blocked = form.batch.items.any { it.id == entry.id && it.uri.toUri().authority == entry.uri.toUri().authority }
                SettingsRow(Icons.Outlined.FolderOpen, entry.name,
                    if (blocked) "이동 대상 폴더입니다" else if (parent == null) rootCaption(LibraryRoot(treeUri(entry), entry.name)) else "",
                    "target_" + entry.name) { if (!blocked) manager.show(form.copy(path = path + entry)) }
            }
        }
        if (error != null) Small(error.orEmpty())
        else if (entries == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else if (parent != null && !sameStorage(form.batch.parent.last(), parent))
            Small(if (restoring) "원래 저장소를 선택해 주세요." else "다른 저장소입니다. 복사본을 검증한 뒤 원본 처리 방법을 선택합니다.")
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PaperButton("취소", "target_cancel", Modifier.weight(1f), outlined = true, onClick = close)
            PaperButton(if (restoring) "여기로 복원" else "여기로 이동", "target_apply", Modifier.weight(1f),
                enabled = error == null && entries != null && parent != null && (!restoring || sameStorage(form.batch.parent.last(), parent))) {
                if (form.restore != null) manager.restore(form.restore, path) else manager.move(Transfer(form))
            }
        }
    }
}

@Composable private fun OriginalDecision(manager: FileManager, transfer: Transfer, close: () -> Unit) {
    var delete by rememberSaveable { mutableStateOf(false) }
    var confirming by rememberSaveable { mutableStateOf(false) }
    val source = transfer.to.batch.parent.location()
    val count = transfer.copies.size
    val summary = "$source → ${transfer.to.path.location()}\n${count}개 검증 완료 · ${amount(transfer.copies.sumOf { it.bytes })}"
    if (confirming) Confirm("원본을 영구 삭제할까요?", summary + "\n" +
        transfer.copies.joinToString("\n") { it.source.name + if (it.source.directory) " (하위 항목 포함)" else "" } +
        "\n원본은 복원할 수 없습니다. 복사본은 유지됩니다.", "영구 삭제", "delete_original_confirm",
        { confirming = false }) { manager.finish(transfer, true) }
    else Sheet(close) {
        Heading("원본을 어떻게 할까요?")
        Small(summary)
        if (transfer.errors.isNotEmpty()) Small("보류 ${transfer.errors.size}개\n" + transfer.errors.joinToString("\n"))
        Text("확인된 복사본의 원본만 처리합니다.")
        Choice("원본을 휴지통으로", !delete, "keep_original_trash", Modifier.fillMaxWidth()) { delete = false }
        Choice("원본 영구 삭제", delete, "delete_original", Modifier.fillMaxWidth()) { delete = true }
        Small("‘나중에’를 누르면 양쪽에 파일이 남습니다. 휴지통의 파일은 비울 때까지 공간을 사용합니다.")
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PaperButton("나중에", "original_later", Modifier.weight(1f), outlined = true, onClick = close)
            PaperButton(if (delete) "영구 삭제" else "휴지통으로", "original_apply", Modifier.weight(1f), destructive = delete) {
                if (delete) confirming = true else manager.finish(transfer, false)
            }
        }
    }
}
