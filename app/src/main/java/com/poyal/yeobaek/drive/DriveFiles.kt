package com.poyal.yeobaek.drive

import com.poyal.yeobaek.data.DocumentEntry
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal const val DRIVE_SCOPE = "https://www.googleapis.com/auth/drive.readonly"
internal const val DIRECTORY = "application/vnd.google-apps.folder"
internal const val PREFIX = "drive://"
internal const val MAX_ITEMS = 20_000
internal val validId = Regex("[A-Za-z0-9_-]{1,256}")

internal class DriveError(message: String) : IOException(message)
internal fun invalidFolder(): Nothing = throw DriveError("지정한 Google Drive 폴더 안의 항목만 열 수 있습니다.")
internal fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
internal fun digest(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
internal fun hash(text: String) = digest(text.toByteArray())

/** This file enables the UI only. Google still authorizes the personal account. */
@Serializable private data class Activation(val kind: String, val version: Int, val installation: String)
internal fun isDriveActivation(bytes: ByteArray): Boolean {
    if (bytes.size > 1024) return false
    val marker = runCatching { Json.decodeFromString<Activation>(bytes.decodeToString()) }.getOrNull() ?: return false
    if (marker.kind != "yeobaek.private.drive" || marker.version != 1 ||
        !marker.installation.matches(Regex("[a-f0-9]{64}"))) return false
    val id = marker.installation.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    return digest(id) == "0d37cdbd0b610df4cb110ef9a8b5156821c7f15a96b05918712d7fae4e5b019b"
}

internal data class FolderLink(val id: String, val resourceKey: String? = null) {
    companion object {
        fun parse(input: String): FolderLink {
            val url = runCatching { URI(input.trim()) }.getOrNull()
            val id = url?.rawPath?.let { Regex("/drive/(?:u/[0-9]+/)?folders/([a-zA-Z0-9_-]{1,256})/?").matchEntire(it)?.groupValues?.get(1) }
            if (url == null || url.scheme != "https" || url.rawAuthority != "drive.google.com" || id == null || id == "root")
                throw DriveError("Drive 앱에서 폴더의 링크를 복사해 붙여 넣어 주세요.")
            val key = url.rawQuery?.split('&')?.find { it.startsWith("resourcekey=") }?.substringAfter('=')
            if (key != null && !validId.matches(key)) invalidFolder()
            return FolderLink(id, key)
        }
    }
}

@Serializable internal data class DriveRoot(val owner: String, val email: String, val id: String, val name: String, val resourceKey: String? = null) {
    val uri get() = "$PREFIX$owner/$id"
    val link get() = "https://drive.google.com/drive/folders/$id" + (resourceKey?.let { "?resourcekey=$it" } ?: "")
    fun contains(uri: String) = uri == this.uri || uri.startsWith("${this.uri}/")
    fun path(uri: String): List<String> {
        if (!contains(uri)) invalidFolder()
        val ids = uri.removePrefix("$PREFIX$owner/").split('/')
        if (ids.size > 101 || ids.any { !validId.matches(it) } || ids.distinct().size != ids.size) invalidFolder()
        return ids
    }
}

/** Paths preserve the chain used to reach an item, identities survive moves within the tree. */
internal fun driveKey(uri: String): String {
    val owner = uri.removePrefix(PREFIX).substringBefore('/')
    return "drive:$owner:${uri.substringAfterLast('/')}"
}

@Serializable internal data class Capabilities(val canDownload: Boolean = false)
@Serializable internal data class DriveItem(
    val id: String, val name: String, val mimeType: String, val parents: List<String> = emptyList(),
    val trashed: Boolean = false, val size: String? = null, val modifiedTime: String? = null,
    val version: String? = null, val sha256Checksum: String? = null, val capabilities: Capabilities = Capabilities(),
) {
    val directory get() = mimeType == DIRECTORY
    val visible get() = !trashed && validId.matches(id) && (directory || !mimeType.startsWith("application/vnd.google-apps."))
    fun entry(uri: String) = DocumentEntry(id, uri, name, directory, size?.toLongOrNull(),
        modifiedTime?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }, mimeType)
}
@Serializable internal data class DrivePage(val files: List<DriveItem> = emptyList(), val nextPageToken: String? = null,
                                           val incompleteSearch: Boolean = false)
internal interface DriveApi {
    fun item(id: String): DriveItem
    fun list(parent: String, page: String?, imagesOnly: Boolean = false): DrivePage
    fun media(id: String, offset: Long): InputStream
}

internal data class Located(val path: List<DocumentEntry>, val item: DriveItem) {
    val entry get() = path.last()
}

/** Never follow a parent ID supplied by Drive. Replay and verify our path from the selected root. */
internal class DriveTree(val root: DriveRoot, val api: DriveApi, private val now: () -> Long = System::nanoTime) {
    private data class Snapshot(val time: Long, val rows: List<DocumentEntry>)
    private val cache = LinkedHashMap<String, Snapshot>(16, .75f, true)
    private val locks = Array(32) { Any() }
    private var count = 0
    @Volatile private var generation = 0L
    @Synchronized fun invalidate() { generation++; cache.clear(); count = 0 }

    fun resolve(uri: String, check: () -> Unit = {}): Located {
        var path = "$PREFIX${root.owner}"
        val entries = mutableListOf<DocumentEntry>()
        var item: DriveItem? = null
        for (id in root.path(uri)) {
            check()
            val previous = item
            if (previous != null && !previous.directory) invalidFolder()
            val child = api.item(id)
            if (!child.visible || child.id != id || if (previous == null) !child.directory else previous.id !in child.parents)
                invalidFolder()
            path += "/$id"
            entries += child.entry(path)
            item = child
        }
        check()
        return Located(entries, requireNotNull(item))
    }

    private fun cached(uri: String) = synchronized(this) {
        cache[uri]?.takeIf { now() - it.time < 300_000_000_000L }?.rows
    }

    // Episode counts only need the first readable image. No contents or thumbnails.
    fun hasImages(uri: String, check: () -> Unit): Boolean {
        check()
        cached(uri)?.let { return it.any { row -> !row.directory && row.image } }
        val parent = resolve(uri, check).item
        if (!parent.directory) invalidFolder()
        val tokens = hashSetOf<String>()
        var page: String? = null
        do {
            check()
            val data = api.list(parent.id, page, imagesOnly = true)
            if (data.incompleteSearch) throw DriveError("이미지 회차를 확인하지 못했습니다.")
            if (data.files.any { it.visible && !it.directory && parent.id in it.parents && it.entry("").image }) return true
            page = data.nextPageToken?.takeIf { it.isNotEmpty() }
            if (page != null && !tokens.add(page)) throw DriveError("목록이 변경됐습니다. 새로고침해 주세요.")
        } while (page != null)
        return false
    }

    fun children(uri: String, check: () -> Unit): List<DocumentEntry> {
        root.path(uri)
        val lock = locks[uri.hashCode().and(Int.MAX_VALUE) % locks.size]
        return synchronized(lock) {
            check()
            val start = generation
            cached(uri)?.let { return@synchronized it }
            val parent = resolve(uri, check).item
            if (!parent.directory) invalidFolder()
            val files = LinkedHashMap<String, DocumentEntry>()
            val tokens = hashSetOf<String>()
            var page: String? = null
            do {
                check()
                val data = api.list(parent.id, page)
                if (data.incompleteSearch) throw DriveError("목록을 전부 불러오지 못했습니다. 새로고침해 주세요.")
                for (child in data.files) {
                    if (child.visible && parent.id in child.parents && parent.id != child.id) {
                        files[child.id] = child.entry("$uri/${child.id}")
                        if (files.size > MAX_ITEMS) throw DriveError("한 폴더에 20,000개까지 표시할 수 있습니다.")
                    }
                }
                page = data.nextPageToken?.takeIf { it.isNotEmpty() }
                if (page != null && !tokens.add(page)) throw DriveError("목록이 변경됐습니다. 새로고침해 주세요.")
            } while (page != null)
            check()
            val rows = files.values.toList()
            synchronized(this) {
                if (generation != start) throw DriveError("목록이 변경됐습니다. 다시 시도해 주세요.")
                count -= cache.put(uri, Snapshot(now(), rows))?.rows?.size ?: 0
                count += rows.size
                while (cache.size > 128 || count > 40_000) count -= cache.remove(cache.keys.first())!!.rows.size
            }
            rows
        }
    }
}
