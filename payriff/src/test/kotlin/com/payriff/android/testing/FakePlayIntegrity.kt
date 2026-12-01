package com.payriff.android.testing

import com.payriff.android.internal.attestation.PlayIntegrity
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay

/**
 * Play Integrity's Standard API for the JVM tests (CONTRACT §21.9): nothing reaches Google or a device. It records
 * every prepare (its project number) and every token request (its request hash), and answers with scripted delays,
 * failures and tokens. Prepares that run at the same time are counted, so tests can check that there is never more
 * than one.
 */
internal class FakePlayIntegrity : PlayIntegrity {

    /** The project number of every prepare, in order. */
    val prepares = mutableListOf<Long>()

    /** The request hash of every token request, in order. */
    val requests = mutableListOf<String>()

    /** The tokens handed out, in order. */
    val tokens = mutableListOf<String>()

    /** How long a prepare takes. */
    var prepareDelayMillis = 0L

    /** How long a token request takes. */
    var requestDelayMillis = 0L

    /** A prepare that never ends. */
    var prepareHangs = false

    /** A token request that never ends. */
    var requestHangs = false

    /** Thrown by the next prepares, one each, after their delay. */
    val prepareFailures = ArrayDeque<Exception>()

    /** Thrown by every prepare once [prepareFailures] is empty, when set. */
    var prepareAlwaysFails: Exception? = null

    /** Thrown by the next token requests, one each, after their delay. */
    val requestFailures = ArrayDeque<Exception>()

    /** The next tokens to hand out; when empty, `eyJhbGciOi.TOKEN-<n>`. */
    val nextTokens = ArrayDeque<String>()

    /** The most prepares that ran at the same time. */
    var mostConcurrentPrepares = 0
        private set

    private var preparing = 0

    override suspend fun prepare(cloudProjectNumber: Long): PlayIntegrity.TokenProvider {
        prepares += cloudProjectNumber
        preparing++
        mostConcurrentPrepares = maxOf(mostConcurrentPrepares, preparing)
        try {
            if (prepareHangs) awaitCancellation()
            delay(prepareDelayMillis)
            (prepareFailures.removeFirstOrNull() ?: prepareAlwaysFails)?.let { throw it }
        } finally {
            preparing--
        }
        return Provider()
    }

    private inner class Provider : PlayIntegrity.TokenProvider {
        override suspend fun request(requestHash: String): String {
            requests += requestHash
            if (requestHangs) awaitCancellation()
            delay(requestDelayMillis)
            requestFailures.removeFirstOrNull()?.let { throw it }
            return (nextTokens.removeFirstOrNull() ?: "eyJhbGciOi.TOKEN-${tokens.size + 1}").also { tokens += it }
        }
    }
}
