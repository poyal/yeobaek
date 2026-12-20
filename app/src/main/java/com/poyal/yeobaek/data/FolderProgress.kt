package com.poyal.yeobaek.data

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** A row can leave the lazy list while its folder is still being counted. Keep the
 * last result separately from the much larger membership indexes in FolderBooks. */
internal class FolderProgress(
    private val key: (String) -> String,
    private val calculate: suspend (DocumentEntry, FolderReading) -> Int?,
) {
    private class Result {
        val percent = MutableStateFlow<Int?>(null)
        var counted: Map<String, ReadingStatus>? = null
    }

    private val results = LinkedHashMap<String, Result>(16, .75f, true)
    private var generation = 0L

    // At most one full provider listing. An evicted index need not evict the displayed percent.
    private fun result(uri: String) = results.getOrPut(uri) { Result() }.also {
        if (results.size > 20_000) results.remove(results.keys.first())
    }

    @Synchronized fun percent(uri: String): StateFlow<Int?> = result(uri).percent

    @Synchronized fun invalidate(uri: String) {
        results[uri]?.counted = null
    }

    @Synchronized fun clear(keepProgress: Boolean) {
        generation++
        if (keepProgress) results.values.forEach { it.counted = null } else results.clear()
    }

    /** The caller owns this work for the lifetime of the listing, independent of scrolling. */
    suspend fun load(entries: List<DocumentEntry>, reading: FolderReading, firstVisible: String? = null) {
        val request = synchronized(this) { ++generation }
        if (reading.parents.isEmpty() || entries.isEmpty()) return
        withContext(Dispatchers.Default) {
            val start = if (firstVisible == null) 0 else entries.indexOfFirst { it.uri == firstVisible }.coerceAtLeast(0)
            val cursor = AtomicInteger()
            repeat(2) {
                launch {
                    while (true) {
                        ensureActive()
                        val offset = cursor.getAndIncrement()
                        if (offset >= entries.size) break
                        val entry = entries[(start + offset) % entries.size]
                        if (!entry.directory) continue
                        val started = reading.byParent[key(entry.uri)] ?: continue
                        val (target, previous) = synchronized(this@FolderProgress) {
                            if (generation != request) return@launch
                            result(entry.uri).let { it to it.counted }
                        }
                        if (previous == started) continue
                        val value = try {
                            calculate(entry, reading)
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { continue } // Retry this folder on the next visit.
                        ensureActive()
                        synchronized(this@FolderProgress) {
                            if (generation != request) return@launch
                            target.counted = started
                            target.percent.value = value
                        }
                    }
                }
            }
        }
    }
}
