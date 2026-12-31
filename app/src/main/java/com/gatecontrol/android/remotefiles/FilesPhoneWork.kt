package com.gatecontrol.android.remotefiles

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import java.io.IOException

private val phoneWork = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * Something with the phone's own files or with those of another app, off the main thread. The other app may never answer:
 * stopped or after [limitMs] nobody waits for it any more. The thread is interrupted, [close] shuts what it reads from,
 * and whoever called goes on at once. Any failure of it is [code], never one of the line and never a crash.
 */
internal suspend fun <T> onPhone(code: String, limitMs: Long, close: () -> Unit = {}, block: () -> T): T {
    val work = phoneWork.async {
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
        phoneWork.async { runCatching(close) }
        if (e is TimeoutCancellationException) throw FilesFault(code)
        throw e
    }
}
