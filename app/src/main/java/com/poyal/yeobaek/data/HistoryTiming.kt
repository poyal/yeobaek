package com.poyal.yeobaek.data

import android.os.Trace
import com.poyal.yeobaek.BuildConfig
import java.util.concurrent.atomic.AtomicInteger

/** Measure across coroutine suspensions. No filenames, locators or book identifiers in traces. */
internal object HistoryTiming {
    private val ids = AtomicInteger()
    private var pending: Pair<String, Int>? = null

    inline fun <T> measure(name: String, work: () -> T): T {
        if (BuildConfig.BUILD_TYPE != "benchmark" || !Trace.isEnabled()) return work()
        val id = ids.incrementAndGet()
        Trace.beginAsyncSection(name, id)
        return try { work() } finally { Trace.endAsyncSection(name, id) }
    }

    // UI thread only. The search field and loading indicator aren't usable history rows.
    fun request(name: String) {
        if (!Trace.isEnabled()) return
        val id = ids.incrementAndGet()
        pending = name to id
        Trace.beginAsyncSection(name, id)
    }

    fun rowDrawn() {
        val (name, id) = pending ?: return
        pending = null
        Trace.endAsyncSection(name, id)
    }
}
