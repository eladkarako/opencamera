package net.sourceforge.opencamera

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * Central coroutine scopes and Java-friendly helpers.
 *
 * All background work in Open Camera is dispatched through these scopes so that we
 * don't create raw threads, executors or timers. Each scope uses a SupervisorJob so
 * that a failure in one independent task doesn't cancel unrelated work.
 */
object AppCoroutines {
    private const val TAG = "AppCoroutines"

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable is CancellationException) {
            return@CoroutineExceptionHandler
        }
        Log.e(TAG, "Uncaught exception in coroutine", throwable)
    }

    // Use Dispatchers.Main (not immediate) so launchMain always behaves like Handler.post() and
    // never runs synchronously on the calling main-thread stack.
    val mainScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main + exceptionHandler)
    val ioScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    val defaultScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + exceptionHandler)

    /** Serializes background work (e.g. image saving) onto a single coroutine worker. */
    private val serialIOContext = Dispatchers.IO.limitedParallelism(1)

    @JvmStatic
    fun launchMain(block: Runnable): Job = mainScope.launch {
        block.run()
    }

    @JvmStatic
    fun launchIO(block: Runnable): Job = ioScope.launch {
        block.run()
    }

    @JvmStatic
    fun launchDefault(block: Runnable): Job = defaultScope.launch {
        block.run()
    }

    @JvmStatic
    fun launchSerialIO(block: Runnable): Job = ioScope.launch(serialIOContext) {
        block.run()
    }

    @JvmStatic
    fun launchMainDelayed(delayMs: Long, block: Runnable): Job = mainScope.launch {
        delay(delayMs)
        block.run()
    }

    @JvmStatic
    fun launchIODelayed(delayMs: Long, block: Runnable): Job = ioScope.launch {
        delay(delayMs)
        block.run()
    }

    /** Launches a periodic task on the main dispatcher. Cancelling the returned Job stops it. */
    @JvmStatic
    fun launchMainPeriodic(initialDelayMs: Long, periodMs: Long, block: Runnable): Job = mainScope.launch {
        if (initialDelayMs > 0) {
            delay(initialDelayMs)
        }
        while (isActive) {
            block.run()
            delay(periodMs)
        }
    }

    /** Launches a periodic task on the IO dispatcher. Cancelling the returned Job stops it. */
    @JvmStatic
    fun launchIOPeriodic(initialDelayMs: Long, periodMs: Long, block: Runnable): Job = ioScope.launch {
        if (initialDelayMs > 0) {
            delay(initialDelayMs)
        }
        while (isActive) {
            block.run()
            delay(periodMs)
        }
    }

    @JvmStatic
    fun cancel(job: Job?) {
        job?.cancel()
    }

    @JvmStatic
    fun cancelWithCause(job: Job?, cause: Throwable?) {
        if (job != null) {
            if (cause != null) job.cancel(CancellationException(cause.message, cause)) else job.cancel()
        }
    }

    @JvmStatic
    fun isActive(job: Job?): Boolean = job?.isActive == true

    @JvmStatic
    fun isCancelled(job: Job?): Boolean = job?.isCancelled == true

    @JvmStatic
    fun isCompleted(job: Job?): Boolean = job == null || job.isCompleted

    /** Waits for a coroutine job to complete. Only use from a background thread or where blocking is required. */
    @JvmStatic
    fun joinBlocking(job: Job?) {
        if (job == null) return
        runBlocking {
            job.join()
        }
    }

    /** Waits for a coroutine job with a timeout. Returns true if the job completed before the timeout. */
    @JvmStatic
    fun joinBlocking(job: Job?, timeoutMs: Long): Boolean {
        if (job == null) return true
        return runBlocking {
            withTimeoutOrNull(timeoutMs) {
                job.join()
                true
            } ?: false
        }
    }

    /** Coroutine-based replacement for Thread.sleep when a blocking API requires a pause. */
    @JvmStatic
    fun delayBlocking(delayMs: Long) {
        runBlocking {
            delay(delayMs)
        }
    }

    /** Runs the supplied tasks in parallel using coroutines and waits for all to complete. */
    @JvmStatic
    fun runParallelBlocking(tasks: List<Runnable>) {
        if (tasks.isEmpty()) return
        runBlocking {
            tasks.map { task ->
                async(Dispatchers.Default) {
                    task.run()
                }
            }.awaitAll()
        }
    }

    /** Runs a blocking block on the IO dispatcher and waits for it (for synchronous Java APIs). */
    @JvmStatic
    fun runBlockingIO(block: Runnable) {
        runBlocking {
            withContext(Dispatchers.IO) {
                block.run()
            }
        }
    }

    /** Cancels all application-level work (used only when tearing down tests/processes). */
    @JvmStatic
    fun cancelAll() {
        mainScope.cancel()
        ioScope.cancel()
        defaultScope.cancel()
    }

    // ---------------------------------------------------------------------
    // Java-friendly signalling helpers (replace wait/notify and Future.get)
    // ---------------------------------------------------------------------

    @JvmStatic
    fun newSignal(): CompletableDeferred<Boolean> = CompletableDeferred()

    @JvmStatic
    fun completeSignal(signal: CompletableDeferred<Boolean>?) {
        signal?.complete(true)
    }

    @JvmStatic
    fun awaitSignalBlocking(signal: CompletableDeferred<Boolean>) {
        runBlocking {
            signal.await()
        }
    }

    // ---------------------------------------------------------------------
    // Coroutine-backed FIFO queue and serial consumer (replaces BlockingQueue + worker Thread)
    // ---------------------------------------------------------------------

    interface QueueProcessor<T> {
        /** Return false to stop the consumer. */
        fun process(item: T): Boolean
    }

    class CoroutineQueue<T>(private val capacity: Int) {
        private val channel = Channel<T>(capacity)
        private val count = AtomicInteger(0)

        fun getSize(): Int = count.get()

        /** Adds an item, suspending the calling thread via runBlocking while the queue is full. */
        fun sendBlocking(item: T) {
            runBlocking {
                channel.send(item)
            }
            count.incrementAndGet()
        }

        suspend fun receive(): T {
            val item = channel.receive()
            count.decrementAndGet()
            return item
        }
    }

    /**
     * Starts a coroutine that consumes items from [queue] one at a time on a dedicated
     * serial IO context, so a single consumer is guaranteed regardless of other IO work.
     */
    @JvmStatic
    fun <T> launchSerialConsumer(queue: CoroutineQueue<T>, processor: QueueProcessor<T>): Job {
        val serialContext = Dispatchers.IO.limitedParallelism(1)
        return ioScope.launch(serialContext) {
            while (true) {
                val item = queue.receive()
                if (!processor.process(item)) {
                    break
                }
            }
        }
    }
}
