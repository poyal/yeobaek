package com.poyal.yeobaek.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

internal class SourceLimit(message: String) : IOException(message)

internal suspend fun cacheDocument(
    directory: File, extension: String, maxBytes: Long, reserveBytes: Long = 32L * 1024 * 1024,
    open: () -> InputStream,
): File = withContext(Dispatchers.IO) {
    val staging = File.createTempFile("source-", ".part", directory)
    try {
        val hash = MessageDigest.getInstance("SHA-256")
        var total = 0L
        var remainingSpace = 0L
        open().use { input ->
            staging.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) throw IOException("문서 스트림을 읽지 못했습니다.")
                    if (count > maxBytes - total) throw SourceLimit("문서가 지원하는 크기를 초과합니다.")
                    if (remainingSpace < count) {
                        remainingSpace = minOf(1024L * 1024, directory.usableSpace - reserveBytes)
                        if (remainingSpace < count) throw SourceLimit("문서를 열 저장 공간이 부족합니다.")
                    }
                    output.write(buffer, 0, count)
                    hash.update(buffer, 0, count)
                    total += count
                    remainingSpace -= count
                }
            }
        }
        ensureActive()
        val target = File(directory, hash.digest().joinToString("") { "%02x".format(it) } + "." + extension)
        if (!target.isFile && !staging.renameTo(target) && !target.isFile) throw IOException("문서 캐시를 저장하지 못했습니다.")
        target.setLastModified(System.currentTimeMillis())
        target
    } finally {
        staging.delete()
    }
}
