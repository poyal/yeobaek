package com.poyal.yeobaek.ui

import android.app.Activity
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.poyal.yeobaek.AppViewModel
import com.poyal.yeobaek.drive.budgets

private const val accessNotice = "Google에서 내 Drive 전체의 읽기 권한을 요청합니다. 여백에서는 지정한 폴더와 하위 항목만 읽습니다. 원본을 수정하거나 독서 기록을 업로드하지 않습니다."

@Composable private fun DrivePrompt(title: String, tag: String, cancel: () -> Unit,
                                    action: String? = null, accept: () -> Unit = {},
                                    destructive: Boolean = false, body: @Composable ColumnScope.() -> Unit) {
    AlertDialog(onDismissRequest = cancel, shape = RoundedCornerShape(8.dp),
        modifier = Modifier.semantics { testTagsAsResourceId = true },
        title = { Text(title) }, containerColor = LocalPaper.current.raised,
        text = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp), content = body) },
        confirmButton = { if (action != null) PaperButton(action, tag, destructive = destructive, onClick = accept) },
        dismissButton = { PaperButton("취소", "${tag}_cancel", outlined = true, onClick = cancel) })
}

@Composable internal fun DriveDialogs(vm: AppViewModel, preparing: Boolean): Boolean {
    val drive = vm.drive
    val activation by drive.activate.collectAsStateWithLifecycle()
    val resolution by drive.resolution.collectAsStateWithLifecycle()
    val preview by drive.preview.collectAsStateWithLifecycle()
    val question by drive.downloads.question.collectAsStateWithLifecycle()
    val transfer by drive.downloads.progress.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        drive.authorized(if (it.resultCode == Activity.RESULT_OK) it.data else null)
    }
    LaunchedEffect(resolution) {
        val intent = resolution ?: return@LaunchedEffect
        try { consent.launch(IntentSenderRequest.Builder(intent.intentSender).build()) }
        catch (_: Exception) { drive.authorized(null) }
        finally { drive.resolution.compareAndSet(intent, null) }
    }
    val request = question
    val root = preview
    val active = transfer
    when {
        request != null -> DrivePrompt("Wi-Fi에 연결되어 있지 않습니다", "drive_allow",
            { request.answer.complete(false) }, "이번만 다운로드", { request.answer.complete(true) }) {
            Filename(request.name)
            Text(request.size?.let { "파일 크기 · " + Formatter.formatFileSize(context, it) } ?: "크기를 확인할 수 없습니다.")
            Small("모바일 데이터 요금이 발생할 수 있습니다. 이번에 여는 책이나 이미지 회차에만 적용됩니다.")
        }
        preparing && active != null -> DrivePrompt("Drive에서 받는 중", "drive_transfer", active.cancel) {
            Filename(active.name)
            val size = active.total
            val received = Formatter.formatFileSize(context, active.bytes)
            if (size != null && size > 0) {
                LinearProgressIndicator({ (active.bytes.toFloat() / size).coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
                Small("$received / " + Formatter.formatFileSize(context, size))
            } else {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Small(received)
            }
        }
        activation -> DrivePrompt("개인용 Drive 메뉴를 켤까요?", "drive_enable",
            { drive.activate.value = false }, "메뉴 켜기", drive::enable) {
            Text("일반 설정에 Google Drive 메뉴가 추가됩니다. 기존 독서 기록은 그대로 유지됩니다.")
            Small(accessNotice)
        }
        root != null -> DrivePrompt("이 폴더를 연결할까요?", "drive_confirm",
            { drive.preview.value = null }, "연결", { drive.confirm(vm::driveChanged) }) {
            Text(root.name)
            Small(root.email)
            Small("연결된 Drive 폴더가 있으면 교체합니다. 책은 열 때만 임시로 받으며 독서 기록은 이 기기에만 남습니다.")
        }
        else -> return false
    }
    return true
}

private enum class Removal(val label: String) {
    CACHE("임시 파일 비우기"), DISCONNECT("연결 해제"), DISABLE("개인용 메뉴 끄기")
}

@Composable internal fun DriveSettings(vm: AppViewModel) {
    val drive = vm.drive
    val options by drive.options.collectAsStateWithLifecycle()
    if (!options.enabled) return
    val busy by drive.busy.collectAsStateWithLifecycle()
    val status by drive.status.collectAsStateWithLifecycle()
    val usage by drive.downloads.usage.collectAsStateWithLifecycle()
    val root = options.root
    var input by remember(root) { mutableStateOf("") }
    var removal by remember { mutableStateOf<Removal?>(null) }
    SettingsSection("Google Drive · 읽기 전용", Icons.Outlined.Cloud, Modifier.testTag("drive_settings")) {
        root?.let {
            Text(it.name)
            Small(it.email)
        }
        Small(accessNotice)
        OutlinedTextField(input, { input = it.take(2048) }, Modifier.fillMaxWidth().testTag("drive_link"),
            enabled = !busy, singleLine = true, label = { Text(if (root == null) "Drive 폴더 링크" else "변경할 폴더 링크") })
        PaperButton(if (root != null && input.isBlank()) "다시 인증" else "폴더 확인", "drive_connect",
            Modifier.fillMaxWidth(), enabled = !busy && (root != null || input.isNotBlank())) {
            drive.connect(input.ifBlank { root?.link.orEmpty() })
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (status.isNotEmpty()) Small(status, Modifier.testTag("drive_status"))
        Rule()
        Text("책 다운로드")
        ChoiceGroup(listOf(true, false), options.wifi, { if (it) "Wi-Fi에서만 자동" else "항상 허용" },
            { if (it) "drive_wifi" else "drive_always" }, onSelect = drive::wifi)
        Small(if (options.wifi) "Wi-Fi가 아니면 책이나 회차마다 다운로드 전에 묻습니다. 목록 조회에는 데이터가 사용됩니다."
            else "모바일 데이터로도 선택한 책을 바로 받습니다.")
        Text("임시 저장 공간 · " + Formatter.formatFileSize(LocalContext.current, usage))
        ChoiceGroup(budgets, options.gigabytes, { "$it GB" }, { "drive_budget_$it" }, onSelect = drive::budget)
        Small("한도를 넘으면 오래된 파일부터 비웁니다. 읽는 중인 책은 한도를 넘을 수 있습니다. 독서 기록은 일반 백업에 포함되지 않습니다.")
        Removal.entries.forEach { item ->
            if (item != Removal.DISCONNECT || root != null)
                PaperButton(item.label, "drive_${item.name.lowercase()}", Modifier.fillMaxWidth(),
                    outlined = true, enabled = !busy) { removal = item }
        }
    }
    removal?.let { item ->
        DrivePrompt(item.label, "drive_remove_confirm", { removal = null }, item.label, {
            removal = null
            if (item == Removal.CACHE) drive.clear()
            else drive.disconnect(item == Removal.DISABLE, vm::driveChanged)
        }, destructive = true) {
            Text("Drive 임시 파일을 지웁니다. 기기에 저장한 진도와 책갈피는 유지됩니다.")
            if (item != Removal.CACHE) Small("같은 계정과 폴더를 다시 연결하면 독서 기록이 표시됩니다.")
            if (item == Removal.DISABLE) Small("메뉴를 다시 켜려면 개인용 설정 파일을 가져와야 합니다.")
        }
    }
}
