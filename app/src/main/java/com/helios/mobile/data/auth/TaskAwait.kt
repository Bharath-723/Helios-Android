package com.helios.mobile.data.auth

import com.google.android.gms.tasks.Task
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Bridges a Play Services [Task] to a cancellable suspending function without requiring an
 * extra coroutine adapter dependency. Always preserves coroutine cancellation.
 */
internal suspend fun <T> Task<T>.awaitResult(): T {
    if (isComplete) {
        val error = exception
        if (error != null) throw error
        if (isCanceled) throw CancellationException("Firebase task was cancelled.")
        return result
    }

    return suspendCancellableCoroutine { continuation ->
        addOnCompleteListener { completedTask ->
            val error = completedTask.exception
            when {
                error != null -> {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
                completedTask.isCanceled -> {
                    continuation.cancel()
                }
                else -> {
                    if (continuation.isActive) continuation.resume(completedTask.result)
                }
            }
        }
    }
}
