package com.poyal.yeobaek

import com.poyal.yeobaek.data.SourceLimit
import com.poyal.yeobaek.data.cacheDocument
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DocumentCacheTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun copyCountsStreamBytesAndPreservesCompletedCacheOnFailure() = runBlocking {
        val directory = folder.newFolder()
        val source = "first".toByteArray()
        val file = cacheDocument(directory, "pdf", source.size.toLong(), 0) { source.inputStream() }
        assertArrayEquals(source, file.readBytes())
        assertEquals(file, cacheDocument(directory, "pdf", 5, 0) { source.inputStream() })
        val tooLarge = runCatching { cacheDocument(directory, "pdf", 4, 0) { source.inputStream() } }
        val tooLittleSpace = runCatching { cacheDocument(directory, "epub", 5, Long.MAX_VALUE) { source.inputStream() } }
        assertTrue(tooLarge.exceptionOrNull() is SourceLimit)
        assertTrue(tooLittleSpace.exceptionOrNull() is SourceLimit)
        assertEquals(listOf(file), directory.listFiles()!!.toList())
        assertArrayEquals(source, file.readBytes())
    }
}
