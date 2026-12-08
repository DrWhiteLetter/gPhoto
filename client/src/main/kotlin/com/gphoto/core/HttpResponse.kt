package com.gphoto.core

import java.io.IOException
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response

internal suspend fun <T> Call.readResponse(read: (Response) -> T): T {
    val finished = CompletableDeferred<Unit>()
    try {
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    finished.complete(Unit)
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        Result.success(response.use {
                            if (isCanceled()) throw IOException("HTTP call canceled")
                            read(it)
                        })
                    } catch (failure: Exception) {
                        Result.failure(failure)
                    } finally {
                        finished.complete(Unit)
                    }
                    continuation.resumeWith(result)
                }
            })
        }
    } finally {
        // Wait until the callback has stopped using the caller-owned output stream.
        withContext(NonCancellable) { finished.await() }
    }
}
