// SPDX-License-Identifier: GPL-3.0-only
// Adapted from WearTAK core DittoPublicationRetry.kt at 00290203f9a6bb09870c53f2cdac0e110ed88125.
package com.weartak.plugin.ditto.lifecycle

import android.util.Log
import com.weartak.plugin.ditto.document.DittoPointLedger
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Retries only ledger records still marked never-dispatched; the ledger refuses records whose
 * native outcome is uncertain, so this never replays an attempted write.
 */
internal class DittoPublicationRetry(
    scope: CoroutineScope,
    changes: Flow<Long>,
    allowed: Flow<Boolean>,
    hasRetryable: () -> Boolean,
    retry: () -> Unit,
) : AutoCloseable {
    constructor(
        scope: CoroutineScope,
        ledger: DittoPointLedger,
        allowed: Flow<Boolean>,
        write: (Map<String, Any?>) -> Unit,
        onError: (Exception) -> Unit,
    ) : this(scope, ledger.changes, allowed, ledger::hasRetryablePending, { ledger.retry(write, onError) })

    val job: Job = scope.launch {
        combine(changes, allowed) { _, enabled -> enabled }.collectLatest { enabled ->
            var wait = INITIAL_MS
            while (enabled && hasRetryable()) {
                delay(wait)
                retry()
                wait = (wait * 2).coerceAtMost(MAX_MS)
            }
        }
    }

    override fun close() {
        job.cancel()
    }

    companion object {
        const val INITIAL_MS = 10_000L
        const val MAX_MS = 300_000L
    }
}

/** Owns the retry thread so plugin shutdown can prove no retry remains in flight. */
internal class DittoPointRetrySession(
    changes: Flow<Long>,
    hasRetryable: () -> Boolean,
    retry: () -> Unit,
    failed: () -> Unit,
) : AutoCloseable {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "DittoPointRetry") }
    private val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
    private val allowed = MutableStateFlow(true)
    private val loop = DittoPublicationRetry(scope, changes, allowed, {
        guarded(false, failed, hasRetryable)
    }) {
        guarded(Unit, failed, retry)
    }

    private fun <T> guarded(fallback: T, failed: () -> Unit, block: () -> T): T = try {
        block()
    } catch (error: Exception) {
        Log.w(TAG, "Point retry unavailable: ${error.javaClass.simpleName}")
        allowed.value = false
        failed()
        fallback
    }

    override fun close() {
        allowed.value = false
        loop.close()
        scope.cancel()
        executor.shutdown()
    }

    fun awaitClosed(timeoutMillis: Long = 5_000): Boolean =
        executor.isShutdown && executor.awaitTermination(timeoutMillis, TimeUnit.MILLISECONDS)

    private companion object {
        const val TAG = "DittoPointRetry"
    }
}
