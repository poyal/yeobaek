package com.poyal.yeobaek.drive

import com.poyal.yeobaek.data.DocumentEntry
import com.poyal.yeobaek.txt.TextStore
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val GIB = 1024L * 1024 * 1024
internal val budgets = listOf(1, 3, 5, 10, 20)
internal data class DownloadQuestion(val name: String, val size: Long?, val answer: CompletableDeferred<Boolean>)
internal data class Transfer(val name: String, val bytes: Long, val total: Long?, val cancel: () -> Unit)

/** A permit lives only as long as the selected book. All pages of one episode share it. */
internal class DownloadPermit(val title: String, val episode: Boolean = false, val total: Long? = null) {
    var approved = false
    var declined = false
}

internal class DriveDownloads(
    val directory: File,
    private val needsConsent: () -> Boolean,
    private val budget: () -> Long,
    private val protected: () -> Set<File> = { emptySet() },
) {
    val question = MutableStateFlow<DownloadQuestion?>(null)
    val progress = MutableStateFlow<Transfer?>(null)
    val usage = MutableStateFlow(0L)
    private val writing = Mutex()
    @Volatile private var generation = 0L
    private val media get() = File(directory, "originals")
    private val files get() = directory.walkTopDown().filter { it.isFile && it.extension != "part" }

    fun invalidate() {
        generation++
        question.value?.answer?.complete(false)
        progress.value?.cancel?.invoke()
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        writing.withLock {
            if (directory.exists() && !directory.deleteRecursively()) throw DriveError("임시 파일 일부를 지우지 못했습니다.")
            usage.value = 0
        }
    }

    suspend fun clean() = withContext(Dispatchers.IO) {
        writing.withLock {
            media.listFiles()?.forEach { folder ->
                folder.listFiles()?.filter { it.extension == "part" }?.forEach { it.delete() }
                if (folder.isDirectory && folder.list()?.isEmpty() == true) folder.delete()
            }
            trim(null)
        }
    }

    private var added = 0
    private fun trim(keep: File?) {
        val limit = budget()
        if (keep != null && ++added < 32 && usage.value + keep.length() <= limit) {
            usage.value += keep.length()
            return
        }
        added = 0
        var used = files.sumOf { it.length() }
        if (used > limit) {
            val pins = protected()
            val originals = media.walkTopDown().filter { it.isFile && it != keep && it !in pins && it.extension != "part" }
            val derived = if (keep != null) emptySequence() else sequenceOf("images", "text").flatMap { type ->
                File(directory, type).listFiles().orEmpty().asSequence().filterNot { it in pins }
            }
            val candidates = originals + derived
            for (file in candidates.sortedBy { it.lastModified() }) {
                if (used <= limit) break
                val bytes = if (file.isDirectory) file.walk().filter { it.isFile }.sumOf { it.length() } else file.length()
                if (file.deleteRecursively()) {
                    used -= bytes
                    if (file.parentFile?.parentFile == media) file.parentFile?.delete()
                }
            }
        }
        usage.value = used
    }

    private suspend fun permit(pass: DownloadPermit, left: Long?) {
        if (pass.declined) throw CancellationException("download declined")
        if (pass.approved || !needsConsent()) return
        val request = DownloadQuestion(pass.title, if (pass.episode) pass.total else left, CompletableDeferred())
        question.value = request
        try {
            pass.approved = request.answer.await()
            if (!pass.approved) {
                pass.declined = true
                throw CancellationException("download declined")
            }
        } finally { question.compareAndSet(request, null) }
    }

    private fun limit(entry: DocumentEntry) = when {
        entry.image -> GIB / 4
        entry.archive -> Long.MAX_VALUE
        entry.pdf -> 2 * GIB
        entry.epub -> GIB
        else -> TextStore.MAX_SOURCE
    }

    private suspend fun checksum(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                md.update(buffer, 0, n)
            }
        }
        return hex(md.digest())
    }

    suspend fun obtain(tree: DriveTree, entry: DocumentEntry, pass: DownloadPermit, valid: () -> Boolean): File =
        withContext(Dispatchers.IO) {
            val epoch = generation
            val job = coroutineContext.job
            fun check() {
                job.ensureActive()
                if (generation != epoch || !valid()) throw CancellationException("Drive disconnected")
            }
            writing.withLock {
                val found = tree.resolve(entry.uri, ::check)
                val item = found.item
                if (!item.capabilities.canDownload || item.directory || !found.entry.supported)
                    throw DriveError("소유자가 다운로드를 허용한 책만 읽을 수 있습니다.")
                if (found.entry.name != entry.name || found.entry.mime != entry.mime)
                    throw DriveError("파일 정보가 변경됐습니다. 새로고침해 주세요.")
                val max = limit(found.entry)
                val total = found.entry.size
                if (total != null && total > max) throw DriveError("이 형식에서 지원하는 파일 크기를 초과했습니다.")
                val version = item.version ?: item.sha256Checksum ?: throw DriveError("파일 버전을 확인할 수 없습니다.")
                val dir = File(media, hash(driveKey(entry.uri) + "/" + version))
                val saved = dir.listFiles()?.firstOrNull { it.isFile && it.extension != "part" }
                if (saved != null && (total == null || saved.length() == total) &&
                    (item.sha256Checksum == null || item.sha256Checksum == saved.nameWithoutExtension) &&
                    checksum(saved) == saved.nameWithoutExtension) {
                    check()
                    saved.setLastModified(System.currentTimeMillis())
                    return@withLock saved
                }
                if (!dir.mkdirs() && !dir.isDirectory) throw DriveError("임시 저장 공간을 준비할 수 없습니다.")
                val part = File(dir, "${UUID.randomUUID()}.part")
                val md = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(64 * 1024)
                var copied = 0L
                var lastUpdate = 0L
                var retry = false
                try {
                    if (total != null && dir.usableSpace < total) throw DriveError("책을 받을 저장 공간이 부족합니다.")
                    part.outputStream().buffered().use { output ->
                        do {
                            check()
                            permit(pass, total?.minus(copied))
                            check()
                            val start = copied
                            var paused = false
                            try {
                                tree.api.media(item.id, copied).use { input ->
                                    while (true) {
                                        check()
                                        val now = System.nanoTime()
                                        if (now - lastUpdate >= 150_000_000 || lastUpdate == 0L) {
                                            if (!pass.approved && needsConsent()) { paused = true; break }
                                            lastUpdate = now
                                            progress.value = Transfer(entry.name, copied, total) { job.cancel() }
                                        }
                                        val n = input.read(buffer)
                                        if (n == -1) break
                                        copied += n
                                        if (copied > max || (total != null && copied > total))
                                            throw DriveError("받은 파일 크기가 올바르지 않습니다.")
                                        output.write(buffer, 0, n)
                                        md.update(buffer, 0, n)
                                    }
                                }
                            } catch (e: IOException) {
                                if (retry || pass.approved || !needsConsent()) throw e
                                retry = true
                                paused = true
                            }
                            if (!paused) break
                            progress.value = null
                            if (start != copied || copied > 0) {
                                val fresh = tree.resolve(entry.uri, ::check).item
                                if (fresh.version != item.version || !fresh.capabilities.canDownload)
                                    throw DriveError("다운로드 중 파일이 변경됐습니다.")
                            }
                        } while (true)
                    }
                    check()
                    val actual = hex(md.digest())
                    if (total != null && copied != total || item.sha256Checksum != null && actual != item.sha256Checksum)
                        throw DriveError("파일을 온전히 받지 못했습니다. 다시 시도해 주세요.")
                    val after = tree.resolve(entry.uri, ::check).item
                    if (after.version != item.version || !after.capabilities.canDownload)
                        throw DriveError("다운로드 중 원본이 변경됐습니다. 다시 시도해 주세요.")
                    val suffix = when { entry.epub -> ".epub"; entry.pdf -> ".pdf"; else -> "" }
                    val target = File(dir, actual + suffix)
                    check()
                    Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    if (saved != null && saved != target) saved.delete()
                    if (saved != null) added = 32
                    trim(target)
                    target
                } catch (e: IOException) {
                    check()
                    if (e is DriveError) throw e
                    throw DriveError("파일을 받지 못했습니다. 네트워크와 저장 공간을 확인해 주세요.")
                } finally {
                    progress.value = null
                    part.delete()
                    if (dir.list()?.isEmpty() == true) dir.delete()
                }
            }
        }
}
