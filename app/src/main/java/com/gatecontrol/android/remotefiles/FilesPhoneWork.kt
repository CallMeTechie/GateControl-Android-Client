package com.gatecontrol.android.remotefiles

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** A few threads that end when nobody needs them. */
private fun few(n: Int, name: String): CoroutineScope = CoroutineScope(
    SupervisorJob() + ThreadPoolExecutor(n, n, 20, TimeUnit.SECONDS, LinkedBlockingQueue()) { r -> Thread(r, name).apply { isDaemon = true } }
        .apply { allowCoreThreadTimeOut(true) }.asCoroutineDispatcher(),
)

/** The phone's own storage. */
private val phoneWork = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/** Other apps, on threads of their own: one that hangs takes none away from the rest of the app. */
private val foreignWork = few(8, "files-read")
private val closing = few(2, "files-close")

/**
 * Something with the phone's own files or with those of another app, off the main thread. The other app may never answer:
 * stopped or after [limitMs] nobody waits for it any more. The thread is interrupted, [close] shuts what it reads from,
 * and whoever called goes on at once. Any failure of it is [code], never one of the line and never a crash. [foreign]: it
 * reads from another app.
 */
internal suspend fun <T> onPhone(code: String, limitMs: Long, close: () -> Unit = {}, foreign: Boolean = false, block: () -> T): T {
    val work = (if (foreign) foreignWork else phoneWork).async {
        runInterruptible {
            try {
                Result.success(block())
            } catch (e: FilesFault) {
                Result.failure(e)
            } catch (e: IOException) {
                Result.failure(FilesFault(code))
            } catch (e: RuntimeException) {
                Result.failure(FilesFault(code)) // no permission any more, or the other app failed
            } catch (e: OutOfMemoryError) {
                Result.failure(FilesFault(code))
            }
        }
    }
    try {
        return withTimeout(limitMs) { work.await() }.getOrThrow()
    } catch (e: CancellationException) {
        work.cancel()
        // closing may wait as well
        closing.launch { runCatching(close) }
        if (e is TimeoutCancellationException) throw FilesFault(code)
        throw e
    }
}
