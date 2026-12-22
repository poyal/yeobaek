package com.poyal.yeobaek.e2e

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException

/** Private synthetic storage exposed only through DocumentsUI / explicit SAF grants.
 * Two trees force copy + verification. Renames and moves change the whole subtree's IDs.
 */
class LibraryProvider : DocumentsProvider() {
    companion object {
        const val AUTHORITY = "com.poyal.yeobaek.e2e.library"
        val trees = listOf("ShelfQA", "BoxQA")
        fun storage(context: Context) = File(context.filesDir.canonicalFile, "saf-fixture")
        @Volatile var fault: String? = null
        @Volatile var stalled = false
    }
    private val base get() = storage(requireNotNull(context))
    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_TITLE, Root.COLUMN_FLAGS, Root.COLUMN_MIME_TYPES, Root.COLUMN_ICON,
            Root.COLUMN_AVAILABLE_BYTES))
        for (tree in trees) if (File(base, tree).isDirectory) {
            result.newRow().add(Root.COLUMN_ROOT_ID, tree).add(Root.COLUMN_DOCUMENT_ID, tree)
                .add(Root.COLUMN_TITLE, tree)
                .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD or Root.FLAG_LOCAL_ONLY)
                .add(Root.COLUMN_ICON, android.R.drawable.ic_menu_agenda)
                .add(Root.COLUMN_AVAILABLE_BYTES, base.usableSpace)
                .add(Root.COLUMN_MIME_TYPES, "*/*")
        }
        return result
    }

    private fun file(id: String): File {
        if (id.substringBefore('/') !in trees || id.split('/').any { it.isBlank() || it == "." || it == ".." })
            throw FileNotFoundException()
        val f = File(base, id)
        if (f.canonicalFile != f || !f.exists()) throw FileNotFoundException()
        return f
    }
    private fun id(f: File) = f.relativeTo(base).path
    private fun checkWrite(f: File) {
        if (fault == "denied" || (fault == "partial" && f.name == "02.txt")) throw SecurityException()
    }
    private fun target(parent: File, name: String): File {
        checkWrite(parent)
        require(name.isNotBlank() && name !in listOf(".", "..") && '/' !in name)
        val f = File(parent, name)
        if (f.exists()) throw FileNotFoundException("Occupied")
        return f
    }
    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
        documentId.startsWith("$parentDocumentId/") && runCatching { file(documentId) }.isSuccess

    private fun cursor(projection: Array<out String>?) = MatrixCursor(projection ?: arrayOf(
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_FLAGS,
        Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED))

    private fun MatrixCursor.include(f: File) {
        val type = when {
            f.isDirectory -> Document.MIME_TYPE_DIR
            f.extension == "txt" -> "text/plain"
            f.extension == "png" -> "image/png"
            else -> "application/octet-stream"
        }
        var flags = if (f.isDirectory) Document.FLAG_DIR_SUPPORTS_CREATE else Document.FLAG_SUPPORTS_WRITE
        if (f.parentFile != base) flags = flags or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME or Document.FLAG_SUPPORTS_MOVE
        if (fault == "readonly") flags = 0
        if (fault == "copy") flags = flags and Document.FLAG_SUPPORTS_MOVE.inv()
        newRow().add(Document.COLUMN_DOCUMENT_ID, id(f)).add(Document.COLUMN_DISPLAY_NAME, f.name)
            .add(Document.COLUMN_SIZE, if (f.isDirectory) null else f.length())
            .add(Document.COLUMN_LAST_MODIFIED, f.lastModified()).add(Document.COLUMN_MIME_TYPE, type)
            .add(Document.COLUMN_FLAGS, flags)
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        cursor(projection).apply { include(file(documentId)) }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor =
        cursor(projection).apply {
            if (fault == "offline" && parentDocumentId == trees.first()) throw FileNotFoundException()
            for (f in file(parentDocumentId).listFiles() ?: throw FileNotFoundException()) include(f)
        }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val f = file(documentId)
        if ('w' in mode) {
            checkWrite(f)
            if (fault == "full") throw FileNotFoundException("ENOSPC")
            if (fault == "stall") {
                stalled = true
                try {
                    repeat(300) {
                        if (fault != "stall") return ParcelFileDescriptor.open(f, ParcelFileDescriptor.parseMode(mode))
                        Thread.sleep(100)
                    }
                    throw FileNotFoundException("Timeout")
                } finally { stalled = false }
            }
        }
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.parseMode(mode))
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val f = target(file(parentDocumentId), displayName)
        check(if (mimeType == Document.MIME_TYPE_DIR) f.mkdir() else f.createNewFile())
        return id(f)
    }
    private fun relocate(f: File, dest: File): String {
        checkWrite(f)
        check(f.parentFile != base && f.renameTo(dest))
        return id(dest)
    }
    override fun renameDocument(documentId: String, displayName: String): String {
        val f = file(documentId)
        return relocate(f, target(f.parentFile!!, displayName))
    }
    override fun moveDocument(sourceDocumentId: String, sourceParentDocumentId: String, targetParentDocumentId: String): String {
        val f = file(sourceDocumentId)
        check(f.parentFile == file(sourceParentDocumentId))
        return relocate(f, target(file(targetParentDocumentId), f.name))
    }
    override fun deleteDocument(documentId: String) {
        val f = file(documentId)
        checkWrite(f)
        check(f.parentFile != base && f.deleteRecursively())
    }
}
