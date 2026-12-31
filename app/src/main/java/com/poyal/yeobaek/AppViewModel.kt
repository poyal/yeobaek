package com.poyal.yeobaek

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.poyal.yeobaek.data.*
import com.poyal.yeobaek.drive.*
import com.poyal.yeobaek.txt.*
import com.poyal.yeobaek.pdf.*
import com.poyal.yeobaek.image.*
import com.poyal.yeobaek.epub.*
import org.readium.r2.shared.publication.services.coverFitting
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID

data class OpenBook(val book: Book, val document: TextDocument, val initial: ReadingPosition?, val token: String = UUID.randomUUID().toString())
data class SeekRequest(val offset: Long, val serial: Long = System.nanoTime())
data class ChangedBook(val opened: OpenBook, val exact: Boolean)
data class UiState(
    val screen: String = "folder", val txtSettingsOrigin: String? = null,
    val path: List<DocumentEntry> = emptyList(), val entries: List<DocumentEntry> = emptyList(),
    val folderBusy: Boolean = false, val folderError: String? = null, val showAll: Boolean = false,
    val folderRevision: Long = 0,
    val imageReader: OpenImages? = null, val changedImages: OpenImages? = null, val imageSettingsOrigin: String? = null, val imagePagesOrigin: String? = null,
    val pdfReader: OpenPdf? = null, val changedPdf: OpenPdf? = null, val pdfSettingsOrigin: String? = null,
    val epubReader: OpenEpub? = null, val changedEpub: OpenEpub? = null, val epubSettingsOrigin: String? = null,
    val reader: OpenBook? = null, val preparing: String? = null, val error: String? = null,
    val failedEntry: DocumentEntry? = null, val resume: Book? = null, val sheet: String? = null,
    val encodingTarget: DocumentEntry? = null,
    val info: DocumentEntry? = null, val changed: ChangedBook? = null,
    val missingBook: Book? = null,
    val readingEnd: ReadingEnd? = null,
    val searchQuery: String = "", val searching: Boolean = false, val searchResult: SearchResult? = null,
    val searchHits: List<Pair<Long, String>> = emptyList(), val searchIndex: Long = 0,
    val searchError: String? = null, val searchScanned: Float = 0f,
    val searchPageStart: Long = 0,
) {
    val hasReader get() = reader != null || pdfReader != null || imageReader != null || epubReader != null
    fun searchHitIndex(row: Int): Long {
        require(row in searchHits.indices)
        return searchPageStart + row
    }
}

class AppViewModel internal constructor(application: Application, driveApi: ((DriveRoot) -> DriveApi)?) : AndroidViewModel(application) {
    constructor(application: Application) : this(application, null)
    private val container = application as YeobaekApplication
    val prefs = container.preferences
    val thumbnails = container.thumbnails
    val readerChrome = MutableStateFlow(true)
    val scrollDiagnostics = container.scrollDiagnostics
    val updates = container.updates
    private val dao = container.database.library()
    private val _ui = MutableStateFlow(UiState())
    internal val drive = DriveLibrary(application, viewModelScope, driveApi) {
        with(_ui.value) { setOfNotNull(pdfReader?.document?.file, changedPdf?.document?.file,
            epubReader?.document?.file, changedEpub?.document?.file,
            imageReader?.source?.archiveFile, changedImages?.source?.archiveFile,
            reader?.document?.directory, changed?.opened?.document?.directory) }
    }
    private val folders = FolderSource(application.contentResolver, drive)
    private val driveTexts by lazy { TextStore(File(drive.directory, "text")) }
    private val grants = container.grantMutex
    private var pendingGrant: Pair<String, Uri>? = null

    private suspend fun releaseUnusedGrants() {
        val library = prefs.app.first().library
        val required = library.roots.map { it.tree } + library.trash.map { it.bucket.uri } + dao.recentUris()
        withContext(Dispatchers.IO) { folders.releaseUnused("", required) }
    }

    private suspend fun activateBook(book: Book): Long = grants.withLock {
        val revision = HistoryTiming.measure("HistoryActivate") { dao.activate(book) }
        val request = pendingGrant
        if (request?.first == book.uri) {
            pendingGrant = null
            withContext(NonCancellable + Dispatchers.IO) {
                try { folders.persistRead(request.second) }
                catch (_: SecurityException) { /* Some providers grant access only for this launch. */ }
                releaseUnusedGrants()
            }
        }
        revision
    }

    private val store = container.texts
    val app = prefs.app.stateIn(viewModelScope, SharingStarted.Eagerly, AppPreferences())
    internal val fileManager = FileManager(
        viewModelScope, LibraryFiles(application.contentResolver, folders, prefs, dao, container.readerSettings),
        grants, ::message
    ) {
        metadataCache.evictAll()
        recentHistory.clear()
        grants.withLock { releaseUnusedGrants() }
        folderBooks.clear()
        refresh(false)
    }
    private val imageStore = ImageStore(File(application.noBackupFilesDir, "reader-cache"))
    val imageReader = ImageReaderController(viewModelScope, dao, ::activateBook) { message -> _ui.update { it.copy(error = message) } }
    private val pdfEngine = PdfEngine(application)
    private val pdfStore = PdfStore(application.cacheDir)
    private val epubStore = EpubStore(application.cacheDir)
    private val epubEngine = EpubEngine(application)
    val epubReader = EpubReaderController(viewModelScope, dao, application.cacheDir, ::activateBook) { message -> _ui.update { it.copy(error = message) } }
    val pdfReader = PdfReaderController(viewModelScope, dao, application.cacheDir, ::activateBook) { message -> _ui.update { it.copy(error = message) } }
    private val openedBooks = combine(dao.observeBooks(), drive.options.map { it.root }.distinctUntilChanged(),
        prefs.app.map { it.library.trash.flatMap { item -> item.hiddenBooks }.toSet() }.distinctUntilChanged()) { rows, root, hidden ->
        rows.filter { it.id !in hidden && (!it.uri.startsWith(PREFIX) || root?.contains(it.uri) == true) }
    }.distinctUntilChanged().flowOn(Dispatchers.Default)
        .shareIn(viewModelScope, SharingStarted.Eagerly, replay = 1)
    val books = openedBooks.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val libraryProgress = combine(books, dao.observePositions(), dao.observePdfPositions(),
        dao.observeImagePositions(), dao.observeEpubPositions(), ::readingProgressByBook)
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(0), emptyMap())
    val ui = _ui.asStateFlow()
    val settingsStore = container.readerSettings
    private val savedSettings = settingsStore.data.flowOn(Dispatchers.Default)
        .shareIn(viewModelScope, SharingStarted.Eagerly, replay = 1)
    val settings = savedSettings.stateIn(viewModelScope, SharingStarted.Eagerly, ReaderSettings())
    internal val recentHistory = RecentHistory(viewModelScope, folders, SeriesFile(application.cacheDir), openedBooks, savedSettings)
    internal val folderBooks = FolderBooks(folders)
    internal val folderReading = combine(openedBooks, libraryProgress, savedSettings.map { it.folders }.distinctUntilChanged(),
        FolderReading.Companion::from).flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(0), FolderReading.Empty)
    val settingsScope = MutableStateFlow(SettingsScope.COMMON)
    private val backups = ReadingBackups(container, dao, prefs, settingsStore)
    val backupPreview = MutableStateFlow<BackupPreview?>(null)
    val backupStatus = MutableStateFlow("")
    val backupBusy = MutableStateFlow(false)
    private fun backupAction(block: suspend () -> Unit) {
        if (backupBusy.value) return
        backupBusy.value = true
        action { try { block() } finally { backupBusy.value = false } }
    }
    fun exportBackup(uri: Uri) = backupAction { flushPosition(); backups.export(uri); backupStatus.value = "독서 기록과 설정을 저장했습니다." }
    fun inspectBackup(uri: Uri) = backupAction {
        backupPreview.value = null
        try { backupPreview.value = backups.preview(uri) }
        catch (_: PersonalSettingsSelected) { backupStatus.value = ""; drive.activate.value = true }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { backupStatus.value = "백업을 읽지 못했습니다. 손상되었거나 지원하지 않는 백업입니다." }
    }
    fun restoreBackup() {
        val value = backupPreview.value?.backup ?: return
        backupAction { flushPosition(); backups.restore(value); backupPreview.value = null; backupStatus.value = "복원했습니다. 접근할 수 없는 책은 최근 읽기에서 파일을 다시 연결해 주세요." }
    }
    fun setBookCrop(crop: CropRect) {
        val id = currentBook?.id ?: return
        action { settingsStore.fields("book:$id:IMAGE", mapOf("cropMode" to "MANUAL", "cropLeft" to "${crop.left}", "cropTop" to "${crop.top}", "cropRight" to "${crop.right}", "cropBottom" to "${crop.bottom}")) }
    }
    private fun UiState.book() = reader?.book ?: pdfReader?.book ?: imageReader?.book ?: epubReader?.book
    val currentBook get() = ui.value.book()
    val epub = combine(settings, ui) { extra, state -> ReaderSettingValues.epub(EpubReaderPreferences(), extra.fields("EPUB", state.book()?.id)) }
        .distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, EpubReaderPreferences())
    val editEpub = combine(settings, ui, settingsScope) { extra, state, scope -> ReaderSettingValues.epub(EpubReaderPreferences(), extra.editingFields("EPUB", state.book()?.id, scope)) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, EpubReaderPreferences())
    val txt = combine(prefs.txt, settings, ui) { base, extra, state -> ReaderSettingValues.txt(base, extra.fields("TXT", state.book()?.id)) }
        .distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, TxtPreferences())
    val pdf = combine(prefs.pdf, settings, ui) { base, extra, state -> ReaderSettingValues.pdf(base, extra.fields("PDF", state.book()?.id)) }
        .distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, PdfPreferences())
    val image = combine(prefs.image, settings, ui) { base, extra, state ->
        val id = state.book()?.id
        ReaderSettingValues.image(base, extra.fields("IMAGE", id)).copy(pageCrops = extra.crops.filterKeys { it.startsWith("$id:") }.mapKeys { it.key.removePrefix("$id:") })
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, ImagePreferences())
    val editTxt = combine(prefs.txt, settings, ui, settingsScope) { base, extra, state, scope -> ReaderSettingValues.txt(base, extra.editingFields("TXT", state.book()?.id, scope)) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, TxtPreferences())
    val editPdf = combine(prefs.pdf, settings, ui, settingsScope) { base, extra, state, scope -> ReaderSettingValues.pdf(base, extra.editingFields("PDF", state.book()?.id, scope)) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, PdfPreferences())
    val editImage = combine(prefs.image, settings, ui, settingsScope) { base, extra, state, scope -> ReaderSettingValues.image(base, extra.editingFields("IMAGE", state.book()?.id, scope)) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, ImagePreferences())
    fun changeSetting(format: String, field: String, value: Any) {
        val key = settings.value.scopeKey(settingsScope.value, format, currentBook?.id)
        action { settingsStore.fields(key, mapOf(field to value.toString())) }
    }
    fun stepTextSize(format: String, step: Int) {
        val scope = settingsScope.value
        val bookId = currentBook?.id
        val key = settings.value.scopeKey(scope, format, bookId)
        action {
            val txtBase = if (format == "TXT") prefs.txt.first() else null
            settingsStore.update { stored ->
                val fields = stored.editingFields(format, bookId, scope)
                val size = if (txtBase != null) {
                    (ReaderSettingValues.txt(txtBase, fields).size + step).coerceIn(14f, 32f)
                } else {
                    val current = ReaderSettingValues.epub(EpubReaderPreferences(), fields).size
                    ((kotlin.math.round(current * 100) + step * 5) / 100f).coerceIn(.75f, 2.5f)
                }
                val changed = stored.overrides[key].orEmpty() + ("size" to size.toString())
                stored.copy(overrides = stored.overrides + (key to changed))
            }
        }
    }
    fun toggleInversion(format: String) {
        val inverted = if (format == "PDF") pdf.value.inverted else image.value.inverted
        val key = settings.value.effectiveFieldScope(format, currentBook?.id, "inverted", settingsScope.value)
        action { settingsStore.fields(key, mapOf("inverted" to (!inverted).toString())) }
    }
    fun resetSettings(format: String) {
        val scope = settingsScope.value
        val key = settings.value.scopeKey(scope, format, currentBook?.id)
        action {
            settingsStore.reset(key)
            if (scope == SettingsScope.COMMON) when (format) { "TXT" -> prefs.resetTxt(); "PDF" -> prefs.resetPdf(); "IMAGE" -> prefs.resetImage() }
        }
    }
    fun inheritSetting(format: String, field: String) {
        val key = settings.value.scopeKey(settingsScope.value, format, currentBook?.id)
        action { settingsStore.update { it.copy(overrides = it.overrides + (key to (it.overrides[key].orEmpty() - field))) } }
    }
    fun setScreen(field: String, change: (ScreenSettings) -> ScreenSettings) = action {
        settingsStore.update { it.copy(screen = change(it.screen), explicitFields = it.explicitFields + field) }
    }
    private suspend fun associateFolder(book: Book): Book {
        settingsScope.value = SettingsScope.COMMON
        val path = withContext(Dispatchers.IO) {
            try { folders.parentPath(book.uri, ui.value.path) { ensureActive() } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        } ?: return book
        val parent = path.lastOrNull()?.let { folders.key(it.uri) }
        settingsStore.update { it.copy(folders = if (parent == null) it.folders - book.id else it.folders + (book.id to parent)) }
        return book.copy(folder = path.joinToString(" / ") { it.name })
    }
    fun setPageCrop(crop: CropRect?) {
        val doc = ui.value.imageReader ?: return
        val key = "${doc.book.id}:${imageReader.locator.value.key}"
        action { settingsStore.update { it.copy(crops = if (crop == null) it.crops - key else it.crops + (key to crop)) } }
    }
    fun setFolderSort(value: FolderSort) = action {
        val key = ui.value.path.lastOrNull()?.let { entryKey(it.uri) } ?: return@action
        settingsStore.update { it.copy(folderSorts = it.folderSorts + (key to value)) }
    }
    fun foldCompleted(value: Boolean) = action {
        val key = ui.value.path.lastOrNull()?.let { entryKey(it.uri) } ?: return@action
        settingsStore.update { it.copy(foldCompleted = it.foldCompleted + (key to value)) }
    }
    fun setCompletionPx(value: Int) = action {
        require(value >= 0)
        settingsStore.update { it.copy(completionPx = value, explicitFields = it.explicitFields + "completionPx") }
    }
    fun favorite(path: List<DocumentEntry>) = action {
        val entry = path.last()
        if (entry.uri.startsWith(PREFIX)) return@action
        prefs.updateLibrary { library ->
            val others = library.favorites.filterNot { entryKey(it.path.last().uri) == entryKey(entry.uri) }
            library.copy(favorites = if (others.size < library.favorites.size) others else others + LibraryPath(path))
        }
    }
    fun openPath(path: List<DocumentEntry>) {
        screen("folder")
        navigate(path, path.last())
    }
    fun openRoot(tree: String) = action {
        if (drive.options.value.selected) {
            remotePath = ui.value.path
            drive.select(false)
        }
        resetListing()
        screen("folder")
        loadRoot(tree)
    }
    fun libraryHome() {
        if (!drive.options.value.selected) {
            resetListing()
            localPath = emptyList()
        }
        screen("folder")
    }
    fun entryKey(uri: String) = folders.key(uri)

    private val _bookmarks = MutableStateFlow<List<Bookmark>>(emptyList())
    val bookmarks = _bookmarks.asStateFlow()
    private val _seek = MutableStateFlow<SeekRequest?>(null)
    val seek = _seek.asStateFlow()
    private val _progress = MutableStateFlow(0f)
    val progress = _progress.asStateFlow()
    private val _progressDisplay = MutableStateFlow(ReadingProgress.Unknown)
    val progressDisplay = _progressDisplay.asStateFlow()
    private val _locator = MutableStateFlow(0L)
    val locator = _locator.asStateFlow()
    private var folderJob: Job? = null
    private var openJob: Job? = null
    private var searchJob: Job? = null
    private var marksJob: Job? = null
    private var openGeneration = 0L
    private var activeSession = 0L
    private var sequence = 0L
    private val textSave = TextPositionSaver(viewModelScope, ::saveTextPosition)
    private val latest get() = textSave.latest
    val currentPosition: ReadingPosition? get() = latest
    private var textActivation: Job? = null
    private var searchOrigin: Long? = null
    @Volatile private var searchGeneration = 0L
    private var activationToken: String? = null
    private var entryRequest = 0L
    private var openTrace: Int? = null
    private var readingEndJob: Job? = null
    private fun endOpenTrace() { openTrace?.let { android.os.Trace.endAsyncSection("OpenText", it) }; openTrace = null }

    init {
        viewModelScope.launch(Dispatchers.IO) { epubStore.clean(); container.cacheDir.listFiles()?.filter { it.name.startsWith("epub-search-") }?.forEach { it.delete() } }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { store.cleanAbandoned(); pdfStore.clean(); imageStore.clean(); container.cacheDir.listFiles()?.filter { it.name.startsWith("pdf-search-") }?.forEach { it.delete() }; File(container.cacheDir, "search").deleteRecursively() }
            try { backups.recover() } catch (_: Exception) { _ui.update { it.copy(error = "중단된 백업 복원을 완료하지 못했습니다. 저장 공간을 확인해 주세요.") } }
            grants.withLock { releaseUnusedGrants() }
            val preferences = prefs.app.first()
            folders.trashKeys = preferences.library.trash.map { entryKey(it.bucket.uri) }.toSet()
            drive.ready.await()
            val remote = drive.options.value
            if (remote.selected && remote.root != null) loadRoot(remote.root.uri)
            else preferences.library.roots.singleOrNull()?.let { loadRoot(it.tree) }
            val candidate = dao.session()?.bookId?.let { dao.book(it) }
            if (candidate != null && !externalLaunch && remote.visible(candidate)) {
                try {
                    if (!candidate.uri.startsWith(PREFIX)) withContext(Dispatchers.IO) { folders.info(candidate.uri) }
                    _ui.update { it.copy(resume = candidate) }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    dao.consumeCandidate()
                    _ui.update { it.copy(error = message(e), missingBook = candidate) }
                }
            }
        }
        viewModelScope.launch {
            while (isActive) { delay(1000); flushPosition() }
        }
    }

    fun action(block: suspend () -> Unit) {
        viewModelScope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { _ui.update { it.copy(error = message(e)) } }
        }
    }
    fun screen(value: String) {
        if (BuildConfig.BUILD_TYPE == "benchmark" && value == "recent" && ui.value.screen != value)
            HistoryTiming.request("HistoryTab")
        _ui.update { it.copy(screen = value, sheet = null) }
    }
    fun openTxtSettings() {
        _ui.update { if (it.screen == "txt_settings") it else it.copy(screen = "txt_settings", txtSettingsOrigin = it.screen, sheet = null) }
    }
    fun openPdfSettings() { _ui.update { it.copy(screen = "pdf_settings", pdfSettingsOrigin = it.screen, sheet = null) } }
    fun openEpubSettings() = action {
        epubReader.capture(); epubReader.flush()
        epubReader.ready.value = false
        _ui.update { it.copy(screen = "epub_settings", epubSettingsOrigin = it.screen, sheet = null) }
    }
    fun closeEpubSettings() {
        epubReader.ready.value = false
        _ui.update { it.copy(screen = it.epubSettingsOrigin ?: "settings", epubSettingsOrigin = null) }
    }
    fun openImagePages() { _ui.update { it.copy(screen = "image_pages", imagePagesOrigin = it.screen, sheet = null) } }
    fun closeImagePages() { _ui.update { it.copy(screen = it.imagePagesOrigin ?: "folder", imagePagesOrigin = null) } }
    fun openImageSettings() { _ui.update { it.copy(screen = "image_settings", imageSettingsOrigin = it.screen, sheet = null) } }
    fun closeImageSettings() { _ui.update { it.copy(screen = it.imageSettingsOrigin ?: "settings", imageSettingsOrigin = null) } }
    fun closePdfSettings() { _ui.update { it.copy(screen = it.pdfSettingsOrigin ?: "settings", pdfSettingsOrigin = null) } }
    fun closeTxtSettings() {
        _ui.update { it.copy(screen = it.txtSettingsOrigin ?: "settings", txtSettingsOrigin = null) }
    }
    fun sheet(value: String?, encodingTarget: DocumentEntry? = null) {
        if (value == "search" && searchOrigin == null) searchOrigin = latest?.offset ?: 0
        _ui.update { state ->
            val target = if (value == "encoding") encodingTarget ?: state.reader?.book?.let {
                DocumentEntry("", it.uri, it.name, false, null, null, "text/plain")
            } ?: state.failedEntry else null
            state.copy(sheet = value, encodingTarget = target)
        }
    }
    fun showAll() { _ui.update { it.copy(showAll = !it.showAll) } }
    fun clearError() { _ui.update { it.copy(error = null, missingBook = null) } }
    private val metadataSlots = kotlinx.coroutines.sync.Semaphore(2)
    private val metadataCache = android.util.LruCache<String, DocumentEntry>(128)
    suspend fun bookMetadata(book: Book): DocumentEntry? {
        if (book.uri.startsWith(PREFIX)) return ui.value.entries.find { it.uri == book.uri }
        val key = "${book.uri}:${book.openedAt}"
        metadataCache.get(key)?.let { return it }
        metadataSlots.acquire()
        return try {
            withContext(Dispatchers.IO) { folders.info(book.uri) }.also { metadataCache.put(key, it) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        finally { metadataSlots.release() }
    }
    fun bookInfo(book: Book) = action {
        info(bookMetadata(book) ?: DocumentEntry("", book.uri, book.name, book.format == "IMAGE_FOLDER", null, null,
            when (book.format) { "TXT" -> "text/plain"; "PDF" -> "application/pdf"; "EPUB" -> "application/epub+zip"; else -> "" }))
    }
    fun info(entry: DocumentEntry?) { _ui.update { it.copy(info = entry, sheet = if (entry != null) "info" else null) } }
    private fun message(e: Exception) = when (e) {
        is LibraryProblem -> e.message.orEmpty()
        is DriveError -> e.message ?: "Google Drive를 확인해 주세요."
        is SecurityException -> "폴더 접근 권한이 없습니다. 시작 폴더를 다시 연결해 주세요."
        is java.io.FileNotFoundException -> "파일이나 폴더를 찾을 수 없습니다. 위치를 확인하고 다시 연결해 주세요."
        is SourceLimit -> e.message ?: "문서가 지원 범위를 초과합니다."
        is ImageFailure -> e.message ?: "이미지를 열지 못했습니다."
        is PdfFailure -> e.message ?: "PDF를 열지 못했습니다."
        is EpubFailure -> e.message ?: "EPUB을 열지 못했습니다."
        is TextFailure -> e.message ?: "본문을 준비하지 못했습니다."
        else -> "작업을 완료하지 못했습니다. 저장 공간과 파일 상태를 확인한 뒤 다시 시도해 주세요."
    }
    fun connect(uri: Uri) {
        folderJob?.cancel()
        folderJob = viewModelScope.launch {
            _ui.update { it.copy(folderBusy = true) }
            try {
                val entry = withContext(Dispatchers.IO) { folders.checkFolder(uri) { ensureActive() } }
                grants.withLock {
                    withContext(NonCancellable + Dispatchers.IO) {
                        folders.persistFolder(uri)
                        try { prefs.setFolder(uri.toString(), entry.name) } finally { releaseUnusedGrants() }
                    }
                }
                if (drive.options.value.selected) remotePath = ui.value.path
                drive.select(false)
                localPath = emptyList()
                folderBooks.clear()
                _ui.update { it.copy(path = listOf(entry), entries = emptyList(), folderError = null, screen = "folder", showAll = false) }
                queryFolder(uri.toString(), entry)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _ui.update { it.copy(error = message(e)) } }
            finally { _ui.update { it.copy(folderBusy = false) } }
        }
    }
    private var localPath = emptyList<DocumentEntry>()
    private var remotePath = emptyList<DocumentEntry>()
    private fun savePath() {
        val path = ui.value.path
        if (path.firstOrNull()?.uri?.startsWith(PREFIX) == true) remotePath = path else localPath = path
    }
    private fun resetListing() {
        folderJob?.cancel()
        folderBooks.clear()
        _ui.update { it.copy(path = emptyList(), entries = emptyList(), folderBusy = false, folderError = null, sheet = null, showAll = false) }
    }
    fun switchStorage(remote: Boolean) = action {
        if (remote == drive.options.value.selected || drive.busy.value || ui.value.hasReader) return@action
        savePath()
        resetListing()
        drive.select(remote)
        val path = if (remote) remotePath else localPath
        val root = if (remote) drive.options.value.root?.uri else prefs.app.first().library.roots.singleOrNull()?.tree
        if (path.isNotEmpty()) navigate(path, path.last())
        else if (!root.isNullOrEmpty()) loadRoot(root)
    }
    internal suspend fun driveChanged() {
        cancelOpen()
        openJob?.join()
        if (ui.value.path.firstOrNull()?.uri?.startsWith(PREFIX) == false) localPath = ui.value.path
        remotePath = emptyList()
        resetListing()
        metadataCache.evictAll()
        recentHistory.clear()
        _ui.update { it.copy(resume = it.resume?.takeIf(drive.options.value::visible)) }
        val root = drive.options.value.root
        if (root != null) loadRoot(root.uri)
        else if (localPath.isNotEmpty()) navigate(localPath, localPath.last())
        else prefs.app.first().library.roots.singleOrNull()?.let { loadRoot(it.tree) }
    }
    private fun loadRoot(tree: String) {
        folderJob?.cancel()
        folderJob = viewModelScope.launch {
            _ui.update { it.copy(folderBusy = true) }
            try {
                val root = withContext(Dispatchers.IO) { folders.root(tree) }
                _ui.update { it.copy(path = listOf(root)) }
                queryFolder(tree, root)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _ui.update { it.copy(folderError = message(e)) } }
            finally { _ui.update { it.copy(folderBusy = false) } }
        }
    }
    private suspend fun queryFolder(tree: String, entry: DocumentEntry, nested: Boolean = false) {
        val entries = withContext(Dispatchers.IO) {
            folders.list(tree, entry.id) { ensureActive() }.also {
                ensureActive()
                if (nested) folderBooks.visited(entry, it)
            }
        }
        currentCoroutineContext().ensureActive()
        recentHistory.rememberListing(entry, entries)
        _ui.update { it.copy(entries = entries, folderError = null, folderRevision = it.folderRevision + 1,
            showAll = it.showAll && it.path.lastOrNull()?.uri == entry.uri) }
    }
    fun refresh(force: Boolean = true) {
        if (force) drive.invalidate()
        folderBooks.clear(keepProgress = true)
        val root = if (drive.options.value.selected) drive.options.value.root?.uri else null
        val entry = ui.value.path.lastOrNull() ?: return if (!root.isNullOrBlank()) loadRoot(root) else Unit
        navigate(ui.value.path, entry)
    }
    fun foreground() {
        if (ui.value.hasReader) folderBooks.clear(keepProgress = true)
        else if (!ui.value.folderBusy) refresh(false)
    }
    fun enter(entry: DocumentEntry) {
        if (entry.directory) navigate(ui.value.path + entry, entry)
        else if (entry.supported || ui.value.showAll) open(entry)
        else _ui.update { it.copy(error = "TXT·PDF·EPUB·이미지·압축파일을 읽을 수 있습니다.") }
    }
    fun up() {
        if (ui.value.path.size > 1) { val path = ui.value.path.dropLast(1); navigate(path, path.last()) }
        else if (!drive.options.value.selected) libraryHome()
    }
    private fun navigate(path: List<DocumentEntry>, entry: DocumentEntry) {
        folderJob?.cancel()
        folderJob = viewModelScope.launch {
            _ui.update { it.copy(folderBusy = true) }
            try { queryFolder(entry.uri, entry, nested = path.size > 1); _ui.update { it.copy(path = path) } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { _ui.update { it.copy(folderError = message(e)) } }
            finally { _ui.update { it.copy(folderBusy = false) } }
        }
    }
    fun disconnect(tree: String = app.value.tree) = action {
        localPath = emptyList()
        cancelOpen()
        folderJob?.cancelAndJoin()
        grants.withLock {
            prefs.updateLibrary { library ->
                library.copy(roots = library.roots.filterNot { it.tree == tree },
                    favorites = library.favorites.filterNot { treeUri(it.path.first()) == tree })
            }
            releaseUnusedGrants()
        }
        recentHistory.background()
        if (drive.options.value.selected) {
            drive.options.value.root?.uri?.let(::loadRoot)
            return@action
        }
        folderBooks.clear()
        _ui.update { it.copy(path = emptyList(), entries = emptyList(), folderError = null, sheet = null) }
    }
    fun clearCache() = action {
        if (ui.value.preparing != null) return@action
        recentHistory.clear()
        folderBooks.clear()
        withContext(Dispatchers.IO) { epubStore.clear(setOfNotNull(ui.value.epubReader?.document?.file, ui.value.changedEpub?.document?.file)) }
        withContext(Dispatchers.IO) { store.clear(setOfNotNull(ui.value.reader?.document?.version)); pdfStore.clear(setOfNotNull(ui.value.pdfReader?.document?.file, ui.value.changedPdf?.document?.file)); imageStore.clear(); thumbnails.clear() }
        _ui.update { it.copy(sheet = null) }
    }
    fun chooseResume(resume: Boolean) = action {
        val book = ui.value.resume ?: return@action
        _ui.update { it.copy(resume = null) }
        // A failed or cancelled reopen must not discard the last successful session.
        if (resume) openBook(book) else dao.consumeCandidate()
    }
    private var externalLaunch = false
    fun openExternal(intent: android.content.Intent) {
        if (intent.action != android.content.Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        externalLaunch = true
        cancelOpen()
        val request = entryRequest
        clearError()
        action {
            val entry = try {
                require(uri.scheme == "content")
                withContext(Dispatchers.IO) { folders.info(uri.toString()) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (request == entryRequest) _ui.update { it.copy(error = message(e)) }
                return@action
            }
            if (request != entryRequest) return@action
            if (!entry.supported) { _ui.update { it.copy(error = "TXT·EPUB·PDF·이미지·압축파일을 선택해 주세요.") }; return@action }
            pendingGrant = if (intent.flags and android.content.Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0) entry.uri to uri else null
            dismissReadingEnd()
            _ui.update { it.copy(resume = null, screen = "folder", sheet = null, txtSettingsOrigin = null,
                imageSettingsOrigin = null, imagePagesOrigin = null, epubSettingsOrigin = null, pdfSettingsOrigin = null) }
            open(entry, standalone = true)
        }
    }
    fun openBook(book: Book) {
        if (book.sourceKey.startsWith("detached:")) {
            _ui.update { it.copy(error = "원본 파일을 다시 연결해 주세요.", missingBook = book) }
            return
        }
        val request = ++entryRequest
        viewModelScope.launch {
            try {
                val entry = withContext(Dispatchers.IO) { folders.info(book.uri) }
                if (request == entryRequest) open(entry, existing = book)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (request == entryRequest) _ui.update { it.copy(error = message(e), missingBook = book.takeUnless { it.uri.startsWith(PREFIX) }) } }
        }
    }
    private fun openEpub(entry: DocumentEntry, existing: Book?) {
        ++entryRequest
        openJob?.cancel()
        val generation = ++openGeneration
        ui.value.changedEpub?.document?.close()
        _ui.update { it.copy(changedEpub = null, preparing = "EPUB 확인 중", error = null, failedEntry = entry, sheet = null) }
        openJob = viewModelScope.launch {
            var document: EpubDocument? = null
            var retained = false
            try {
                flushPosition()
                val original = existing ?: dao.source(folders.key(entry.uri))
                val file = folders.localFile(entry) ?: epubStore.prepare { folders.open(entry.uri) }
                document = epubEngine.open(file)
                ensureActive()
                if (generation != openGeneration) return@launch
                val book = (original ?: Book(UUID.randomUUID().toString(), folders.key(entry.uri), entry.uri, entry.name, ""))
                    .copy(uri = entry.uri, name = entry.name, sourceKey = folders.key(entry.uri), format = "EPUB", version = file.nameWithoutExtension,
                        sourceHash = file.nameWithoutExtension, length = file.length(), pageCount = if (document.fixed) document.publication.readingOrder.size else null,
                        charset = "", charsetOverride = null)
                val saved = dao.epubPosition(book.id, book.version)
                val opened = OpenEpub(book, document, decodeEpubLocator(saved?.locator), initialCompleted = saved?.completed == true)
                if (original != null && original.sourceHash.isNotBlank() && original.sourceHash != book.sourceHash) {
                    _ui.update { it.copy(changedEpub = opened, preparing = null) }
                } else showEpub(opened)
                retained = true
                withContext(Dispatchers.IO) { epubStore.trim(setOfNotNull(file, ui.value.epubReader?.document?.file)) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == openGeneration) _ui.update { it.copy(preparing = null, error = message(e)) } }
            finally {
                if (!retained) document?.close()
                if (generation == openGeneration) _ui.update { it.copy(preparing = null) }
            }
        }
    }
    private suspend fun showEpub(prepared: OpenEpub) {
        val opened = prepared.copy(book = associateFolder(prepared.book))
        flushPosition(); epubReader.close(); pdfReader.close(); imageReader.close(); cancelSearch(); marksJob?.cancel()
        activeSession = 0; textSave.reset()
        epubReader.show(opened)
        _ui.update { it.copy(reader = null, pdfReader = null, imageReader = null, epubReader = opened, changedEpub = null,
            preparing = null, sheet = null, missingBook = null, error = null) }
        if (opened.book.uri.startsWith(PREFIX)) return
        val thumbnailGeneration = thumbnails.generation
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (!opened.document.closed.get()) {
                        val cover = opened.document.publication.coverFitting(android.util.Size(128, 160))
                        if (cover != null) try { thumbnails.save(folders.info(opened.book.uri), cover, thumbnailGeneration) } finally { cover.recycle() }
                    }
                }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { /* Cover is optional. */ }
        }
    }
    fun acceptEpubChange(accept: Boolean) = action {
        val opened = ui.value.changedEpub ?: return@action
        _ui.update { it.copy(changedEpub = null) }
        if (accept) showEpub(opened.copy(initial = null)) else opened.document.close()
    }
    private var reconnectTarget: Pair<Long, Book>? = null
    fun beginReconnect() {
        reconnectTarget = ui.value.missingBook?.let { ++entryRequest to it }
        clearError()
    }
    fun finishReconnect(uri: Uri?) {
        val (request, book) = reconnectTarget ?: return
        reconnectTarget = null
        if (uri == null || request != entryRequest) return
        action {
            val entry = withContext(Dispatchers.IO) {
                if (book.format == "IMAGE_FOLDER") folders.checkFolder(uri) { ensureActive() }
                else folders.info(uri.toString())
            }
            val sameSource = dao.source(folders.key(entry.uri))
            if (request != entryRequest) return@action
            if (sameSource != null && sameSource.id != book.id) {
                _ui.update { it.copy(error = "선택한 항목에는 이미 별도의 독서 기록이 있습니다. 최근 읽기에서 해당 항목을 열어 주세요.") }
            } else {
                pendingGrant = entry.uri to uri
                open(entry, existing = book, standalone = true)
            }
        }
    }
    fun open(entry: DocumentEntry, override: String? = null, existing: Book? = null, standalone: Boolean = false) {
        clearError()
        if (!ui.value.hasReader) readerChrome.value = true
        if (entry.epub && !entry.directory) { openEpub(entry, existing); return }
        if (entry.directory || entry.image || entry.archive || existing?.format == "IMAGE_FOLDER") { openImages(entry, existing, standalone); return }
        ++entryRequest
        openJob?.cancel()
        val generation = ++openGeneration
        endOpenTrace()
        openTrace = generation.toInt()
        android.os.Trace.beginAsyncSection("OpenText", generation.toInt())
        openJob = viewModelScope.launch {
            flushPosition()
            _ui.update { it.copy(preparing = "파일 확인 중", error = null, failedEntry = entry, sheet = null) }
            var knownBook = existing
            try {
                val original = existing ?: dao.source(folders.key(entry.uri))
                knownBook = original
                val remote = folders.localFile(entry)
                fun input() = remote?.inputStream() ?: folders.open(entry.uri)
                val isPdf = withContext(Dispatchers.IO) { PdfStore.signature(input()) }
                if (isPdf) {
                    val file = remote ?: pdfStore.prepare { input() }
                    withContext(Dispatchers.IO) { pdfStore.trim(setOfNotNull(file, ui.value.pdfReader?.document?.file, ui.value.changedPdf?.document?.file)) }
                    val document = pdfEngine.open(file) { phase -> if (generation == openGeneration) _ui.update { it.copy(preparing = phase) } }
                    var retained = false
                    try {
                        ensureActive()
                        val old = original?.let { dao.pdfPosition(it.id, it.version) }
                        val book = (original ?: Book(UUID.randomUUID().toString(), folders.key(entry.uri), entry.uri, entry.name, ""))
                            .copy(name = entry.name, uri = entry.uri, sourceKey = folders.key(entry.uri), format = "PDF", pageCount = document.pages.size,
                                version = document.version, sourceHash = document.version, length = file.length(), charset = "", charsetOverride = null)
                        val saved = dao.pdfPosition(book.id, book.version)
                        val opened = OpenPdf(book, document, (saved?.locator() ?: old?.locator()?.copy(completed = false) ?: PdfLocator()).constrained(document.pages.size))
                        if (original != null && original.sourceHash.isNotEmpty() && original.sourceHash != book.sourceHash) {
                            _ui.update { it.copy(changedPdf = opened, preparing = null) }
                        } else showPdf(opened)
                        retained = true; endOpenTrace()
                    } finally { if (!retained) withContext(NonCancellable) { document.close() } }
                    return@launch
                }
                if (entry.pdf) throw PdfFailure("PDF 형식이 아닌 파일입니다. 원본 파일을 확인해 주세요.")
                val oldPosition = original?.let { dao.position(it.id, it.version) }
                val job = currentCoroutineContext()
                var lastProgress = 0L
                val document = withContext(Dispatchers.IO) {
                    (if (remote == null) store else driveTexts).prepare(::input, override ?: original?.charsetOverride,
                        setOfNotNull(ui.value.reader?.document?.version), progress = { p ->
                            val now = System.nanoTime()
                            if (now - lastProgress > 100_000_000 && generation == openGeneration) {
                                lastProgress = now; _ui.update { it.copy(preparing = p.phase) }
                            }
                        }, check = { job.ensureActive() })
                }
                ensureActive()
                val book = (original ?: Book(UUID.randomUUID().toString(), folders.key(entry.uri), entry.uri, entry.name, ""))
                    .copy(name = entry.name, uri = entry.uri, sourceKey = folders.key(entry.uri), charset = document.charset, charsetOverride = override ?: original?.charsetOverride,
                        version = document.version, sourceHash = document.sourceHash, length = document.length, format = "TXT", pageCount = null)
                val position = dao.position(book.id, document.version)
                val opened = OpenBook(book, document, position)
                if (original != null && original.version.isNotEmpty() && original.version != document.version) {
                    val mapped = remap(document, oldPosition ?: ReadingPosition(original.id, original.version, 0), job)
                    endOpenTrace()
                    _ui.update { it.copy(preparing = null, changed = ChangedBook(opened.copy(initial = mapped.first), mapped.second)) }
                } else showReader(opened)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == openGeneration) {
                endOpenTrace()
                val inaccessible = !entry.uri.startsWith(PREFIX) && (e is java.io.FileNotFoundException || e is SecurityException)
                _ui.update { it.copy(error = message(e), missingBook = if (inaccessible) knownBook else null) }
            } }
            finally { if (generation == openGeneration) _ui.update { it.copy(preparing = null) } }
        }
    }
    private fun openImages(entry: DocumentEntry, existing: Book?, standalone: Boolean) {
        ++entryRequest; openJob?.cancel(); val generation = ++openGeneration
        openJob = viewModelScope.launch {
            flushPosition()
            _ui.update { it.copy(preparing = "이미지 확인 중", error = null, failedEntry = entry, sheet = null) }
            var source: ImageSource? = null
            var retained = false
            try {
                val folder = if (entry.directory || existing?.format == "IMAGE_FOLDER") entry else if (entry.image && !standalone && existing?.format != "IMAGE_SINGLE") withContext(Dispatchers.IO) { runCatching { folders.parentPath(entry.uri, ui.value.path) { ensureActive() }.lastOrNull() }.getOrNull() } else null
                val origin = folder ?: entry
                val key = folders.key(origin.uri)
                val original = existing ?: dao.source(key)
                val remote = origin.uri.startsWith(PREFIX)
                val images = if (remote) withContext(Dispatchers.IO) { ImageStore(drive.directory) } else imageStore
                val phaseChanged: (String) -> Unit = { phase ->
                    if (generation == openGeneration) _ui.update { it.copy(preparing = phase) }
                }
                source = if (folder != null || entry.image) {
                    val children = if (folder == null) listOf(entry) else withContext(Dispatchers.IO) {
                        folders.list(folder.uri, folder.id) { ensureActive() }
                    }
                    val load: (suspend (DocumentEntry) -> File)? = if (!remote) null else {
                        val pages = children.filter { !it.directory && it.image }
                        val total = if (pages.any { it.size == null }) null else pages.sumOf { it.size!! }
                        val pass = DownloadPermit(origin.name, folder != null, total)
                        suspend fun fetch(page: DocumentEntry) = drive.file(page, pass)
                        ::fetch
                    }
                    ImageSource.folder(container, images, children, folders, load)
                } else if (remote) ImageSource.archiveFile(container, images, drive.file(entry), phaseChanged)
                else ImageSource.archive(container, images, { folders.open(entry.uri) }, original?.sourceHash, phaseChanged)
                ensureActive()
                val pages = source.pages.value
                val book = (original ?: Book(UUID.randomUUID().toString(), key, origin.uri, origin.name, ""))
                    .copy(sourceKey = key, uri = origin.uri, name = origin.name, format = if (folder != null) "IMAGE_FOLDER" else if (entry.image) "IMAGE_SINGLE" else "IMAGE_ARCHIVE",
                        pageCount = pages.size, version = source.version, sourceHash = source.version, length = pages.size.toLong(), charset = "", charsetOverride = null)
                // A folder can return to a previous file listing. Its latest page URI
                // takes precedence over an older position saved for that listing.
                val saved = if (folder != null && original != null && original.version != book.version) {
                    dao.imagePosition(original.id, original.version) ?: dao.imagePosition(book.id, book.version)
                } else dao.imagePosition(book.id, book.version) ?: original?.let { dao.imagePosition(it.id, it.version) }
                val explicit = if (entry.image && folder != null) pages.indexOfFirst { it.key == entry.uri }.takeIf { it >= 0 } else null
                val initial = (explicit?.let { ImageLocator(page = it) } ?: saved?.locator() ?: ImageLocator()).constrained(pages)
                if (remote && (folder != null || entry.image)) source.measure(initial.page)
                ensureActive()
                val opened = OpenImages(book, source, initial)
                val changed = original != null && original.version != source.version && explicit == null &&
                    (folder == null || saved != null && pages.none { it.key == saved.pageKey })
                if (changed) _ui.update { it.copy(changedImages = opened, preparing = null) }
                else showImages(opened)
                retained = true
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == openGeneration) _ui.update { it.copy(error = message(e), missingBook = existing.takeIf { !entry.uri.startsWith(PREFIX) && (e is SecurityException || e is java.io.FileNotFoundException) }) } }
            finally {
                if (!retained) source?.close()
                if (generation == openGeneration) _ui.update { it.copy(preparing = null) }
            }
        }
    }
    private suspend fun showImages(prepared: OpenImages) {
        val opened = prepared.copy(book = associateFolder(prepared.book))
        flushPosition(); epubReader.close(); pdfReader.close(); imageReader.close(); cancelSearch(); marksJob?.cancel()
        activeSession = 0; textSave.reset()
        imageReader.show(opened)
        val thumbnailGeneration = thumbnails.generation
        if (!opened.book.uri.startsWith(PREFIX)) viewModelScope.launch {
            try {
                val entry = withContext(Dispatchers.IO) { folders.info(opened.book.uri) }
                val cover = opened.source.thumbnail(0)
                try { thumbnails.save(entry, cover, thumbnailGeneration) } finally { cover.recycle() }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { /* Preview is optional. */ }
        }
        _ui.update { it.copy(reader = null, pdfReader = null, epubReader = null, imageReader = opened, changedImages = null,
            preparing = null, sheet = null, missingBook = null, error = null) }
    }
    fun acceptImageChange(mode: String) = action {
        val opened = ui.value.changedImages ?: return@action
        _ui.update { it.copy(changedImages = null) }
        if (mode == "cancel") opened.source.close()
        else showImages(if (mode == "first") opened.copy(initial = ImageLocator().constrained(opened.source.pages.value)) else opened)
    }
    private suspend fun remap(doc: TextDocument, old: ReadingPosition, job: kotlin.coroutines.CoroutineContext): Pair<ReadingPosition, Boolean> = withContext(Dispatchers.IO) {
        val query = old.before + old.after
        if (query.isNotEmpty()) {
            val file = File(container.cacheDir, "remap-${UUID.randomUUID()}")
            try {
                val found = doc.search(query, file, check = { job.ensureActive() })
                if (found.count == 1L) return@withContext old.copy(version = doc.version, offset = found.at(0) + old.before.length, layoutKey = "", fraction = 0f) to true
            } finally { file.delete() }
        }
        val oldBook = dao.book(old.bookId)
        val ratio = if ((oldBook?.length ?: 0) > 0) old.offset.toDouble() / oldBook!!.length else 0.0
        old.copy(version = doc.version, offset = (ratio * doc.length).toLong().coerceIn(0, doc.length), layoutKey = "", fraction = 0f) to false
    }
    fun acceptChange(accept: Boolean) = action {
        val change = ui.value.changed ?: return@action
        _ui.update { it.copy(changed = null) }
        if (accept) showReader(change.opened)
    }
    private suspend fun showPdf(prepared: OpenPdf) {
        val opened = prepared.copy(book = associateFolder(prepared.book))
        flushPosition(); epubReader.close(); pdfReader.close(); imageReader.close(); cancelSearch(); marksJob?.cancel(); activeSession = 0; textSave.reset()
        pdfReader.show(opened)
        _ui.update { it.copy(reader = null, imageReader = null, epubReader = null, pdfReader = opened, changedPdf = null, preparing = null, sheet = null, missingBook = null, error = null) }
    }
    fun acceptPdfChange(mode: String) = action {
        val value = ui.value.changedPdf ?: return@action
        _ui.update { it.copy(changedPdf = null) }
        if (mode == "cancel") value.document.close()
        else showPdf(if (mode == "first") value.copy(initial = PdfLocator()) else value)
    }
    private suspend fun showReader(prepared: OpenBook) {
        val opened = prepared.copy(book = associateFolder(prepared.book))
        flushPosition()
        epubReader.close(); pdfReader.close(); imageReader.close()
        activeSession = 0; sequence = 0; textSave.reset(opened.initial); searchOrigin = null
        _locator.value = opened.initial?.offset ?: 0
        cancelSearch(); marksJob?.cancel(); _seek.value = null
        _progressDisplay.value = ReadingProgress.text(opened.initial?.offset ?: 0, opened.document.length, opened.initial?.completed == true)
        _progress.value = _progressDisplay.value.fraction?.toFloat() ?: 0f
        _ui.update { it.copy(reader = opened, imageReader = null, pdfReader = null, epubReader = null, sheet = null, info = null, missingBook = null, preparing = null, error = null, changed = null, searchHits = emptyList(), searchResult = null, searchQuery = "", searchPageStart = 0) }
        marksJob = viewModelScope.launch { dao.bookmarks(opened.book.id).collect { _bookmarks.value = it } }
    }
    fun cancelOpen() {
        ++entryRequest; ++openGeneration; openJob?.cancel(); endOpenTrace()
        _ui.update {
            val end = it.readingEnd
            it.copy(preparing = null, readingEnd = if (end?.loading == true && end.opening) end.copy(opening = false) else end)
        }
    }
    fun readerReady(token: String) {
        if (activeSession != 0L || activationToken == token) return
        val opened = ui.value.reader?.takeIf { it.token == token } ?: return
        endOpenTrace()
        activationToken = token
        textActivation = viewModelScope.launch {
            try {
                if (ui.value.reader?.token != token) return@launch
                val revision = activateBook(opened.book)
                if (ui.value.reader?.token != token) { dao.consumeRevision(revision); return@launch }
                activeSession = revision
                textSave.flush()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                _ui.update { it.copy(error = "독서 기록을 시작하지 못했습니다. 저장 공간을 확인하고 책을 다시 열어 주세요.") }
            } finally { if (activationToken == token) activationToken = null }
        }
    }
    fun position(offset: Long, layout: String, fraction: Float, completed: Boolean) {
        val reader = ui.value.reader ?: return
        val at = offset.coerceIn(0, reader.document.length)
        textSave.report(ReadingPosition(reader.book.id, reader.document.version, at, layoutKey = layout, fraction = fraction, completed = completed))
        _locator.value = at
        _progressDisplay.value = ReadingProgress.text(at, reader.document.length, completed)
        _progress.value = _progressDisplay.value.fraction?.toFloat() ?: 0f
    }
    suspend fun flushPosition() {
        epubReader.capture(); epubReader.flush()
        pdfReader.flush(); imageReader.flush()
        if (activationToken != null) textActivation?.join()
        textSave.flush()
    }
    private suspend fun saveTextPosition(p: ReadingPosition): Boolean {
        if (activeSession == 0L) return false
        val reader = ui.value.reader ?: return false
        if (reader.book.id != p.bookId || reader.document.version != p.version) return false
        val session = activeSession; val seq = ++sequence
        try {
            val context = withContext(Dispatchers.IO) {
                try { reader.document.context(p.offset) } catch (_: java.io.IOException) { p.before to p.after }
            }
            HistoryTiming.measure("HistoryPosition") {
                dao.save(p.copy(before = context.first, after = context.second, session = session, sequence = seq))
            }
            return activeSession == session
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            _ui.update { it.copy(error = "읽던 위치를 저장하지 못했습니다. 저장 공간을 확인해 주세요.") }
            return false
        }
    }
    fun background() {
        recentHistory.background()
        if (ui.value.readingEnd?.loading == false) readingEndJob?.cancel()
        action { flushPosition() }
    }
    fun closeReader() = action {
        val remote = currentBook?.uri?.startsWith(PREFIX) == true
        if (BuildConfig.BUILD_TYPE == "benchmark" && ui.value.screen == "recent") HistoryTiming.request("HistoryReturn")
        settingsScope.value = SettingsScope.COMMON
        dismissReadingEnd()
        cancelOpen(); cancelSearch()
        HistoryTiming.measure("HistoryFinalFlush") { flushPosition() }
        epubReader.close(); pdfReader.close(); imageReader.close(); dao.consumeCandidate(); activeSession = 0; marksJob?.cancel()
        _ui.update { it.copy(reader = null, imageReader = null, pdfReader = null, epubReader = null, sheet = null, searchResult = null, searchHits = emptyList(), searchQuery = "") }
        textSave.reset(); searchOrigin = null; _seek.value = null
        if (remote) drive.downloads.clean()
    }
    private fun readerToken() = ui.value.reader?.token ?: ui.value.pdfReader?.token ?: ui.value.imageReader?.token ?: ui.value.epubReader?.token
    fun loadReadingEnd(token: String) {
        if (readerToken() != token) return
        val previous = ui.value.readingEnd
        if (previous?.token == token && (previous.loading || previous.opening)) return
        val book = currentBook ?: return
        val knownPath = ui.value.path
        readingEndJob?.cancel()
        _ui.update { it.copy(readingEnd = previous?.takeIf { end -> end.token == token }?.copy(loading = true) ?: ReadingEnd(token)) }
        readingEndJob = viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    val path = folders.parentPath(book.uri, knownPath) { ensureActive() }
                    val parent = path.lastOrNull()
                    val entries = if (parent == null) emptyList() else sortEntries(folders.list(parent.uri, parent.id) { ensureActive() }, settings.value.sortFor(entryKey(parent.uri)))
                    val current = folders.info(book.uri)
                    val next = nextReadingEntry(entries, current.id) { folder ->
                        folderBooks.containsImages(folder) { ensureActive() }
                    }
                    ReadingEnd(token, loading = false, next = next, path = path, entries = entries)
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { ReadingEnd(token, loading = false, error = "다음 항목을 확인하지 못했어요. 폴더에서 파일과 접근 권한을 확인해 주세요.") }
            if (readerToken() == token) {
                result.path.lastOrNull()?.let { recentHistory.rememberListing(it, result.entries) }
                val queued = ui.value.readingEnd?.confirmsQueuedOpen(result) == true
                _ui.update { if (it.readingEnd?.token == token) it.copy(readingEnd = result) else it }
                if (queued) readNext(token)
                // Publish Next first. A slow or unavailable sibling must not hold up navigation.
                val parent = result.path.lastOrNull() ?: return@launch
                if (!book.isVolume()) return@launch
                val position = try { folderBooks.position(parent, result.entries, book.sourceKey) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
                if (position != null && readerToken() == token) _ui.update { state ->
                    val end = state.readingEnd
                    if (end?.token == token) state.copy(readingEnd = end.copy(folderPosition = position)) else state
                }
            }
        }
    }
    private fun dismissReadingEnd() { readingEndJob?.cancel(); _ui.update { it.copy(readingEnd = null) } }
    fun readNext(token: String, encoding: String? = null) {
        val before = ui.value
        val end = before.readingEnd ?: return
        val next = end.next ?: return
        if (end.token != token || readerToken() != token || end.opening || (end.error != null && encoding == null)) return
        if (end.loading) {
            if (end.canOpen && encoding == null) _ui.update { it.copy(readingEnd = end.copy(opening = true)) }
            return
        }
        val sameStorage = next.uri.startsWith(PREFIX) == drive.options.value.selected
        _ui.update {
            val opening = it.copy(readingEnd = end.copy(opening = true, error = null))
            if (sameStorage) opening.copy(path = end.path, entries = end.entries, screen = "folder", folderError = null)
            else opening
        }
        if (ui.value.epubReader?.token == token) epubReader.finish()
        open(next, encoding)
        openJob?.invokeOnCompletion { cause ->
            _ui.update { state ->
                if (state.readingEnd?.token != token) state
                else if (readerToken() != token) state.copy(readingEnd = null)
                else if (state.error != null || cause is CancellationException) {
                    val action = if (state.error == null) end else end.copy(error = "다음 파일을 열지 못했어요. 폴더 목록을 다시 확인해 주세요.")
                    state.copy(readingEnd = action, path = before.path, entries = before.entries, screen = before.screen, folderError = before.folderError)
                } else state.copy(readingEnd = end)
            }
        }
    }
    fun seek(offset: Long) { _seek.value = SeekRequest(offset) }
    fun seekPercent(percent: Float) {
        val reader = ui.value.reader ?: return
        seek((reader.document.length * percent.coerceIn(0f, 1f)).toLong())
        sheet(null)
    }
    fun toggleBookmark() = action {
        val reader = ui.value.reader ?: return@action
        val at = latest?.offset ?: 0
        val existing = bookmarks.value.firstOrNull { it.version == reader.document.version && it.offset == at }
        if (existing != null) dao.deleteBookmark(existing.id)
        else withContext(Dispatchers.IO) {
            val context = reader.document.context(at)
            dao.addBookmark(Bookmark(UUID.randomUUID().toString(), reader.book.id, reader.document.version, at, reader.document.excerpt(at), context.first, context.second))
        }
    }
    fun deleteBookmark(id: String) = action { dao.deleteBookmark(id) }
    fun openBookmark(mark: Bookmark) = action {
        val reader = ui.value.reader ?: return@action
        if (mark.version == reader.document.version) { seek(mark.offset); sheet(null); return@action }
        val old = ReadingPosition(mark.bookId, mark.version, mark.offset, mark.before, mark.after)
        val (mapped, exact) = remap(reader.document, old, currentCoroutineContext())
        if (exact) { seek(mapped.offset); sheet(null) }
        else _ui.update { it.copy(error = "이 책갈피는 이전 본문에 있습니다. 현재 본문에서 같은 문장을 찾지 못해 기록을 그대로 보관합니다.") }
    }
    fun forget(book: Book) = action { grants.withLock { dao.forget(book.id); releaseUnusedGrants() }; _ui.update { it.copy(sheet = null) } }
    fun search(query: String) {
        searchJob?.cancel(); val generation = ++searchGeneration
        val previousResult = ui.value.searchResult
        viewModelScope.launch(Dispatchers.IO) { previousResult?.file?.delete() }
        _ui.update { it.copy(searchQuery = query, searching = query.isNotBlank(), searchError = null, searchHits = emptyList(), searchResult = null, searchIndex = 0, searchScanned = 0f, searchPageStart = 0) }
        if (query.isBlank()) return
        if (query.codePointCount(0, query.length) > 256) { _ui.update { it.copy(searching = false, searchError = "검색어는 256자까지 입력할 수 있습니다.") }; return }
        val reader = ui.value.reader ?: return
        searchJob = viewModelScope.launch {
            val context = currentCoroutineContext()
            val dir = File(container.cacheDir, "search").apply { mkdirs() }
            try {
                var firstSent = false
                val output = File(dir, UUID.randomUUID().toString())
                val result = withContext(Dispatchers.IO) {
                    reader.document.search(query, output, check = { context.ensureActive() }, progress = { at, count ->
                        if (generation == searchGeneration) {
                            if (!firstSent && count > 0) {
                                firstSent = true
                                val partial = SearchResult(output, count)
                                val first = partial.page(0).map { it to reader.document.excerpt(it) }
                                _ui.update { if (generation == searchGeneration) it.copy(searchHits = first) else it }
                            }
                            _ui.update {
                                if (generation != searchGeneration) it
                                else it.copy(searchScanned = if (reader.document.length == 0L) 1f else at.toFloat() / reader.document.length)
                            }
                        }
                    })
                }
                val hits = withContext(Dispatchers.IO) { result.page(0).map { it to reader.document.excerpt(it) } }
                if (generation == searchGeneration) _ui.update { it.copy(searchResult = result, searchHits = hits, searching = false) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == searchGeneration) _ui.update { it.copy(searching = false, searchError = message(e)) } }
        }
    }
    fun cancelSearch() { searchJob?.cancel(); ++searchGeneration; _ui.update { it.copy(searching = false) } }
    fun searchResult(index: Long) = action {
        val result = ui.value.searchResult ?: return@action
        if (result.count == 0L) return@action
        val actual = index.coerceIn(0, result.count - 1)
        try {
            val at = withContext(Dispatchers.IO) { result.at(actual) }
            if (ui.value.searchResult == result) { _ui.update { it.copy(searchIndex = actual, sheet = null) }; seek(at) }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { if (ui.value.searchResult == result) _ui.update { it.copy(searchError = message(e)) } }
    }
    fun moreSearch() = action {
        val result = ui.value.searchResult ?: return@action
        val doc = ui.value.reader?.document ?: return@action
        val start = ui.value.searchPageStart + 100
        if (start >= result.count) return@action
        try {
            val hits = withContext(Dispatchers.IO) { result.page(start).map { it to doc.excerpt(it) } }
            if (ui.value.searchResult == result) _ui.update { it.copy(searchIndex = start, searchPageStart = start, searchHits = hits) }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { if (ui.value.searchResult == result) _ui.update { it.copy(searchError = message(e)) } }
    }
    fun returnFromSearch() {
        searchOrigin?.let(::seek)
        searchOrigin = null
        search("")
        sheet(null)
    }
    fun retryEncoding(entry: DocumentEntry, encoding: String) {
        val state = ui.value
        if (state.encodingTarget != entry) return
        val end = state.readingEnd
        if (end?.error != null && end.next?.uri == entry.uri && end.token == readerToken()) readNext(end.token, encoding)
        else open(entry, encoding, state.reader?.book?.takeIf { it.uri == entry.uri })
    }
    override fun onCleared() { epubReader.dispose(); ui.value.changedEpub?.document?.close(); pdfEngine.dispose(); imageReader.opened?.source?.close(); ui.value.changedImages?.source?.close(); super.onCleared() }
    suspend fun encodingPreview(entry: DocumentEntry, encoding: String): String = withContext(Dispatchers.IO) {
        (folders.localFile(entry)?.inputStream() ?: folders.open(entry.uri)).use { input ->
            val reader = java.io.InputStreamReader(input, java.nio.charset.Charset.forName(encoding))
            val chars = CharArray(240); val n = reader.read(chars)
            if (n < 0) "빈 문서입니다." else String(chars, 0, n).removePrefix("\uFEFF")
        }
    }
}
