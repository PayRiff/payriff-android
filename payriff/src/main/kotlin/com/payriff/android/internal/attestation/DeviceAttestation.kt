package com.payriff.android.internal.attestation

import android.annotation.SuppressLint
import android.content.Context
import androidx.annotation.VisibleForTesting
import com.google.android.play.core.integrity.model.StandardIntegrityErrorCode
import com.payriff.android.internal.PayriffLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Device attestation on Android (CONTRACT §21): Play Integrity's Standard API, verified by Payriff's backend, which
 * alone decides. The SDK never refuses or delays a payment because attestation failed: it sends the reason instead.
 *
 * - [orderRead] keeps what the latest `GET order` of each order says ([AttestationRequest], §21.2 "Which read"). When it
 *   asks for attestation, the token provider is prepared in the background (the warm-up), which never blocks and never
 *   reports an error.
 * - [requestFor] tells `/pay` whether the order asks for attestation. Without the field, `/pay` is exactly as in
 *   revision 13, with no new header.
 * - [headers] gives one `/pay` attempt its headers (§21.4): a fresh token, or the reason there is none, within
 *   [timeLimitMillis] for the whole step (the provider, prepared or joined, plus the request).
 * - One provider per process and project number. Prepares never run at the same time, and a warm-up that is still
 *   running is joined, never repeated. When Play says the provider is no longer valid, it is prepared again and the
 *   token requested again, once.
 *
 * Never logs the challenge, the request hash or the token (§21.8).
 *
 * @param playIntegrity Play Integrity, or `null` while the SDK knows no `Context` yet.
 * @param scope Where providers are prepared: a preparation outlives the attempt that started it, so the next attempt can
 *   use it.
 */
internal class DeviceAttestation(
    private val playIntegrity: () -> PlayIntegrity?,
    private val scope: CoroutineScope,
    private val timeLimitMillis: Long = TIME_LIMIT_MILLIS,
) {
    /** The latest read of each order that asks for attestation, by API host and order id; the oldest are dropped. */
    private val reads = object : LinkedHashMap<String, AttestationRequest>(MAX_ORDERS, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AttestationRequest>?): Boolean = size > MAX_ORDERS
    }

    /** The provider of each project number: prepared, or being prepared. A failed or cancelled one is replaced. */
    private val providers = HashMap<Long, Deferred<PlayIntegrity.TokenProvider>>()

    /** Never two prepares at the same time, whatever their project number. */
    private val prepareLock = Mutex()

    /**
     * A `GET order` of [orderId] (trimmed) on [host] answered: [request] is what its `mobileAttestation` asks for, or
     * `null`. The latest read decides the next `/pay`. Never throws.
     */
    fun orderRead(host: String, orderId: String, request: AttestationRequest?) {
        val key = key(host, orderId)
        synchronized(reads) {
            if (request == null) reads.remove(key) else reads[key] = request
        }
        if (request != null) warmUp(request)
    }

    /** What the latest read of [orderId] (trimmed) on [host] asks for, or `null`: then `/pay` carries no attestation. */
    fun requestFor(host: String, orderId: String): AttestationRequest? = synchronized(reads) { reads[key(host, orderId)] }

    /**
     * The attestation headers of one `/pay` attempt of [orderId] (trimmed): `X-Integrity-Platform: android` with a fresh
     * `X-Integrity-Token`, or with `X-Integrity-Error` and the reason (`attestation.json` → `androidErrors`). Takes at
     * most [timeLimitMillis]; never throws, apart from the caller's own cancellation.
     */
    suspend fun headers(request: AttestationRequest, orderId: String): Map<String, String> {
        val outcome = withTimeoutOrNull(timeLimitMillis) { tokenOrReason(request, orderId) }
        return when {
            outcome == null -> failed(AttestationReasons.TIMEOUT)
            outcome.token != null -> {
                PayriffLog.info { "Device attestation: Play Integrity token ready" }
                AttestationHeaders.token(outcome.token)
            }
            else -> failed(outcome.reason ?: AttestationReasons.UNKNOWN)
        }
    }

    private fun failed(reason: String): Map<String, String> {
        PayriffLog.warning { "Device attestation failed: $reason" }
        return AttestationHeaders.error(reason)
    }

    /** A token or the reason there is none. Throws only when the caller is cancelled or the time limit passed. */
    private suspend fun tokenOrReason(request: AttestationRequest, orderId: String): Outcome {
        val project = request.cloudProjectNumber ?: return Outcome(reason = AttestationReasons.NO_CLOUD_PROJECT)
        return try {
            val integrity = playIntegrity() ?: return Outcome(reason = AttestationReasons.UNKNOWN)
            val token = token(integrity, project, AttestationBinding.requestHash(request.challenge, orderId))
            // A header value must be visible ASCII; anything else would break the request, so it is not sent.
            if (token.isNotEmpty() && token.all { it.code in VISIBLE_ASCII }) Outcome(token = token) else Outcome(reason = AttestationReasons.UNKNOWN)
        } catch (failure: PlayIntegrityFailure) {
            Outcome(reason = AttestationReasons.of(failure.errorCode))
        } catch (cancelled: CancellationException) {
            // The caller's cancellation or the time limit goes on; a provider whose preparation was cancelled is a failure.
            currentCoroutineContext().ensureActive()
            Outcome(reason = AttestationReasons.UNKNOWN)
        } catch (other: Exception) {
            // Never the exception or its message (CONTRACT §21.8).
            Outcome(reason = AttestationReasons.UNKNOWN)
        } catch (linkage: LinkageError) {
            // The app resolved an incompatible Play Integrity library: attestation must still never stop the payment.
            Outcome(reason = AttestationReasons.UNKNOWN)
        }
    }

    /** A token for [requestHash]. A provider that Play calls invalid is prepared again, and the token requested again, once. */
    private suspend fun token(integrity: PlayIntegrity, project: Long, requestHash: String): String {
        val prepared = provider(integrity, project)
        try {
            return prepared.await().request(requestHash)
        } catch (failure: PlayIntegrityFailure) {
            if (failure.errorCode != StandardIntegrityErrorCode.INTEGRITY_TOKEN_PROVIDER_INVALID) throw failure
        }
        forget(project, prepared)
        return provider(integrity, project).await().request(requestHash)
    }

    /** The warm-up of CONTRACT §21.2: prepares the provider in the background. Never blocks, never reports an error. */
    private fun warmUp(request: AttestationRequest) {
        val project = request.cloudProjectNumber ?: return
        try {
            val integrity = playIntegrity() ?: return
            provider(integrity, project)
        } catch (e: RuntimeException) {
            // Nothing to show: the tap prepares again.
        } catch (e: LinkageError) {
            // An incompatible Play Integrity library: the tap reports it as PLAY_INTEGRITY_ERROR:UNKNOWN.
        }
    }

    /** The provider of [project]: the one prepared or being prepared, else a new preparation, run in [scope]. */
    private fun provider(integrity: PlayIntegrity, project: Long): Deferred<PlayIntegrity.TokenProvider> {
        val created: Deferred<PlayIntegrity.TokenProvider>
        synchronized(providers) {
            providers[project]?.takeUnless { it.isCancelled }?.let { return it }
            created = scope.async(start = CoroutineStart.LAZY) { prepareLock.withLock { integrity.prepare(project) } }
            providers[project] = created
        }
        created.start()
        return created
    }

    /** Drops [prepared] as the provider of [project], unless another preparation already replaced it. */
    private fun forget(project: Long, prepared: Deferred<PlayIntegrity.TokenProvider>) {
        synchronized(providers) {
            if (providers[project] === prepared) providers.remove(project)
        }
    }

    private fun key(host: String, orderId: String): String = "$host $orderId"

    /** A token, or the reason there is none. */
    private class Outcome(val token: String? = null, val reason: String? = null)

    companion object {
        /** CONTRACT §21.4: the whole step of one attempt (`attestation.json` → `timeLimitMs`). */
        const val TIME_LIMIT_MILLIS = 10_000L

        private const val MAX_ORDERS = 16
        private const val LOAD_FACTOR = 0.75f
        private val VISIBLE_ASCII = 0x21..0x7E

        /** The application context: it lives as long as the process, so keeping it leaks nothing. */
        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var appContext: Context? = null

        @Volatile
        private var googlePlayIntegrity: PlayIntegrity? = null

        private val processWide: DeviceAttestation by lazy {
            DeviceAttestation({ googlePlayIntegrity() }, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        }

        /** Replaces the process-wide instance. Only for JVM tests, which have no Play Integrity. */
        @VisibleForTesting
        @Volatile
        var forTests: DeviceAttestation? = null

        /** The instance of this process. */
        fun shared(): DeviceAttestation = forTests ?: processWide

        /** Records the application context; Play Integrity is created from it the first time an order asks for attestation. */
        fun onContextAvailable(context: Context) {
            if (appContext == null) appContext = context.applicationContext ?: context
        }

        private fun googlePlayIntegrity(): PlayIntegrity? {
            googlePlayIntegrity?.let { return it }
            val context = appContext ?: return null
            return synchronized(this) {
                googlePlayIntegrity ?: GooglePlayIntegrity(context).also { googlePlayIntegrity = it }
            }
        }
    }
}
