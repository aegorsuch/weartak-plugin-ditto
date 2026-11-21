// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.util.Log
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal class BoundedSdkCalls(private val timeoutMillis: Long) {
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ditto-sdk-call").apply { isDaemon = true }
    }
    private var uncertain = false

    init {
        require(timeoutMillis > 0)
    }

    @Synchronized
    fun <T> invoke(operation: () -> T): T {
        check(!uncertain) { "Previous SDK call did not complete" }
        val future = executor.submit<T> { operation() }
        return try {
            future.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (error: TimeoutException) {
            uncertain = true
            executor.shutdown()
            Log.w(TAG, "SDK call timed out; native state is uncertain")
            throw IllegalStateException("SDK call timed out", error)
        } catch (error: InterruptedException) {
            uncertain = true
            executor.shutdown()
            Thread.currentThread().interrupt()
            throw IllegalStateException("SDK call interrupted", error)
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        }
    }

    fun shutdown() = executor.shutdown()

    @Synchronized
    fun isUncertain(): Boolean = uncertain

    private companion object {
        const val TAG = "SdkGuardedRuntime"
    }
}
