package com.payriff.android.attestation

import com.google.android.play.core.integrity.model.StandardIntegrityErrorCode
import com.payriff.android.Payriff
import com.payriff.android.PayriffConfig
import com.payriff.android.PayriffError
import com.payriff.android.PayriffErrorCode
import com.payriff.android.card.FakeTransport
import com.payriff.android.card.HOST
import com.payriff.android.card.credentials
import com.payriff.android.card.http
import com.payriff.android.card.ok
import com.payriff.android.internal.DeviceIntegrityGuard
import com.payriff.android.internal.attestation.AttestationBinding
import com.payriff.android.internal.attestation.AttestationRequest
import com.payriff.android.internal.attestation.DeviceAttestation
import com.payriff.android.internal.attestation.PlayIntegrityFailure
import com.payriff.android.internal.card.CardApiClient
import com.payriff.android.internal.card.EncryptedCard
import com.payriff.android.testing.FakePlayIntegrity
import com.payriff.android.testing.HostAppRule
import com.payriff.android.testing.LogCapture
import com.payriff.android.testing.Vectors
import com.payriff.android.testing.Vectors.objects
import com.payriff.android.testing.Vectors.stringOrNull
import com.payriff.android.testing.Vectors.toStringMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * CONTRACT §21 against `attestation.json`, through the real Client API with a fake Play Integrity and a fake HTTP
 * transport: the binding, the order field, the `/pay` headers of each outcome, the reason of each Play Integrity error,
 * Payriff's `/pay` answers and the time limit. Android's rows only; the iOS rows are the iOS SDK's.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AttestationVectorsTest {

    @get:Rule
    val logs = LogCapture()

    @get:Rule
    val hostApp = HostAppRule(debuggable = true)

    private val vectors = Vectors.load("attestation.json")
    private val binding = vectors.getJSONArray("binding").objects().first()
    private val orderId: String = binding.getString("orderId")
    private val challenge: String = binding.getString("challenge")
    private val orderPath = "/api/v3/client/orders/$orderId"
    private val payPath = "$orderPath/pay"

    @Before
    fun setUp() {
        Payriff.reset()
        Payriff.configure(PayriffConfig(enableLogging = true))
    }

    private val scopes = mutableListOf<CoroutineScope>()

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
        Payriff.reset()
    }

    /**
     * A Client API over a fake transport and a fake Play Integrity. Preparations run in a supervisor scope of the test's
     * scheduler, as in the SDK, where a failed warm-up is never reported.
     */
    private inner class Setup(scope: TestScope) {
        val transport = FakeTransport { scope.testScheduler.currentTime }
        val integrity = FakePlayIntegrity()
        val attestation = DeviceAttestation(
            { integrity },
            CoroutineScope(StandardTestDispatcher(scope.testScheduler) + SupervisorJob()).also { scopes += it },
        )
        val client = CardApiClient(credentials(), transport, attestation)
    }

    private fun orderPayload(mobileAttestation: String?): String =
        """{"orderId":"$orderId","amount":10.5,"currency":"AZN","status":"CREATED","paymentMethods":["CARD","GOOGLE_PAY"]""" +
            (mobileAttestation?.let { ""","mobileAttestation":$it""" } ?: "") + "}"

    private fun attesting(project: String? = "\"123456789012\"") =
        """{"mode":"enforce","challenge":"$challenge"""" + (project?.let { ""","androidCloudProjectNumber":$it""" } ?: "") + "}"

    private fun card() = EncryptedCard("Q0lQSEVSVEVYVA==".toByteArray(Charsets.US_ASCII), "WRAPPED+KEY/==")

    /** The attestation headers of [headers]: Android's and iOS's, so a stray header of the other platform shows too. */
    private fun attestationHeaders(headers: Map<String, String>): Map<String, String> =
        headers.filterKeys { it.startsWith("X-Integrity-", ignoreCase = true) || it.startsWith("X-App-Attest-", ignoreCase = true) }

    private suspend fun expectError(block: suspend () -> Unit): PayriffError {
        try {
            block()
        } catch (e: PayriffError) {
            return e
        }
        fail("expected a PayriffError")
        throw AssertionError()
    }

    @Test
    fun timeLimitIsTheVectors() {
        assertEquals(vectors.getLong("timeLimitMs"), DeviceAttestation.TIME_LIMIT_MILLIS)
    }

    @Test
    fun requestHashIsTheVectors() {
        for (case in vectors.getJSONArray("binding").objects()) {
            val hash = AttestationBinding.requestHash(case.getString("challenge"), case.getString("orderId"))
            assertEquals(case.getString("orderId"), case.getString("requestHash"), hash)
            assertEquals(43, hash.length)
        }
    }

    @Test
    fun orderFieldDecidesAttestation() = runTest {
        for (case in vectors.getJSONArray("orderField").objects()) {
            val name = case.getString("name")
            val payload = case.getJSONObject("payload")
            // The parser alone, on the vector's payload.
            val parsed = AttestationRequest.of(payload)
            // The whole read: GET order through the Client API, then what the next /pay will use.
            val setup = Setup(this)
            val body = JSONObject(payload.toString()).put("orderId", orderId).put("status", "CREATED")
            setup.transport.on("GET", orderPath, http(200, ok(body.toString())))
            setup.client.order(orderId)
            val read = setup.attestation.requestFor(HOST, orderId)
            for (request in listOf(parsed, read)) {
                if (!case.getBoolean("attest")) {
                    assertNull(name, request)
                    continue
                }
                checkNotNull(request) { "$name: expected attestation" }
                assertEquals(name, case.getString("challenge"), request.challenge)
                val project = if (case.isNull("androidCloudProjectNumber")) null else case.getLong("androidCloudProjectNumber")
                assertEquals(name, project, request.cloudProjectNumber)
                assertFalse("$name: the challenge is never in toString", request.challenge in request.toString())
            }
        }
    }

    @Test
    fun payHeadersAreTheVectors() = runTest {
        for (case in vectors.getJSONArray("headers").objects()) {
            val platform = case.getString("platform")
            if (platform != "android" && platform != "any") continue
            val name = case.getString("name")
            val setup = Setup(this)
            val outcome = case.opt("outcome")
            val mobileAttestation = when {
                outcome == "notRequested" -> null
                // One token for the card's /pay and one for the wallet's: each /pay gets a fresh one.
                outcome is JSONObject && outcome.has("token") -> attesting().also { repeat(2) { setup.integrity.nextTokens += outcome.getString("token") } }
                outcome is JSONObject && outcome.stringOrNull("error") == "PLAY_SERVICES_UNAVAILABLE" -> attesting().also {
                    setup.integrity.prepareAlwaysFails = PlayIntegrityFailure(StandardIntegrityErrorCode.API_NOT_AVAILABLE)
                }
                outcome is JSONObject && outcome.stringOrNull("error") == "PLAY_INTEGRITY_ERROR:TIMEOUT" -> attesting().also {
                    setup.integrity.requestHangs = true
                }
                else -> error("$name: no fake for the outcome $outcome")
            }
            setup.transport.on("GET", orderPath, http(200, ok(orderPayload(mobileAttestation))))
            setup.transport.on("POST", payPath, http(200, ok("""{"nextAction":"CHECK_STATUS"}""")))
            setup.client.order(orderId)
            setup.client.pay(orderId, card(), "idem-1")
            setup.client.payWithWallet(orderId, "GOOGLE_PAY", "WALLET-TOKEN", "idem-2")
            val posts = setup.transport.requestsTo(payPath)
            assertEquals(name, 2, posts.size)
            for (post in posts) assertEquals(name, case.getJSONObject("headers").toStringMap(), attestationHeaders(post.headers))
            if (outcome == "notRequested") {
                assertTrue("$name: Play Integrity is never called", setup.integrity.prepares.isEmpty() && setup.integrity.requests.isEmpty())
            }
        }
    }

    @Test
    fun androidErrorsMapToTheVectorsReasons() = runTest {
        for (case in vectors.getJSONArray("androidErrors").objects()) {
            val errorCode = case.getString("errorCode")
            val setup = Setup(this)
            var project: String? = "\"123456789012\""
            val code: Int? = when (errorCode) {
                "timeout" -> null.also { setup.integrity.requestHangs = true }
                "no valid androidCloudProjectNumber" -> null.also { project = null }
                "any other exception" -> null.also { setup.integrity.requestFailures += IllegalStateException("4242424242424242") }
                else -> StandardIntegrityErrorCode::class.java.getField(errorCode).getInt(null)
            }
            if (code != null) {
                // CONTRACT §21.4: INTEGRITY_TOKEN_PROVIDER_INVALID is the reason only once the one re-prepare failed too.
                val times = if (code == StandardIntegrityErrorCode.INTEGRITY_TOKEN_PROVIDER_INVALID) 2 else 1
                repeat(times) { setup.integrity.requestFailures += PlayIntegrityFailure(code) }
            }
            setup.transport.on("GET", orderPath, http(200, ok(orderPayload(attesting(project)))))
            setup.transport.on("POST", payPath, http(200, ok("""{"nextAction":"CHECK_STATUS"}""")))
            setup.client.order(orderId)
            val started = testScheduler.currentTime
            setup.client.pay(orderId, card(), "idem-1")
            val expected = case.getString("header").replace("{code}", code.toString())
            val post = setup.transport.requestsTo(payPath).single()
            assertEquals(errorCode, mapOf("X-Integrity-Platform" to "android", "X-Integrity-Error" to expected), attestationHeaders(post.headers))
            assertTrue("$errorCode: logged", logs.lines.any { it.endsWith("[WARNING] Device attestation failed: $expected") })
            when (errorCode) {
                "timeout" -> assertEquals("sent after exactly 10 s", DeviceAttestation.TIME_LIMIT_MILLIS, post.time - started)
                "no valid androidCloudProjectNumber" -> assertTrue("Play Integrity is never called", setup.integrity.prepares.isEmpty())
                "INTEGRITY_TOKEN_PROVIDER_INVALID" -> {
                    assertEquals("prepared again once", 2, setup.integrity.prepares.size)
                    assertEquals("requested again once", 2, setup.integrity.requests.size)
                }
                else -> assertEquals(errorCode, 1, setup.integrity.requests.size)
            }
            if (code != null && code != StandardIntegrityErrorCode.INTEGRITY_TOKEN_PROVIDER_INVALID) {
                // The same reason when the prepare fails with that code.
                val failingPrepare = Setup(this)
                failingPrepare.integrity.prepareAlwaysFails = PlayIntegrityFailure(code)
                failingPrepare.transport.on("GET", orderPath, http(200, ok(orderPayload(attesting(project)))))
                failingPrepare.transport.on("POST", payPath, http(200, ok("""{"nextAction":"CHECK_STATUS"}""")))
                failingPrepare.client.order(orderId)
                failingPrepare.client.pay(orderId, card(), "idem-1")
                val sent = failingPrepare.transport.requestsTo(payPath).single()
                assertEquals("$errorCode at prepare", expected, sent.headers["X-Integrity-Error"])
                assertTrue("no token request without a provider", failingPrepare.integrity.requests.isEmpty())
            }
        }
        for (line in logs.lines) assertFalse("the exception's message is never logged: $line", "4242424242424242" in line)
    }

    @Test
    fun payErrorsMapAsTheVectorSays() = runTest {
        for (case in vectors.getJSONArray("payErrors").objects()) {
            val name = case.getString("name")
            val android = case.optJSONObject("android") ?: continue
            val expected = PayriffErrorCode.valueOf(android.getString("error"))
            assertEquals(name, "failed", android.getString("result"))
            val reply = http(case.getInt("status"), case.getJSONObject("body").toString())
            for (wallet in listOf(false, true)) {
                val setup = Setup(this)
                setup.transport.on("GET", orderPath, http(200, ok(orderPayload(attesting()))))
                setup.transport.on("POST", payPath, reply)
                setup.client.order(orderId)
                logs.lines.clear()
                val error = expectError {
                    if (wallet) setup.client.payWithWallet(orderId, "GOOGLE_PAY", "WALLET-TOKEN", "idem-1") else setup.client.pay(orderId, card(), "idem-1")
                }
                val label = "$name (wallet: $wallet)"
                assertEquals(label, expected, error.code)
                assertEquals(label, 403, error.httpStatus)
                assertEquals(label, case.getJSONObject("body").getString("code"), error.payriffCode)
                assertFalse(label, error.isFatal)
                assertEquals("never retried", 1, setup.transport.requestsTo(payPath).size)
                if (expected == PayriffErrorCode.DEVICE_COMPROMISED) {
                    assertEquals(label, DeviceIntegrityGuard.BLOCK_MESSAGE, error.message)
                    assertFalse(label, error.isRetryable)
                } else {
                    // CONTRACT §16.3, unchanged: PAYMENT_FAILED with the server's message.
                    assertEquals(label, case.getJSONObject("body").getString("message"), error.message)
                    assertTrue(label, error.isRetryable)
                }
                val warned = logs.lines.any { it.endsWith("[WARNING] Payriff requires device attestation for this payment (14032).") }
                assertEquals(label, name == "14032", warned)
            }
        }
        // §21.6 is about /pay: a GET order that answers 403 14030 keeps the §16.3 mapping.
        val setup = Setup(this)
        setup.transport.on("GET", orderPath, http(403, """{"code":"14030","message":"Device integrity check failed"}"""))
        assertEquals(PayriffErrorCode.PAYMENT_FAILED, expectError { setup.client.order(orderId) }.code)
    }
}
