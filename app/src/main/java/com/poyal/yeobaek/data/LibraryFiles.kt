package com.poyal.yeobaek.data

import android.content.ContentResolver
import android.net.Uri
import androidx.core.net.toUri
import android.provider.DocumentsContract as Documents
import android.provider.DocumentsContract.Document
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

internal class LibraryProblem(message: String) : IOException(message)
internal fun problem(message: String): Nothing = throw LibraryProblem(message)
internal fun treeUri(entry: DocumentEntry): String {
    val uri = entry.uri.toUri()
    return Documents.buildTreeDocumentUri(uri.authority, Documents.getTreeDocumentId(uri)).toString()
}

internal fun checkLibraryName(name: String) {
    if (name.isBlank() || name != name.trim() || name == "." || name == ".." ||
        name.any { it.isISOControl() || it == '/' || it == '\\' })
        problem("앞뒤 공백, 경로 기호, 빈 이름은 사용할 수 없습니다.")
}

internal fun alternateName(entry: DocumentEntry, used: Set<String>): String {
    val dot = entry.name.lastIndexOf('.').takeIf { !entry.directory && it > 0 } ?: entry.name.length
    val lower = used.mapTo(hashSetOf()) { it.lowercase() }
    return generateSequence(1) { it + 1 }.map {
        entry.name.take(dot) + " ($it)" + entry.name.drop(dot)
    }.first { it.lowercase() !in lower }
}

internal fun sameStorage(a: DocumentEntry, b: DocumentEntry): Boolean {
    val left = a.uri.toUri()
    val right = b.uri.toUri()
    if (left.authority != right.authority) return false
    return if (left.authority == "com.android.externalstorage.documents")
        a.id.substringBefore(':') == b.id.substringBefore(':')
    else treeUri(a) == treeUri(b)
}

internal data class FileBatch(val parent: List<DocumentEntry>, val items: List<DocumentEntry>)
internal data class VerifiedCopy(
    val source: DocumentEntry, val target: DocumentEntry,
    val destination: List<DocumentEntry>, val bytes: Long,
)

private typealias Inventory = Map<List<String>, DocumentEntry>

/** Ignore provider IDs and traversal order, both of which may change on move.
 * Length prefixes preserve path segments even with unusual provider names.
 */
internal fun inventoryDigest(entries: Map<List<String>, DocumentEntry>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    fun field(value: String) {
        val bytes = value.toByteArray()
        digest.update(bytes.size.toString().toByteArray())
        digest.update(':'.code.toByte())
        digest.update(bytes)
    }
    for ((path, item) in entries.entries.sortedBy { it.key.joinToString("\u0000") }) {
        field(path.size.toString())
        path.forEach(::field)
        field(if (item.directory) "directory" else "file")
        if (!item.directory) {
            field(item.size.toString())
            field(item.modified.toString())
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** All calls run on IO under the library operation lock. Use document IDs, never filesystem paths. */
internal class LibraryFiles(
    private val resolver: ContentResolver,
    private val folders: FolderSource,
    private val preferences: Preferences,
    private val dao: LibraryDao,
    private val settings: ReaderSettingsStore,
) {
    private fun key(entry: DocumentEntry) = folders.key(entry.uri)
    private fun uri(entry: DocumentEntry) = entry.uri.toUri()
    private fun members(parent: DocumentEntry) = folders.rawChildren(parent)
    fun names(parent: DocumentEntry) = members(parent).mapTo(hashSetOf()) { it.name }
    private suspend fun library() = preferences.app.first().library

    fun writable(entry: DocumentEntry): Boolean {
        if (!entry.uri.startsWith("content://") || !Documents.isTreeUri(uri(entry))) return false
        return resolver.persistedUriPermissions.any { it.uri.toString() == treeUri(entry) && it.isWritePermission }
    }

    private fun requireWrite(entry: DocumentEntry) {
        if (!writable(entry)) problem("쓰기 권한이 없습니다. 시작 폴더 관리에서 이 폴더를 다시 연결해 주세요.")
    }

    private fun supports(entry: DocumentEntry, flag: Int): Boolean =
        resolver.query(uri(entry), arrayOf(Document.COLUMN_FLAGS), null, null, null)?.use {
            it.moveToFirst() && it.getInt(0) and flag != 0
        } == true

    private fun child(parent: DocumentEntry, result: Uri?): DocumentEntry {
        if (result == null) problem("저장소에서 작업을 완료하지 못했습니다.")
        // Some providers return an ID under the old tree grant after a move.
        return folders.info(Documents.buildDocumentUriUsingTree(uri(parent), Documents.getDocumentId(result)).toString())
    }

    private fun available(parent: DocumentEntry, name: String, except: DocumentEntry? = null) {
        checkLibraryName(name)
        if (members(parent).any { it.name.equals(name, ignoreCase = true) && it.id != except?.id })
            problem("같은 이름의 항목이 있습니다. 다른 이름을 입력해 주세요.")
    }

    private fun checkCurrent(parent: DocumentEntry, item: DocumentEntry) {
        requireWrite(parent)
        val current = members(parent).firstOrNull { key(it) == key(item) }
        if (current == null || current.name != item.name || current.directory != item.directory ||
            !item.directory && (current.modified != item.modified || current.size != item.size))
            problem("항목이 변경되었습니다. 새로고침한 뒤 다시 선택해 주세요.")
    }

    fun create(parent: DocumentEntry, name: String): DocumentEntry {
        requireWrite(parent)
        available(parent, name)
        if (!supports(parent, Document.FLAG_DIR_SUPPORTS_CREATE)) problem("이 위치에는 폴더를 만들 수 없습니다.")
        return child(parent, Documents.createDocument(resolver, uri(parent), Document.MIME_TYPE_DIR, name))
    }

    suspend fun destinations(path: List<DocumentEntry>): List<DocumentEntry> {
        if (path.isNotEmpty()) return folders.list(path.last().uri, path.last().id).filter { it.directory }
        // Resolve each grant only when entered. An offline SD card must not block other roots.
        return library().roots.map { root ->
            val tree = root.tree.toUri()
            val id = Documents.getTreeDocumentId(tree)
            DocumentEntry(id, Documents.buildDocumentUriUsingTree(tree, id).toString(), root.name,
                true, null, null, Document.MIME_TYPE_DIR)
        }
    }

    fun readableRoots(): Set<String> = resolver.persistedUriPermissions.filter { it.isReadPermission }
        .mapTo(hashSetOf()) { it.uri.toString() }

    fun destinationError(batch: FileBatch, path: List<DocumentEntry>): String? {
        val target = path.lastOrNull() ?: return "이동할 시작 폴더를 선택해 주세요."
        if (key(batch.parent.last()) == key(target)) return "같은 폴더로 이동할 수 없습니다."
        if (batch.items.any { item -> path.any { key(it) == key(item) } }) return "자기 자신이나 하위 폴더로 이동할 수 없습니다."
        if (!writable(target)) return "쓰기 권한이 없습니다. 시작 폴더를 다시 연결해 주세요."
        if (!supports(target, Document.FLAG_DIR_SUPPORTS_CREATE)) return "이 폴더에는 파일을 추가할 수 없습니다."
        return null
    }

    /** Paths here are lists of display names relative to one selected item. Bound cycles and memory. */
    private suspend fun snapshot(entry: DocumentEntry): Inventory {
        val result = linkedMapOf<List<String>, DocumentEntry>()
        val seen = hashSetOf<String>()
        val job = currentCoroutineContext()
        fun visit(node: DocumentEntry, path: List<String>) {
            job.ensureActive()
            if (path.size > 128 || result.size >= 100_000) problem("하위 항목이 너무 많습니다. 폴더를 나눠서 이동해 주세요.")
            if (!seen.add(key(node)) || result.put(path, node) != null) problem("중복된 이름 또는 순환 폴더가 있습니다.")
            if (node.directory) members(node).forEach { visit(it, path + it.name) }
        }
        visit(entry, emptyList())
        return result
    }

    private suspend fun originals(parent: DocumentEntry, entry: DocumentEntry): Inventory {
        checkCurrent(parent, entry)
        val before = snapshot(entry)
        if (entry.directory) {
            val library = library()
            val protected = library.roots.map { tree ->
                val grant = tree.tree.toUri()
                "${grant.authority}:${Documents.getTreeDocumentId(grant)}"
            }.toSet() + library.trash.map { key(it.bucket) }
            if (before.values.any { key(it) in protected }) problem("시작 폴더나 휴지통을 포함한 폴더는 변경할 수 없습니다.")
        }
        return before
    }

    private fun moveNative(parent: DocumentEntry, entry: DocumentEntry, to: DocumentEntry): DocumentEntry {
        requireWrite(to)
        available(to, entry.name)
        if (!supports(entry, Document.FLAG_SUPPORTS_MOVE)) problem("이 저장소는 파일 이동을 지원하지 않습니다. 원본을 유지했습니다.")
        return child(to, Documents.moveDocument(resolver, uri(entry), uri(parent), uri(to)))
    }

    suspend fun rename(batch: FileBatch, name: String) {
        val item = batch.items.single()
        val parent = batch.parent.last()
        val before = originals(parent, item)
        available(parent, name, item)
        if (item.name == name) return
        if (!supports(item, Document.FLAG_SUPPORTS_RENAME)) problem("이 저장소는 이름 변경을 지원하지 않습니다.")
        val renamed = child(parent, Documents.renameDocument(resolver, uri(item), name))
        relocate(before, renamed, batch.parent)
    }

    private suspend fun digest(entry: DocumentEntry, target: DocumentEntry? = null): Pair<Long, ByteArray> {
        val hash = MessageDigest.getInstance("SHA-256")
        var bytes = 0L
        val job = currentCoroutineContext()
        folders.open(entry.uri).use { input ->
            val output = target?.let {
                resolver.openOutputStream(uri(it), "w") ?: problem("새 파일을 쓸 수 없습니다.")
            }
            output.use {
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    job.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    hash.update(buffer, 0, n)
                    it?.write(buffer, 0, n)
                    bytes += n
                }
            }
        }
        if (entry.size != null && entry.size >= 0 && bytes != entry.size) problem("파일 길이가 달라 원본을 유지했습니다.")
        return bytes to hash.digest()
    }

    private suspend fun compare(source: DocumentEntry, target: DocumentEntry, copying: Boolean): Long {
        val (bytes, expected) = digest(source, if (copying) target else null)
        val (read, actual) = digest(if (copying) folders.info(target.uri) else target)
        if (read != bytes || !actual.contentEquals(expected)) problem("복사본이 일치하지 않아 원본을 유지했습니다.")
        return bytes
    }

    suspend fun move(batch: FileBatch, entry: DocumentEntry, path: List<DocumentEntry>, newName: String?): VerifiedCopy? {
        destinationError(batch, path)?.let { problem(it) }
        val source = batch.parent.last()
        val target = path.last()
        val before = originals(source, entry)
        if (before.values.any { key(it) == key(target) }) problem("하위 폴더로 이동할 수 없습니다.")
        if (newName == null && sameStorage(source, target) && supports(entry, Document.FLAG_SUPPORTS_MOVE)) {
            val moved = moveNative(source, entry, target)
            relocate(before, moved, path)
            return null
        }
        val created = mutableMapOf<List<String>, DocumentEntry>()
        val createdIds = hashSetOf<String>()
        val originalIds = before.values.mapTo(hashSetOf(), ::key)
        val occupied = members(target).mapTo(hashSetOf(), ::key)
        var bytes = 0L
        for ((relative, node) in before) {
            val parent = if (relative.isEmpty()) target else created.getValue(relative.dropLast(1))
            val name = if (relative.isEmpty()) newName ?: entry.name else node.name
            if (relative.isEmpty()) available(parent, name) else checkLibraryName(name)
            val copy = child(parent, Documents.createDocument(resolver, uri(parent),
                if (node.directory) Document.MIME_TYPE_DIR else node.mime.ifBlank { "application/octet-stream" }, name))
            if (copy.name != name || copy.directory != node.directory || key(copy) in originalIds ||
                key(copy) in occupied || !createdIds.add(key(copy)))
                problem("대상 저장소에서 이름을 유지할 수 없습니다. 원본을 유지했습니다.")
            created[relative] = copy
            if (!node.directory) bytes += compare(node, copy, true)
        }
        return VerifiedCopy(entry, folders.info(created.getValue(emptyList()).uri), path, bytes)
    }

    /** Re-read both trees after the decision dialog. Do not trust a stale verification. */
    suspend fun finishCopy(batch: FileBatch, copy: VerifiedCopy, delete: Boolean) {
        val before = originals(batch.parent.last(), copy.source)
        val after = snapshot(folders.info(copy.target.uri))
        if (before.keys != after.keys) problem("폴더 내용이 달라 원본을 유지했습니다.")
        for ((path, node) in before) {
            val other = after.getValue(path)
            if (other.directory != node.directory) problem("복사본의 형식이 다릅니다.")
            if (!node.directory) compare(node, other, false)
        }
        if (originals(batch.parent.last(), copy.source) != before || snapshot(folders.info(copy.target.uri)) != after)
            problem("검증 도중 내용이 변경되어 원본을 유지했습니다.")
        if (delete) erase(copy.source) else park(batch.parent, copy.source, before, true)
        relocate(before, copy.target, copy.destination)
    }

    suspend fun trash(batch: FileBatch, item: DocumentEntry) =
        park(batch.parent, item, originals(batch.parent.last(), item), false)

    private suspend fun park(path: List<DocumentEntry>, item: DocumentEntry, before: Inventory, moved: Boolean) {
        val parent = path.last()
        if (!supports(item, Document.FLAG_SUPPORTS_MOVE)) problem("이 저장소는 휴지통으로 이동할 수 없습니다. 원본은 유지됩니다.")
        val root = folders.root(treeUri(parent))
        val keys = before.values.mapTo(hashSetOf(), ::key)
        val hidden = if (moved) emptySet() else dao.exportBooks().filter { it.sourceKey in keys }.mapTo(hashSetOf()) { it.id }
        val links = if (moved) emptyList() else library().favorites.filter { key(it.path.last()) in keys }
        val files = before.values.filterNot { it.directory }
        val bytes = if (files.any { it.size == null || it.size < 0 }) null else files.sumOf { it.size!! }
        // A unique, registered container per item keeps the original name, even for duplicate names.
        val bucket = create(root, "여백 휴지통 " + UUID.randomUUID())
        val record = TrashItem(item, LibraryPath(path), bucket, bytes = bytes, moved = moved,
            hiddenBooks = hidden, savedFavorites = links,
            inventoryDigest = if (item.directory) inventoryDigest(before) else null)
        preferences.updateLibrary { it.copy(trash = it.trash + record) }
        folders.trashKeys = folders.trashKeys + key(bucket)
        val stored = try { moveNative(parent, item, bucket) } catch (e: Exception) {
            if (members(bucket).isEmpty()) removeBucket(record)
            throw e
        }
        preferences.updateLibrary { library ->
            library.copy(trash = library.trash.map { if (it.bucket == bucket) it.copy(stored = stored) else it },
                favorites = library.favorites - links.toSet())
        }
        if (!moved) relocate(before, stored, listOf(root, bucket))
    }

    private fun stored(record: TrashItem): DocumentEntry {
        requireWrite(record.bucket)
        val item = members(record.bucket).singleOrNull()
        if (item == null || item.name != record.original.name || item.directory != record.original.directory ||
            record.stored?.let { it.id != item.id || !it.directory && (item.size != it.size || item.modified != it.modified) } == true)
            problem("휴지통 내용이 바뀌었습니다. 저장소의 원본을 확인해 주세요.")
        return item
    }

    suspend fun restore(record: TrashItem, path: List<DocumentEntry>) {
        val item = stored(record)
        val target = path.last()
        if (!sameStorage(record.bucket, target)) problem("원래 저장소에서 복원할 폴더를 선택해 주세요.")
        val before = snapshot(item)
        val restored = moveNative(record.bucket, item, target)
        if (!record.moved) {
            relocate(before, restored, path)
            val links = record.savedFavorites.mapNotNull { link ->
                val suffix = link.path.drop(record.parent.path.size + 1)
                val newPath = (path + restored).toMutableList()
                for (old in suffix) {
                    newPath += members(newPath.last()).singleOrNull { it.name == old.name } ?: return@mapNotNull null
                }
                LibraryPath(newPath)
            }
            preferences.updateLibrary { it.copy(favorites = (it.favorites + links).distinctBy { link -> key(link.path.last()) }) }
        }
        removeBucket(record)
    }

    private fun erase(item: DocumentEntry) {
        requireWrite(item)
        if (!supports(item, Document.FLAG_SUPPORTS_DELETE) || !Documents.deleteDocument(resolver, uri(item)))
            problem("저장소에서 삭제를 완료하지 못했습니다.")
    }

    private suspend fun removeBucket(record: TrashItem) {
        // Never recursively delete a container that might have received unrelated documents.
        if (members(record.bucket).isNotEmpty()) problem("휴지통에 다른 항목이 있어 유지했습니다.")
        erase(record.bucket)
        preferences.updateLibrary { it.copy(trash = it.trash.filterNot { row -> row.bucket == record.bucket }) }
        folders.trashKeys = folders.trashKeys - key(record.bucket)
    }

    suspend fun purge(record: TrashItem) {
        if (record !in library().trash) problem("휴지통 목록을 다시 확인해 주세요.")
        if (members(record.bucket).isNotEmpty()) {
            val item = stored(record)
            // A provider's recursive delete also removes documents added outside the app.
            if (item.directory && record.inventoryDigest != inventoryDigest(snapshot(item)))
                problem("휴지통의 폴더 내용이 바뀌었거나 확인할 수 없습니다. 먼저 복원해 확인해 주세요.")
            erase(item)
        }
        val hidden = record.hiddenBooks.mapNotNull { dao.book(it) }
        if (hidden.isNotEmpty()) dao.relocate(hidden.map { it.copy(sourceKey = "detached:" + it.id) }, emptyMap())
        removeBucket(record)
    }

    /** Keep stable Room book IDs. Provider document IDs may all change, including image page keys. */
    private suspend fun relocate(before: Inventory, entry: DocumentEntry, path: List<DocumentEntry>) {
        val after = snapshot(entry)
        if (before.keys != after.keys) problem("이동 후 하위 항목이 달라 독서 기록을 모두 연결하지 못했습니다.")
        val changes = before.map { (relative, old) -> key(old) to after.getValue(relative) }.toMap()
        val aliases = changes.mapValues { key(it.value) }
        val pages = before.mapNotNull { (relative, old) ->
            val next = after.getValue(relative)
            if (!old.directory && old.image && old.uri != next.uri) old.uri to next.uri else null
        }.toMap()
        val paths = before.entries.associate { (relative, old) -> key(old) to relative }
        fun parents(relative: List<String>): List<DocumentEntry> =
            path + relative.indices.map { after.getValue(relative.take(it)) }
        val records = dao.exportBooks().filter { it.sourceKey in changes }
        val foldersByBook = records.associate { it.id to key(parents(paths.getValue(it.sourceKey)).last()) }
        dao.relocate(records.map { book ->
            val next = changes.getValue(book.sourceKey)
            book.copy(sourceKey = key(next), uri = next.uri, name = next.name,
                folder = parents(paths.getValue(book.sourceKey)).joinToString(" / ") { it.name })
        }, pages)
        settings.update { s ->
            s.copy(
                folders = s.folders.mapValues { aliases[it.value] ?: it.value } + foldersByBook,
                overrides = s.overrides.mapKeys { (scope, _) ->
                    val id = scope.removePrefix("folder:").substringBeforeLast(':')
                    if (scope.startsWith("folder:") && id in aliases) "folder:${aliases[id]}:${scope.substringAfterLast(':')}" else scope
                },
                crops = s.crops.mapKeys { (id, _) ->
                    pages[id.substringAfter(':')]?.let { id.substringBefore(':') + ":" + it } ?: id
                },
                folderSorts = s.folderSorts.mapKeys { aliases[it.key] ?: it.key },
                foldCompleted = s.foldCompleted.mapKeys { aliases[it.key] ?: it.key },
            )
        }
        preferences.updateLibrary { data ->
            data.copy(favorites = data.favorites.map { link ->
                val old = key(link.path.last())
                val relative = paths[old] ?: return@map link
                LibraryPath(parents(relative) + changes.getValue(old))
            })
        }
    }
}
