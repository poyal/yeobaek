package com.poyal.yeobaek.image

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import android.system.Os
import android.system.OsConstants
import java.nio.channels.FileChannel
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Lives on the isolated image worker. One shared buffer is reused for a playback session. */
internal class AnimationDecoder private constructor(
    private val drawable: AnimatedImageDrawable, width: Int, height: Int
) : Drawable.Callback, AutoCloseable {
    private val frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(frame)
    private val memory = SharedMemory.create("image-animation", frame.byteCount)
    private val pixels = memory.mapReadWrite()
    private var nextAt = 0L

    fun start(result: Bundle) {
        // Keep this existing writable mapping, but only grant read access to the UI process.
        check(memory.setProtect(OsConstants.PROT_READ))
        result.putInt("width", frame.width)
        result.putInt("height", frame.height)
        drawable.setBounds(0, 0, frame.width, frame.height)
        drawable.callback = this
        drawable.start()
        draw(result)
        result.putParcelable("pixels", memory)
    }

    fun draw(result: Bundle) {
        nextAt = 0L
        frame.eraseColor(Color.TRANSPARENT)
        drawable.draw(canvas)
        pixels.rewind()
        frame.copyPixelsToBuffer(pixels)
        result.putLong("nextAt", nextAt)
    }

    // Software drawing supplies the next frame time. The reader requests that frame
    // only if the page is still visible, so the worker never queues frames on its own.
    override fun scheduleDrawable(who: Drawable, what: Runnable, `when`: Long) { nextAt = `when` }
    override fun unscheduleDrawable(who: Drawable, what: Runnable) { nextAt = 0L }
    override fun invalidateDrawable(who: Drawable) = Unit

    override fun close() {
        drawable.stop()
        drawable.callback = null
        SharedMemory.unmap(pixels)
        memory.close()
        frame.recycle()
    }

    companion object {
        const val MAX_VISIBLE = 2
        private const val FRAME_PIXELS = 1_048_576

        fun candidate(fd: ParcelFileDescriptor, mime: String?, width: Int, height: Int): Boolean {
            if (width.toLong() * height > 4_194_304 || maxOf(width, height) > 4096) return false
            if (mime == "image/gif") return true
            if (mime != "image/webp") return false
            // VP8X feature flags follow the 12-byte RIFF header and the 8-byte chunk header.
            val header = ByteArray(21)
            return Os.pread(fd.fileDescriptor, header, 0, header.size, 0) == header.size &&
                String(header, 12, 4, Charsets.US_ASCII) == "VP8X" && header[20].toInt() and 2 != 0
        }

        fun open(fd: ParcelFileDescriptor): AnimationDecoder? {
            val data = ParcelFileDescriptor.AutoCloseInputStream(fd).use { stream ->
                val channel = stream.channel
                val length = channel.size()
                if (length !in 1..ImageProtocol.MAX_ENTRY) return null
                channel.map(FileChannel.MapMode.READ_ONLY, 0, length)
            }
            var width = 1
            var height = 1
            val drawable = ImageDecoder.decodeDrawable(ImageDecoder.createSource(data)) { decoder, info, _ ->
                val w = info.size.width
                val h = info.size.height
                require(w.toLong() * h <= 4_194_304 && maxOf(w, h) <= 4096)
                if (info.isAnimated) {
                    val scale = min(1.0, sqrt(FRAME_PIXELS.toDouble() / (w.toLong() * h)))
                    width = (w * scale).roundToInt().coerceAtLeast(1)
                    height = (h * scale).roundToInt().coerceAtLeast(1)
                }
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetSize(width, height)
            }
            return if (drawable is AnimatedImageDrawable) AnimationDecoder(drawable, width, height) else null
        }
    }
}
