package com.payriff.android.attestation

import com.google.android.play.core.integrity.model.StandardIntegrityErrorCode
import com.payriff.android.Payriff
import com.payriff.android.PayriffConfig
import com.payriff.android.PayriffEnvironment
import com.payriff.android.card.CLIENT_SECRET
import com.payriff.android.card.FakeTransport
import com.payriff.android.card.HOST
import com.payriff.android.card.PUBLISHABLE_KEY
import com.payriff.android.card.credentials
import com.payriff.android.card.http
import com.payriff.android.card.ok
import com.payriff.android.internal.HttpLog
import com.payriff.android.internal.attestation.AttestationBinding
import com.payriff.android.internal.attestation.DeviceAttestation
import com.payriff.android.internal.attestation.PlayIntegrity
import com.payriff.android.internal.attestation.PlayIntegrityFailure
import com.payriff.android.internal.card.CardApiClient
import com.payriff.android.internal.card.EncryptedCard
import com.payriff.android.testing.FakePlayIntegrity
import com.payriff.android.testing.HostAppRule
import com.payriff.android.testing.LogCapture
import com.payriff.android.testing.Vectors
import com.payriff.android.testing.Vectors.objects
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * CONTRACT §21.2–§21.4 and §21.8 on Android, through the real Client API with a fake Play Integrity and a fake HTTP
 * transport, in virtual time: one provider per project number, prepared once at a time, the warm-up joined by the tap,
 * the one re-prepare, the 10 s of each attempt, a fresh token for every attempt (the 429 and network retries included),
 * the latest read deciding, and logs that never show the challenge, the request hash or the token.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceAttestationTest {

    @get:Rule
    val logs = LogCapture()

    @get:Rule
    val hostApp = HostAppRule(debuggable = true)

    private val binding = Vectors.load("attestation.json").getJSONArray("binding").objects().first()
    private val orderId: String = binding.getString("orderId")
    private val challenge: String = binding.getString("challenge")
    private val requestHash: String = binding.getString("requestHash")
    private val orderPath = "/api/v3/client/orders/$orderId"
    private val payPath = "$orderPath/pay"
    private val scopes = mutableListOf<CoroutineScope>()

    @Before
    fun setUp() {
        Payriff.reset()
        Payriff.configure(PayriffConfig(enableLogging = true))
    }

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
        Payriff.reset()
    }

    private inner class Setup(scope: TestScope, integrity: FakePlayIntegrity? = FakePlayIntegrity()) {
        val transport = FakeTransport { scope.testScheduler.currentTime }
        val integrity: FakePlayIntegrity = integrity ?: FakePlayIntegrity()
        val attestation = DeviceAttestation(
            { integrity },
            CoroutineScope(StandardTestDispatcher(scope.testScheduler) + SupervisorJob()).also { scopes += it },
        )
        val client = CardApiClient(credentials(), transport, attestation)

        fun order(id: String = orderId, mobileAttestation: String? = attesting()) {
            transport.on("GET", "/api/v3/client/orders/$id", http(200, ok(payload(id, mobileAttestation))))
        }
    }

    private fun payload(id: String, mobileAttestation: String?) =
        """{"orderId":"$id","amount":10.5,"currency":"AZN","status":"CREATED","paymentMethods":["CARD","GOOGLE_PAY"]""" +
            (mobileAttestation?.let { ""","mobileAttestation":$it""" } ?: "") + "}"

    private fun attesting(project: String = "123456789012", mode: String = "enforce") =
        """{"mode":"$mode","challenge":"$challenge","androidCloudProjectNumber":"$project"}"""

    private fun card() = EncryptedCard("Q0lQSEVSVEVYVA==".toByteArray(Charsets.US_ASCII), "WRAPPED+KEY/==")

    private val checkStatus = http(200, ok("""{"nextAction":"CHECK_STATUS"}"""))

    @Test
    fun oneProviderPerProjectNumberAndTheWarmUpIsJoined() = runTest {
        val s = Setup(this)
        s.integrity.prepareDelayMillis = 4_000
        s.order()
        s.order("o2")
        s.transport.on("POST", payPath, checkStatus)
        s.transport.on("POST", "/api/v3/client/orders/o2/pay", checkStatus)

        s.client.order(orderId)
        // Reading the order warms the provider up in the background; the read itself does not wait.
        assertEquals(0L, testScheduler.currentTime)
        delay(1_000)
        s.client.pay(orderId, card(), "idem-1")
        // The tap joined the warm-up that was running (ready at 4 s) instead of preparing again.
        val first = s.transport.requestsTo(payPath).single()
        assertEquals(4_000L, first.time)
        assertEquals(listOf(123456789012L), s.integrity.prepares)
        assertEquals("eyJhbGciOi.TOKEN-1", first.headers["X-Integrity-Token"])

        // Another order with the same project number uses the same provider.
        s.client.order("o2")
        s.client.payWithWallet("o2", "GOOGLE_PAY", "WALLET-TOKEN", "idem-2")
        assertEquals(1, s.integrity.prepares.size)
        assertEquals("eyJhbGciOi.TOKEN-2", s.transport.requestsTo("/api/v3/client/orders/o2/pay").single().headers["X-Integrity-Token"])
        assertEquals(listOf(requestHash, AttestationBinding.requestHash(challenge, "o2")), s.integrity.requests)
    }

    @Test
    fun neverTwoPreparesAtTheSameTime() = runTest {
        val s = Setup(this)
        s.integrity.prepareDelayMillis = 2_000
        s.order(mobileAttestation = attesting(project = "111"))
        s.order("o2", attesting(project = "222"))
        s.client.order(orderId)
        s.client.order("o2")
        advanceUntilIdle()
        assertEquals(listOf(111L, 222L), s.integrity.prepares)
        assertEquals(1, s.integrity.mostConcurrentPrepares)
        assertEquals("the second waited for the first", 4_000L, testScheduler.currentTime)
    }

    @Test
    fun anInvalidProviderIsPreparedAgainOnce() = runTest {
        val s = Setup(this)
        s.integrity.requestFailures += PlayIntegrityFailure(StandardIntegrityErrorCode.INTEGRITY_TOKEN_PROVIDER_INVALID)
        s.order()
        s.transport.on("POST", payPath, checkStatus)
        s.client.order(orderId)
        s.client.pay(orderId, card(), "idem-1")
        assertEquals(2, s.integrity.prepares.size)
        assertEquals(listOf(requestHash, requestHash), s.integrity.requests)
        assertEquals("eyJhbGciOi.TOKEN-1", s.transport.requestsTo(payPath).single().headers["X-Integrity-Token"])
        // The new provider is kept: the next payment prepares nothing.
        s.client.pay(orderId, card(), "idem-2")
        assertEquals(2, s.integrity.prepares.size)
    }

    @Test
    fun aFailedWarmUpShowsNothingAndTheTapPreparesAgain() = runTest {
        val s = Setup(this)
        s.integrity.prepareFailures += PlayIntegrityFailure(StandardIntegrityErrorCode.NETWORK_ERROR)
        s.order()
        s.transport.on("POST", payPath, checkStatus)
        s.client.order(orderId)
        advanceUntilIdle()
        assertEquals(1, s.integrity.prepares.size)
        assertFalse("a warm-up never logs", logs.lines.any { "Device attestation" in it })
        s.client.pay(orderId, card(), "idem-1")
        assertEquals(2, s.integrity.prepares.size)
        assertEquals("eyJhbGciOi.TOKEN-1", s.transport.requestsTo(payPath).single().headers["X-Integrity-Token"])
    }

    @Test
    fun eachAttemptHasItsOwnTenSecondsAndTheRetryJoinsTheRunningPrepare() = runTest {
        val s = Setup(this)
        s.integrity.prepareDelayMillis = 15_000
        s.order()
        s.transport.on("POST", payPath, FakeTransport.Reply.NoResponse(), checkStatus)
        s.client.order(orderId)
        s.client.pay(orderId, card(), "idem-1")
        val posts = s.transport.requestsTo(payPath)
        assertEquals(2, posts.size)
        // Attempt 1: the step gives up after 10 s, and /pay goes with the reason.
        assertEquals(10_000L, posts[0].time)
        assertEquals("PLAY_INTEGRITY_ERROR:TIMEOUT", posts[0].headers["X-Integrity-Error"])
        assertNull(posts[0].headers["X-Integrity-Token"])
        // The network retry, 1 s later, starts a new step: it joins the prepare still running (ready at 15 s).
        assertEquals(15_000L, posts[1].time)
        assertEquals("eyJhbGciOi.TOKEN-1", posts[1].headers["X-Integrity-Token"])
        assertNull(posts[1].headers["X-Integrity-Error"])
        assertEquals("never a second prepare while one runs", 1, s.integrity.prepares.size)
        // Apart from the attestation, the retry is the same request.
        assertEquals(posts[0].headers - ATTESTATION, posts[1].headers - ATTESTATION)
        assertEquals(posts[0].bodyText, posts[1].bodyText)
    }

    @Test
    fun everyAttemptGetsAFreshTokenOnTheRateLimitRetries() = runTest {
        val s = Setup(this)
        s.integrity.requestDelayMillis = 200
        s.order()
        val tooMany = http(429, "")
        s.transport.on("POST", payPath, tooMany, tooMany, checkStatus)
        s.client.order(orderId)
        advanceUntilIdle()
        val started = testScheduler.currentTime
        s.client.payWithWallet(orderId, "GOOGLE_PAY", "WALLET-TOKEN", "idem-1")
        val posts = s.transport.requestsTo(payPath)
        assertEquals(listOf("eyJhbGciOi.TOKEN-1", "eyJhbGciOi.TOKEN-2", "eyJhbGciOi.TOKEN-3"), posts.map { it.headers["X-Integrity-Token"] })
        // Each attempt: its token (200 ms), then the backoff of 1 s and 2 s before the next step.
        assertEquals(listOf(200L, 1_400L, 3_600L), posts.map { it.time - started })
        assertEquals(List(3) { requestHash }, s.integrity.requests)
        assertEquals(setOf("idem-1"), posts.map { it.headers["X-Idempotency-Key"] }.toSet())
        assertEquals(1, posts.map { it.bodyText }.toSet().size)
        assertEquals("'not requested' is never logged for an order that asks", 0, logs.lines.count { "not requested" in it })
        assertEquals(3, logs.lines.count { it.endsWith("[INFO] Device attestation: Play Integrity token ready") })
    }

    @Test
    fun theLatestReadDecides() = runTest {
        val s = Setup(this)
        s.transport.on(
            "GET",
            orderPath,
            http(200, ok(payload(orderId, attesting()))),
            http(200, ok(payload(orderId, null))),
            http(200, ok(payload(orderId, attesting(mode = "OFF")))),
            http(200, ok(payload(orderId, attesting(mode = "monitor")))),
        )
        s.transport.on("POST", payPath, checkStatus)
        val expectations = listOf(true, false, false, true)
        for (attests in expectations) {
            s.client.order(orderId)
            s.client.pay(orderId, card(), "idem")
            val headers = s.transport.requests.last().headers
            assertEquals(attests, headers.containsKey("X-Integrity-Platform"))
            assertEquals(attests, headers.containsKey("X-Integrity-Token"))
        }
        assertEquals(2, logs.lines.count { it.endsWith("[INFO] Device attestation: not requested") })
        assertEquals("the sandbox host is another order", null, s.attestation.requestFor("https://sb-api.payriff.com", orderId))
        assertTrue(s.attestation.requestFor(HOST, orderId) != null)
    }

    @Test
    fun theTrimmedOrderIdOfThePathIsBound() = runTest {
        val s = Setup(this)
        s.order()
        s.transport.on("POST", payPath, checkStatus)
        s.client.order("  $orderId ")
        s.client.pay(" $orderId\n", card(), "idem-1")
        assertEquals(listOf(requestHash), s.integrity.requests)
        assertEquals("eyJhbGciOi.TOKEN-1", s.transport.requestsTo(payPath).single().headers["X-Integrity-Token"])
    }

    @Test
    fun withoutPlayIntegrityOrWithAMalformedTokenTheReasonIsUnknown() = runTest {
        // No Context known: Play Integrity cannot be created.
        val transport = FakeTransport { testScheduler.currentTime }
        val noContext = DeviceAttestation({ null }, CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()).also { scopes += it })
        val client = CardApiClient(credentials(), transport, noContext)
        transport.on("GET", orderPath, http(200, ok(payload(orderId, attesting()))))
        transport.on("POST", payPath, checkStatus)
        client.order(orderId)
        client.pay(orderId, card(), "idem-1")
        assertEquals("PLAY_INTEGRITY_ERROR:UNKNOWN", transport.requestsTo(payPath).single().headers["X-Integrity-Error"])

        // A token that is not a valid header value is never sent; the payment still goes.
        val s = Setup(this)
        s.integrity.nextTokens += "eyJ\r\nX-Injected: 1"
        s.order()
        s.transport.on("POST", payPath, checkStatus)
        s.client.order(orderId)
        s.client.pay(orderId, card(), "idem-1")
        val sent = s.transport.requestsTo(payPath).single().headers
        assertEquals("PLAY_INTEGRITY_ERROR:UNKNOWN", sent["X-Integrity-Error"])
        assertFalse(sent.containsKey("X-Integrity-Token") || sent.containsKey("X-Injected"))
    }

    @Test
    fun anIncompatiblePlayIntegrityLibraryNeverStopsThePayment() = runTest {
        val missingClass = DeviceAttestation(
            { throw NoClassDefFoundError("com/google/android/play/core/integrity/IntegrityManagerFactory") },
            CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()).also { scopes += it },
        )
        val missingMethod = DeviceAttestation(
            {
                object : PlayIntegrity {
                    override suspend fun prepare(cloudProjectNumber: Long): PlayIntegrity.TokenProvider =
                        throw NoSuchMethodError("prepareIntegrityToken")
                }
            },
            CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()).also { scopes += it },
        )
        for (attestation in listOf(missingClass, missingMethod)) {
            val transport = FakeTransport { testScheduler.currentTime }
            val client = CardApiClient(credentials(), transport, attestation)
            transport.on("GET", orderPath, http(200, ok(payload(orderId, attesting()))))
            transport.on("POST", payPath, checkStatus)
            // Neither the read (and its warm-up) nor the payment fails.
            client.order(orderId)
            advanceUntilIdle()
            client.pay(orderId, card(), "idem-1")
            assertEquals("PLAY_INTEGRITY_ERROR:UNKNOWN", transport.requestsTo(payPath).single().headers["X-Integrity-Error"])
        }
    }

    /** No attestation header without the field, as in revision 13. `X-Payriff-Sdk` (revision 17) is on every request. */
    @Test
    fun withoutTheFieldPayIsAsInRevision13() = runTest {
        val s = Setup(this)
        s.order(mobileAttestation = null)
        s.transport.on("POST", payPath, checkStatus)
        s.client.order(orderId)
        s.client.pay(orderId, card(), "idem-1")
        s.client.payWithWallet(orderId, "GOOGLE_PAY", "WALLET-TOKEN", "idem-2")
        val (cardPay, walletPay) = s.transport.requestsTo(payPath)
        assertEquals(
            mapOf(
                "X-Public-Key" to PUBLISHABLE_KEY,
                "X-Client-Secret" to CLIENT_SECRET,
                "X-Client-App-Id" to com.payriff.android.card.APP_ID,
                "X-Payriff-Sdk" to "k.${Payriff.VERSION}",
                "Accept" to "application/json",
                "Content-Type" to "application/json",
                "x-secret-key" to "WRAPPED+KEY/==",
                "X-Idempotency-Key" to "idem-1",
            ),
            cardPay.headers,
        )
        assertEquals(
            listOf("X-Public-Key", "X-Client-Secret", "X-Client-App-Id", "X-Payriff-Sdk", "Accept", "Content-Type", "X-Idempotency-Key"),
            walletPay.headers.keys.toList(),
        )
        assertEquals("k.${Payriff.VERSION}", walletPay.headers["X-Payriff-Sdk"])
        assertEquals("""{"method":"CARD","encryptedMessage":"Q0lQSEVSVEVYVA=="}""", cardPay.bodyText)
        assertEquals("""{"method":"GOOGLE_PAY","encryptedMessage":"WALLET-TOKEN"}""", walletPay.bodyText)
        assertEquals("no delay", 0L, walletPay.time)
        assertTrue("Play Integrity is never called", s.integrity.prepares.isEmpty() && s.integrity.requests.isEmpty())
    }

    @Test
    fun logsNeverShowTheChallengeTheRequestHashOrTheToken() = runTest {
        Payriff.configure(PayriffConfig(publishableKey = PUBLISHABLE_KEY, environment = PayriffEnvironment.PRODUCTION, enableLogging = true))
        val s = Setup(this)
        val token = "eyJhbGciOiJBMjU2S1ciLCJlbmMiOiJBMjU2R0NNIn0.SECRET_TOKEN_VALUE"
        s.integrity.nextTokens += token
        // The warm-up fails; the first attempt joins it and sends the reason, the retry prepares again and gets a token.
        s.integrity.prepareFailures += PlayIntegrityFailure(StandardIntegrityErrorCode.NETWORK_ERROR)
        s.order()
        s.transport.on("POST", payPath, http(429, ""), checkStatus)
        s.client.order(orderId)
        s.client.pay(orderId, card(), "idem-1")
        assertTrue(HttpLog.isOn())

        val lines = logs.lines.toList()
        for (line in lines) {
            assertFalse("challenge in $line", challenge in line)
            assertFalse("request hash in $line", requestHash in line)
            assertFalse("token in $line", token in line || "SECRET_TOKEN_VALUE" in line)
        }
        // The allowed lines (CONTRACT §21.8), and the debug HTTP lines with the proofs redacted.
        assertTrue(lines.any { it.endsWith("[WARNING] Device attestation failed: PLAY_INTEGRITY_ERROR:-3") })
        assertTrue(lines.any { it.endsWith("[INFO] Device attestation: Play Integrity token ready") })
        val requests = lines.filter { it.startsWith("[Payriff] [DEBUG] HTTP request\n") && "/pay" in it }
        assertEquals(2, requests.size)
        assertTrue(requests[0], "\"X-Integrity-Error\": \"PLAY_INTEGRITY_ERROR:-3\"" in requests[0])
        assertTrue(requests[0], "\"X-Integrity-Platform\": \"android\"" in requests[0])
        assertTrue(requests[1], "\"X-Integrity-Token\": \"<redacted>\"" in requests[1])
        val orderResponse = lines.single { it.startsWith("[Payriff] [DEBUG] HTTP response\n") && "\"mobileAttestation\"" in it }
        assertTrue(orderResponse, "\"challenge\": \"***(${challenge.length})\"" in orderResponse)
        assertTrue(orderResponse, "\"androidCloudProjectNumber\": \"123456789012\"" in orderResponse)
    }

    @Test
    fun theHeaderAndBodyRulesOfTheDebugLines() {
        assertEquals(
            mapOf(
                "X-App-Attest-Assertion" to "<redacted>",
                "X-App-Attest-Client-Data" to "<redacted>",
                "X-App-Attest-Key-Id" to "<redacted>",
                "X-Integrity-Error" to "PLAY_INTEGRITY_ERROR:TIMEOUT",
                "X-Integrity-Platform" to "android",
                "x-integrity-token" to "<redacted>",
            ),
            HttpLog.redactHeaders(
                mapOf(
                    "x-integrity-token" to "eyJ.TOKEN",
                    "X-Integrity-Platform" to "android",
                    "X-Integrity-Error" to "PLAY_INTEGRITY_ERROR:TIMEOUT",
                    "X-App-Attest-Key-Id" to "S2V5SWQ=",
                    "X-App-Attest-Assertion" to "QVNTRVJUSU9O",
                    "X-App-Attest-Client-Data" to "eyJjaGFsbGVuZ2UiOiJBIn0=",
                ),
            ),
        )
        assertEquals(
            """{"mobileAttestation":{"mode":"enforce","challenge":"***(43)","androidCloudProjectNumber":"1"},""" +
                """"keyId":"***(8)","attestation":"***(4)","assertion":"***(4)","clientData":"***(4)"}""",
            HttpLog.redactBody(
                """{"mobileAttestation":{"mode":"enforce","challenge":"$challenge","androidCloudProjectNumber":"1"},""" +
                    """"keyId":"S2V5SWQ=","attestation":"QVRU","assertion":"QVNT","clientData":"Q0xJ"}""",
            ),
        )
    }

    private companion object {
        val ATTESTATION = setOf("X-Integrity-Platform", "X-Integrity-Token", "X-Integrity-Error")
    }
}
