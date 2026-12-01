package com.payriff.android.internal.attestation

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.StandardIntegrityException
import com.google.android.play.core.integrity.StandardIntegrityManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.Executor

/**
 * Play Integrity's Standard API (CONTRACT §21.4), behind an interface so the JVM unit tests use a fake: [GooglePlayIntegrity]
 * on a device. Failures are [PlayIntegrityFailure] with the library's error code, or any other exception.
 */
internal interface PlayIntegrity {

    /** `prepareIntegrityToken` with `setCloudProjectNumber(cloudProjectNumber)`: a token provider. */
    suspend fun prepare(cloudProjectNumber: Long): TokenProvider

    /** A prepared `StandardIntegrityTokenProvider`. */
    interface TokenProvider {
        /** `request` with `setRequestHash(requestHash)`, then `token()`: a token that Google decodes only once. */
        suspend fun request(requestHash: String): String
    }
}

/**
 * A `StandardIntegrityException` of Play Integrity. [errorCode] is the library's `StandardIntegrityErrorCode`. Its
 * message names only that code: neither the request hash nor the token ever reach an exception (CONTRACT §21.8).
 */
internal class PlayIntegrityFailure(val errorCode: Int) : Exception() {
    override val message: String
        get() = "Play Integrity error $errorCode"
}

/**
 * [PlayIntegrity] on the device: `IntegrityManagerFactory.createStandard` with the application context. The Play calls
 * are made on the main thread, as in Google's samples, and return tasks at once; their results resume the waiting
 * coroutine. A task that finishes after its caller gave up (the 10 s limit) is ignored.
 */
internal class GooglePlayIntegrity(context: Context) : PlayIntegrity {

    private val manager: StandardIntegrityManager = IntegrityManagerFactory.createStandard(context.applicationContext ?: context)

    override suspend fun prepare(cloudProjectNumber: Long): PlayIntegrity.TokenProvider {
        val request = StandardIntegrityManager.PrepareIntegrityTokenRequest.builder()
            .setCloudProjectNumber(cloudProjectNumber)
            .build()
        val task = withContext(Dispatchers.Main.immediate) { manager.prepareIntegrityToken(request) }
        return Provider(task.awaitPlay())
    }

    private class Provider(private val provider: StandardIntegrityManager.StandardIntegrityTokenProvider) : PlayIntegrity.TokenProvider {
        override suspend fun request(requestHash: String): String {
            val request = StandardIntegrityManager.StandardIntegrityTokenRequest.builder()
                .setRequestHash(requestHash)
                .build()
            val task = withContext(Dispatchers.Main.immediate) { provider.request(request) }
            return task.awaitPlay().token() ?: throw IllegalStateException("Play Integrity returned no token")
        }
    }

    private companion object {
        /** Runs the task's listener on the thread that completes it; the coroutine then resumes on its own dispatcher. */
        val DIRECT = Executor { it.run() }

        /** The task's result; a `StandardIntegrityException` becomes [PlayIntegrityFailure] with its error code. */
        suspend fun <T> Task<T>.awaitPlay(): T = suspendCancellableCoroutine { continuation ->
            addOnCompleteListener(DIRECT) { task ->
                if (!continuation.isActive) return@addOnCompleteListener
                val failure = task.exception
                when {
                    task.isCanceled -> continuation.resumeWith(Result.failure(IllegalStateException("Play Integrity task cancelled")))
                    failure is StandardIntegrityException -> continuation.resumeWith(Result.failure(PlayIntegrityFailure(failure.errorCode)))
                    failure != null -> continuation.resumeWith(Result.failure(failure))
                    else -> continuation.resumeWith(Result.success(task.result))
                }
            }
        }
    }
}
