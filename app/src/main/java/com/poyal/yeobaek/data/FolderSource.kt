package com.poyal.yeobaek.data

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import com.poyal.yeobaek.drive.*
import java.io.File
import java.io.FileNotFoundException
import java.text.Collator
import java.util.Locale

@kotlinx.serialization.Serializable
data class DocumentEntry(val id: String, val uri: String, val name: String, val directory: Boolean, val size: Long?, val modified: Long?, val mime: String) {
    val epub get() = name.endsWith(".epub", true) || mime == "application/epub+zip"
    val txt get() = name.endsWith(".txt", true) || mime == "text/plain"
    val pdf get() = name.endsWith(".pdf", true) || mime == "application/pdf"
    val image get() = isImageDocument(name, mime)
    val archive get() = com.poyal.yeobaek.image.ImageFormats.archive(name) || mime in setOf("application/zip", "application/x-rar-compressed", "application/vnd.rar", "application/x-7z-compressed")
    val supported get() = epub || txt || pdf || image || archive
    val formatLabel get() = when { epub -> "EPUB"; pdf -> "PDF"; image -> "이미지"; archive -> "압축 이미지"; else -> "TXT" }
}
private val imageTypes = setOf("image/jpeg", "image/png", "image/webp", "image/bmp", "image/gif")
private fun isImageDocument(name: String, mime: String) = com.poyal.yeobaek.image.ImageFormats.image(name) || mime in imageTypes

private interface DocumentSource {
    fun info(uri: String): DocumentEntry
    fun children(tree: String, parentId: String, checkActive: () -> Unit): List<DocumentEntry>
    fun hasImages(folder: DocumentEntry, checkActive: () -> Unit): Boolean
    fun parentPath(uri: String, knownPath: List<DocumentEntry>, checkActive: () -> Unit): List<DocumentEntry>
    fun key(uri: String): String
    suspend fun localFile(entry: DocumentEntry): File? = null
}

private class DriveDocuments(private val drive: DriveLibrary) : DocumentSource {
    override fun info(uri: String) = drive.current().resolve(uri).entry
    override fun children(tree: String, parentId: String, checkActive: () -> Unit): List<DocumentEntry> {
        if (tree.substringAfterLast('/') != parentId) invalidFolder()
        return drive.current().children(tree, checkActive)
    }
    override fun hasImages(folder: DocumentEntry, checkActive: () -> Unit) =
        drive.current().hasImages(folder.uri, checkActive)
    override fun parentPath(uri: String, knownPath: List<DocumentEntry>, checkActive: () -> Unit) =
        drive.current().resolve(uri, checkActive).path.dropLast(1)
    override fun key(uri: String) = driveKey(uri)
    override suspend fun localFile(entry: DocumentEntry) = drive.file(entry)
}

class FolderSource internal constructor(resolver: ContentResolver, drive: DriveLibrary?) {
    constructor(resolver: ContentResolver) : this(resolver, null)
    private val device = SafDocuments(resolver)
    @Volatile var trashKeys: Set<String> = emptySet()
    private val remote = drive?.let(::DriveDocuments)
    private fun source(uri: String): DocumentSource =
        if (uri.startsWith(PREFIX)) remote ?: invalidFolder() else device
    fun root(tree: String) = if (tree.startsWith(PREFIX)) info(tree) else device.root(tree)
    fun info(uri: String) = source(uri).info(uri)
    fun key(uri: String) = source(uri).key(uri)
    fun checkFolder(uri: Uri, checkActive: () -> Unit) = device.checkFolder(uri, checkActive)
    fun list(tree: String, parentId: String, checkActive: () -> Unit = {}) =
        sortEntries(children(tree, parentId, checkActive), FolderSort.NAME)
    internal fun rawChildren(parent: DocumentEntry) = device.children(parent.uri, parent.id) {}
    internal fun children(tree: String, parentId: String, checkActive: () -> Unit) =
        source(tree).children(tree, parentId, checkActive).let { entries ->
            val hidden = trashKeys
            if (hidden.isEmpty()) entries else entries.filterNot { it.directory && key(it.uri) in hidden }
        }
    internal fun hasImages(folder: DocumentEntry, checkActive: () -> Unit) =
        source(folder.uri).hasImages(folder, checkActive)
    fun parentPath(uri: String, knownPath: List<DocumentEntry>, checkActive: () -> Unit = {}) =
        source(uri).parentPath(uri, knownPath, checkActive)
    fun recordedParent(bookUri: String, parentKey: String): DocumentEntry? =
        if (bookUri.startsWith(PREFIX)) parentPath(bookUri, emptyList()).lastOrNull()?.takeIf { key(it.uri) == parentKey }
        else device.recordedParent(bookUri, parentKey)
    fun persistRead(uri: Uri) = device.persistRead(uri)
    fun persistFolder(uri: Uri) = device.persistFolder(uri)
    fun releaseUnused(home: String, books: List<String>) = device.releaseUnused(home, books.filterNot { it.startsWith(PREFIX) })
    suspend fun localFile(entry: DocumentEntry) = source(entry.uri).localFile(entry)
    fun open(uri: String) = device.open(uri)
}

private class SafDocuments(private val resolver: ContentResolver) : DocumentSource {
    private val projection = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
    fun root(tree: String): DocumentEntry {
        val uri = Uri.parse(tree)
        return info(DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri)).toString())
    }
    override fun info(uri: String): DocumentEntry {
        val parsed = Uri.parse(uri)
        require(parsed.scheme == "content") { "콘텐츠 파일만 열 수 있습니다." }
        if (runCatching { DocumentsContract.getDocumentId(parsed) }.isFailure) {
            return resolver.query(parsed, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (!c.moveToFirst()) throw FileNotFoundException()
                val name = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                val size = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                DocumentEntry(uri, uri, if (name >= 0) c.getString(name) ?: "이름 없는 파일" else "이름 없는 파일", false,
                    if (size >= 0 && !c.isNull(size)) c.getLong(size) else null, null, resolver.getType(parsed).orEmpty())
            } ?: throw FileNotFoundException()
        }
        return resolver.query(parsed, projection, null, null, null)?.use { c ->
        if (!c.moveToFirst()) throw FileNotFoundException("파일을 찾을 수 없습니다.")
        DocumentEntry(c.getString(0), uri, c.getString(1) ?: "이름 없는 파일", c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR,
            if (c.isNull(3)) null else c.getLong(3), if (c.isNull(4)) null else c.getLong(4), c.getString(2) ?: "")
        } ?: throw FileNotFoundException("파일 정보를 읽지 못했습니다.")
    }
    fun list(tree: String, parentId: String, checkActive: () -> Unit = {}): List<DocumentEntry> {
        val collator = Collator.getInstance(Locale.KOREAN)
        return children(tree, parentId, checkActive).sortedWith { a, b ->
            if (a.directory != b.directory) if (a.directory) -1 else 1
            else naturalCompare(a.name, b.name, collator)
        }
    }
    override fun children(tree: String, parentId: String, checkActive: () -> Unit): List<DocumentEntry> {
        val treeUri = Uri.parse(tree)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        return resolver.query(children, projection, null, null, null)?.use { c ->
            buildList<DocumentEntry> {
                while (c.moveToNext()) {
                    checkActive()
                    if (size >= 20_000) throw SourceLimit("폴더 하나에서 표시할 수 있는 항목은 20,000개까지입니다.")
                    val id = c.getString(0)
                    val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                    val mime = c.getString(2).orEmpty()
                    add(DocumentEntry(id, uri.toString(), c.getString(1) ?: "이름 없는 파일",
                        mime == DocumentsContract.Document.MIME_TYPE_DIR,
                        if (c.isNull(3)) null else c.getLong(3), if (c.isNull(4)) null else c.getLong(4), mime))
                }
            }
        } ?: throw FileNotFoundException("폴더 목록을 읽지 못했습니다.")
    }
    /** An image volume can have thousands of pages. Avoid sorting or allocating a page list. */
    override fun hasImages(folder: DocumentEntry, checkActive: () -> Unit): Boolean {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder.uri.toUri(), folder.id)
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE)
        return resolver.query(children, columns, null, null, null)?.use { cursor ->
            if (cursor.count > 20_000) throw SourceLimit("폴더 하나에서 표시할 수 있는 항목은 20,000개까지입니다.")
            while (cursor.moveToNext()) {
                checkActive()
                val mime = cursor.getString(1).orEmpty()
                if (mime != DocumentsContract.Document.MIME_TYPE_DIR && isImageDocument(cursor.getString(0).orEmpty(), mime)) return@use true
            }
            false
        } ?: throw FileNotFoundException("폴더 목록을 읽지 못했습니다.")
    }
    fun checkFolder(uri: Uri, checkActive: () -> Unit): DocumentEntry {
        val entry = root(uri.toString())
        list(uri.toString(), entry.id, checkActive)
        return entry
    }
    /** Resolve from the document itself so recent/resumed books do not use an unrelated UI folder. */
    override fun parentPath(uri: String, knownPath: List<DocumentEntry>, checkActive: () -> Unit): List<DocumentEntry> {
        val document = Uri.parse(uri)
        if (DocumentsContract.isTreeUri(document)) {
            val id = DocumentsContract.getDocumentId(document)
            val rootId = DocumentsContract.getTreeDocumentId(document)
            if (id == rootId) return emptyList()
            val ids = try { DocumentsContract.findDocumentPath(resolver, document)?.path }
                catch (_: UnsupportedOperationException) { null }
                catch (_: IllegalArgumentException) { null }
            val rootIndex = ids?.indexOf(rootId) ?: -1
            if (ids != null && rootIndex >= 0 && ids.lastOrNull() == id) {
                return ids.subList(rootIndex, ids.lastIndex).map {
                    info(DocumentsContract.buildDocumentUriUsingTree(document, it).toString())
                }
            }
        }
        // Some providers do not implement findDocumentPath. Verify membership before falling back.
        for (index in knownPath.indices.reversed()) {
            val parent = knownPath[index]
            if (parent.uri.toUri().authority != document.authority) continue
            if (key(parent.uri) != key(uri) && list(parent.uri, parent.id, checkActive).any { key(it.uri) == key(uri) }) {
                return knownPath.take(index + 1)
            }
        }
        // A standalone document grant has no accessible siblings outside a known folder.
        if (!DocumentsContract.isTreeUri(document)) return emptyList()
        throw java.io.IOException("문서가 있는 폴더를 확인하지 못했습니다.")
    }
    fun persistRead(uri: Uri) = resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)

    fun persistFolder(uri: Uri) {
        try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (_: SecurityException) {
            persistRead(uri)
        }
    }
    fun releaseUnused(home: String, books: List<String>) {
        val required = mutableSetOf(home)
        for (book in books) {
            required += book
            val uri = Uri.parse(book)
            if (DocumentsContract.isTreeUri(uri)) {
                required += DocumentsContract.buildTreeDocumentUri(uri.authority, DocumentsContract.getTreeDocumentId(uri)).toString()
            }
        }
        for (grant in resolver.persistedUriPermissions) {
            if (grant.uri.toString() !in required) {
                val flags = (if (grant.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                    (if (grant.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
                try { resolver.releasePersistableUriPermission(grant.uri, flags) }
                catch (_: SecurityException) { /* The provider already revoked this grant. */ }
            }
        }
    }
    fun open(uri: String) = resolver.openInputStream(Uri.parse(uri)) ?: throw FileNotFoundException("원본을 열 수 없습니다.")
    /** Reuse the parent document ID recorded at open time, even for providers with opaque IDs. */
    fun recordedParent(bookUri: String, parentKey: String): DocumentEntry? {
        val tree = bookUri.toUri()
        val prefix = "${tree.authority}:"
        if (!DocumentsContract.isTreeUri(tree) || !parentKey.startsWith(prefix)) return null
        return info(DocumentsContract.buildDocumentUriUsingTree(tree, parentKey.removePrefix(prefix)).toString())
    }
    override fun key(uri: String): String = Uri.parse(uri).let { parsed ->
        runCatching { "${parsed.authority}:${DocumentsContract.getDocumentId(parsed)}" }.getOrElse { "content:$uri" }
    }
}

fun sortEntries(entries: List<DocumentEntry>, sort: FolderSort): List<DocumentEntry> {
    val collator = Collator.getInstance(Locale.KOREAN)
    return entries.sortedWith { a, b ->
        if (a.directory != b.directory) if (a.directory) -1 else 1
        else {
            val order = when (sort) {
                FolderSort.NAME -> 0
                FolderSort.MODIFIED -> (b.modified ?: Long.MIN_VALUE).compareTo(a.modified ?: Long.MIN_VALUE)
                FolderSort.SIZE -> (b.size ?: Long.MIN_VALUE).compareTo(a.size ?: Long.MIN_VALUE)
            }
            order.takeIf { it != 0 } ?: naturalCompare(a.name, b.name, collator)
        }
    }
}

internal fun naturalCompare(a: String, b: String, collator: Collator): Int {
    var i = 0; var j = 0
    while (i < a.length && j < b.length) {
        if (a[i].isDigit() && b[j].isDigit()) {
            val ai = i; val bj = j
            while (i < a.length && a[i].isDigit()) i++
            while (j < b.length && b[j].isDigit()) j++
            val av = a.substring(ai, i).trimStart('0').ifEmpty { "0" }
            val bv = b.substring(bj, j).trimStart('0').ifEmpty { "0" }
            val c = av.length.compareTo(bv.length).takeIf { it != 0 } ?: av.compareTo(bv)
            if (c != 0) return c
        } else {
            val c = collator.compare(a[i].toString(), b[j].toString())
            if (c != 0) return c
            i++; j++
        }
    }
    return a.length.compareTo(b.length)
}
