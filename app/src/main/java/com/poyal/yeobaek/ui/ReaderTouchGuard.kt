package com.poyal.yeobaek.ui

import android.content.Context
import android.view.GestureDetector
import android.view.MotionEvent

// A detector with a double-tap listener stops reporting scroll on the second down.
// Observe taps separately so a second stroke can still pan or fling the document.
internal fun ReaderTouchGuard.tapDetector(context: Context, tap: (MotionEvent, Boolean) -> Unit) =
    GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        private var firstTapValid = false
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (isTap(e.downTime)) tap(e, false)
            return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            firstTapValid = isTap(e.downTime)
            return true
        }
        override fun onDoubleTapEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_UP && firstTapValid && isTap(e.downTime)) tap(e, true)
            return true
        }
        override fun onLongPress(e: MotionEvent) = reject()
    })

/** Keeps delayed GestureDetector callbacks tied to the gesture which produced them. */
internal class ReaderTouchGuard(private val slop: Float) {
    private val taps = linkedMapOf<Long, Boolean>()
    private var x = 0f
    private var y = 0f
    var multiplePointers = false
        private set
    fun begin(id: Long, x: Float, y: Float, stopping: Boolean) {
        this.x = x; this.y = y; multiplePointers = false
        if (stopping) reject()
        taps[id] = !stopping
        while (taps.size > 4) taps.remove(taps.keys.first())
    }
    fun move(x: Float, y: Float) {
        if ((x - this.x) * (x - this.x) + (y - this.y) * (y - this.y) > slop * slop) reject()
    }
    fun multiple() { multiplePointers = true; reject() }
    fun reject() { taps.keys.toList().forEach { taps[it] = false } }
    fun isTap(id: Long) = taps[id] == true
    fun clear() { taps.clear(); multiplePointers = false }
}
