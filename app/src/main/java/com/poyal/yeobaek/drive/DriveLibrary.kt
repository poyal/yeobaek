package com.poyal.yeobaek.drive

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.poyal.yeobaek.data.DocumentEntry
import com.poyal.yeobaek.data.Book
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val Context.driveSettings by preferencesDataStore("personal_drive")
@Serializable internal data class DriveOptions(
    val enabled: Boolean = false, val root: DriveRoot? = null, val selected: Boolean = false,
    val wifi: Boolean = true, val gigabytes: Int = 5,
) {
    fun visible(book: Book) = !book.uri.startsWith(PREFIX) || enabled && root?.contains(book.uri) == true
}

internal class DriveLibrary(
    private val context: Context, private val scope: CoroutineScope,
    private val api: ((DriveRoot) -> DriveApi)?, protected: () -> Set<File>,
) {
    private val key = stringPreferencesKey("settings")
    private val auth by lazy { GoogleAuthorization(context) }
    private val lock = Mutex()
    private val _options = MutableStateFlow(DriveOptions())
    val options = _options.asStateFlow()
    val status = MutableStateFlow("")
    val busy = MutableStateFlow(false)
    val activate = MutableStateFlow(false)
    val resolution = MutableStateFlow<PendingIntent?>(null)
    val preview = MutableStateFlow<DriveRoot?>(null)
    val directory = File(context.cacheDir, "drive")
    val downloads = DriveDownloads(directory, {
        val service = context.getSystemService(ConnectivityManager::class.java)
        options.value.wifi && service.getNetworkCapabilities(service.activeNetwork)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true
    }, { options.value.gigabytes * GIB }, protected)
    @Volatile private var active: DriveTree? = null
    private var pending: FolderLink? = null
    val ready = scope.async {
        val value = try {
            context.driveSettings.data.first()[key]?.let { Json.decodeFromString<DriveOptions>(it) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null } ?: DriveOptions()
        if (value.enabled && value.root != null) active = tree(value.root)
        _options.value = value
        if (value.enabled) downloads.clean()
    }

    private fun tree(root: DriveRoot) = DriveTree(root, api?.invoke(root) ?:
        DriveRest({ auth.token(root) }, auth::expired, FolderLink(root.id, root.resourceKey)))
    fun current() = active ?: throw DriveError("Google Drive를 다시 연결해 주세요.")
    fun invalidate() { active?.invalidate() }

    private suspend fun update(change: (DriveOptions) -> DriveOptions) {
        ready.await()
        lock.withLock {
            val value = change(options.value)
            context.driveSettings.edit { it[key] = Json.encodeToString(DriveOptions.serializer(), value) }
            if (value.root != options.value.root) active = value.root?.let(::tree)
            _options.value = value
        }
    }
    private fun action(block: suspend () -> Unit) {
        if (!busy.compareAndSet(false, true)) return
        status.value = ""
        scope.launch {
            try { ready.await(); block() }
            catch (e: CancellationException) { throw e }
            catch (e: DriveError) { status.value = e.message.orEmpty() }
            catch (_: Exception) { status.value = "작업을 마치지 못했습니다. 계정 인증과 인터넷 연결을 확인해 주세요." }
            finally { busy.value = false }
        }
    }

    fun enable() = action {
        activate.value = false
        update { it.copy(enabled = true) }
        status.value = "개인용 메뉴를 켰습니다. 연결할 폴더 링크를 입력해 주세요."
    }
    fun wifi(value: Boolean) = action { update { it.copy(wifi = value) } }
    fun budget(value: Int) = action {
        require(value in budgets)
        update { it.copy(gigabytes = value) }
        downloads.clean()
    }
    suspend fun select(drive: Boolean) = update { it.copy(selected = drive && it.root != null) }

    fun connect(input: String) = action {
        if (!options.value.enabled) return@action
        val link = FolderLink.parse(input)
        pending = link
        val intent = withContext(Dispatchers.IO) { auth.start(options.value.root?.email) }
        if (intent == null) inspect(link) else resolution.value = intent
    }

    fun authorized(data: Intent?) = action {
        val link = pending
        if (data == null || link == null || !options.value.enabled) {
            status.value = "Google 인증을 취소했습니다. 기존 연결은 유지됩니다."
            return@action
        }
        withContext(Dispatchers.IO) { auth.finish(data) }
        inspect(link)
    }

    private suspend fun inspect(link: FolderLink) {
        val root = withContext(Dispatchers.IO) {
            val account = DriveRest({ auth.token(null) }, auth::expired).account()
            val root = DriveRoot(hash(account.permissionId), account.emailAddress, link.id, "", link.resourceKey)
            if (options.value.root?.owner?.let { it != root.owner } == true)
                throw DriveError("연결한 계정과 다릅니다. 기존 연결을 먼저 해제해 주세요.")
            val info = tree(root).resolve(root.uri).item
            root.copy(name = info.name)
        }
        preview.value = root
    }

    fun confirm(change: suspend () -> Unit) = action {
        if (!options.value.enabled) return@action
        val root = preview.value ?: return@action
        preview.value = null
        pending = null
        if (root != options.value.root) {
            downloads.invalidate()
            downloads.clear()
        }
        update { it.copy(root = root, selected = true) }
        invalidate()
        change()
        status.value = "지정한 폴더를 연결했습니다."
    }

    fun disconnect(disable: Boolean, change: suspend () -> Unit) = action {
        val email = options.value.root?.email
        downloads.invalidate()
        invalidate()
        pending = null
        preview.value = null
        update { if (disable) DriveOptions() else it.copy(root = null, selected = false) }
        change()
        downloads.clear()
        val revoked = api != null || withContext(Dispatchers.IO) { auth.disconnect(email) }
        status.value = if (revoked) "Drive 연결을 해제했습니다. 독서 기록은 이 기기에 남습니다."
            else "기기 연결을 해제했습니다. Google 계정에서도 여백의 접근 권한을 확인해 주세요."
    }

    fun clear() = action {
        invalidate()
        downloads.invalidate()
        downloads.clear()
        status.value = "Drive 임시 파일을 비웠습니다."
    }

    suspend fun file(entry: DocumentEntry, pass: DownloadPermit = DownloadPermit(entry.name)): File {
        val source = current()
        return downloads.obtain(source, entry, pass) { active === source }
    }
}
