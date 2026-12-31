package com.poyal.yeobaek.image

import android.content.*
import android.graphics.Bitmap
import android.os.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** A distinct isolated binding makes cancel/timeout safe even while another book is still open. */
class ImageEngine(private val context: Context) {
    private val lock = Mutex()
    private val serial = AtomicInteger()
    private var worker: Worker? = null
    private var archiveFile: File? = null
    private var closed = false

    private class Disconnected : Exception()

    // Each binding owns its replies. A late disconnect cannot affect its replacement.
    private inner class Worker : ServiceConnection {
        private val connecting = CompletableDeferred<Messenger>()
        private val pending = ConcurrentHashMap<Int, CancellableContinuation<Bundle>>()
        private var remote: Messenger? = null
        @Volatile var stopped = false
            private set
        var archiveOpen = false

        @Suppress("DEPRECATION")
        private val replies = Messenger(Handler(Looper.getMainLooper()) { message ->
            val data = message.data
            val waiter = pending.remove(message.arg1)
            if (waiter == null) data.getParcelable<SharedMemory>("pixels")?.close()
            else waiter.resume(data) { _, result, _ -> result.getParcelable<SharedMemory>("pixels")?.close() }
            true
        })

        fun bind() {
            val instance = "image" + UUID.randomUUID().toString().replace("-", "")
            if (!context.bindIsolatedService(Intent(context, ImageWorkerService::class.java), Context.BIND_AUTO_CREATE,
                    instance, context.mainExecutor, this)) {
                stop()
                throw ImageFailure("이미지 뷰어를 시작하지 못했습니다.")
            }
        }

        @Synchronized override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (stopped) return
            val service = Messenger(binder)
            remote = service
            connecting.complete(service)
        }
        override fun onServiceDisconnected(name: ComponentName) = stop()
        override fun onBindingDied(name: ComponentName) = stop()
        override fun onNullBinding(name: ComponentName) = stop()

        fun stop() {
            val service = synchronized(this) {
                if (stopped) return
                stopped = true
                remote
            }
            runCatching { service?.send(Message.obtain(null, ImageProtocol.STOP)) }
            runCatching { context.unbindService(this) }
            connecting.completeExceptionally(Disconnected())
            pending.entries.forEach { (id, waiter) ->
                if (pending.remove(id, waiter)) waiter.resumeWith(Result.failure(Disconnected()))
            }
        }

        suspend fun request(command: Int, input: Bundle = Bundle(), timeout: Long = 60_000): Bundle {
            try {
                return withTimeout(timeout) {
                    val service = connecting.await()
                    val id = serial.incrementAndGet()
                    val output = suspendCancellableCoroutine<Bundle> { waiter ->
                        pending[id] = waiter
                        waiter.invokeOnCancellation { pending.remove(id, waiter) }
                        try {
                            if (stopped) throw DeadObjectException()
                            service.send(Message.obtain(null, command, id, 0).apply { data = input; replyTo = replies })
                        } catch (_: RemoteException) {
                            if (pending.remove(id, waiter)) waiter.resumeWith(Result.failure(Disconnected()))
                        }
                    }
                    output.getString("error")?.let { throw ImageFailure(it) }
                    output
                }
            } catch (e: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                stop()
                throw ImageFailure("이미지 준비 시간이 초과되었습니다. 파일 상태를 확인하고 다시 시도해 주세요.")
            }
        }

        suspend fun openArchive(file: File) {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use {
                request(ImageProtocol.OPEN, Bundle().apply { putParcelable("file", it) })
            }
            archiveOpen = true
        }
    }

    @Synchronized private fun currentWorker(): Worker {
        if (closed) throw ImageFailure("이미지 문서가 닫혔습니다.")
        return worker?.takeUnless { it.stopped } ?: Worker().also { it.bind(); worker = it }
    }

    // Retry a complete operation once, with fresh descriptors and a fresh isolated service.
    private suspend fun <T> withWorker(block: suspend Worker.() -> T): T = lock.withLock {
        repeat(2) {
            currentCoroutineContext().ensureActive()
            val active = currentWorker()
            try { return@withLock active.block() }
            catch (_: Disconnected) { active.stop() }
        }
        throw ImageFailure("이미지 처리 연결을 복구하지 못했습니다. 다시 시도해 주세요.")
    }

    @Suppress("DEPRECATION")
    suspend fun archive(file: File, progress: (String) -> Unit): List<ImagePage> = withWorker {
        openArchive(file)
        archiveFile = file
        val pages = ArrayList<ImagePage>()
        do {
            currentCoroutineContext().ensureActive()
            val batch = request(ImageProtocol.LIST, timeout = 180_000)
            batch.getParcelableArrayList<Bundle>("entries").orEmpty().forEach { b ->
                val path = requireNotNull(b.getString("path"))
                pages += ImagePage("${b.getInt("index")}:$path", path.substringAfterLast('/'), path, b.getLong("size"))
            }
            progress("압축 목록 확인 중 · ${batch.getInt("listed")}개")
        } while (!batch.getBoolean("done"))
        pages
    }
    suspend fun extract(index: Int, file: File) = withWorker {
        if (!archiveOpen) openArchive(requireNotNull(archiveFile))
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_WRITE_ONLY).use { fd ->
            request(ImageProtocol.EXTRACT, Bundle().apply { putInt("index", index); putParcelable("output", fd) }, 180_000)
            Unit
        }
    }
    internal suspend fun measure(file: File, page: ImagePage): ImagePage {
        val info = withWorker { withFile(file, ImageProtocol.META) }
        return page.copy(width = info.getInt("width"), height = info.getInt("height"), measured = true,
            animationCandidate = info.getBoolean("animationCandidate"))
    }

    @Suppress("DEPRECATION")
    internal suspend fun animate(file: File, display: (Bitmap) -> Unit) {
        val token = serial.incrementAndGet()
        val session = Bundle().apply { putInt("playback", token) }
        val (owner, first) = withWorker { this to withFile(file, ImageProtocol.PLAY, Bundle(session)) }
        try {
            var result = first
            val memory = result.getParcelable<SharedMemory>("pixels") ?: return
            memory.use {
                val width = result.getInt("width")
                val height = result.getInt("height")
                require(width in 1..4096 && height in 1..4096 && width * height * 4 == memory.size)
                val buffer = memory.mapReadOnly()
                try {
                    // Only write to the back buffer. Await the UI swap before requesting another frame.
                    val frames = Array(2) { Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) }
                    var back = 0
                    while (true) {
                        val started = SystemClock.uptimeMillis()
                        val frame = frames[back]
                        buffer.rewind()
                        frame.copyPixelsFromBuffer(buffer)
                        withContext(Dispatchers.Main.immediate) { display(frame) }
                        val next = result.getLong("nextAt")
                        if (next <= 0L) break
                        back = 1 - back
                        delay(maxOf(started + 33, next) - SystemClock.uptimeMillis())
                        result = lock.withLock { owner.request(ImageProtocol.NEXT_FRAME, session) }
                    }
                } finally { SharedMemory.unmap(buffer) }
            }
        } finally {
            withContext(NonCancellable) {
                lock.withLock { if (!owner.stopped) runCatching { owner.request(ImageProtocol.END_PLAYBACK, session) } }
            }
        }
    }
    private suspend fun Worker.withFile(file: File, command: Int, input: Bundle = Bundle()): Bundle =
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            input.putParcelable("file", fd); input.putString("key", file.name)
            request(command, input)
        }
    @Suppress("DEPRECATION")
    suspend fun render(file: File, pw: Int, ph: Int, x: Int, y: Int, w: Int, h: Int): Bitmap {
        val result = withWorker {
            withFile(file, ImageProtocol.TILE, Bundle().apply {
                putInt("pw", pw); putInt("ph", ph); putInt("x", x); putInt("y", y); putInt("w", w); putInt("h", h)
            })
        }
        val memory = result.getParcelable<SharedMemory>("pixels") ?: throw ImageFailure("이미지를 표시하지 못했습니다.")
        return memory.use {
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val buffer = memory.mapReadOnly()
            try { bitmap.copyPixelsFromBuffer(buffer); bitmap } finally { SharedMemory.unmap(buffer) }
        }
    }
    fun close() {
        val active = synchronized(this) {
            closed = true
            worker.also { worker = null }
        }
        active?.stop()
    }
}
