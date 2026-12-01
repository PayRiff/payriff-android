package com.payriff.android.attestation

import com.payriff.android.Payriff
import com.payriff.android.PayriffConfig
import com.payriff.android.PayriffError
import com.payriff.android.PayriffErrorCode
import com.payriff.android.PayriffGooglePayConfig
import com.payriff.android.PayriffLanguage
import com.payriff.android.PayriffResult
import com.payriff.android.card.CLIENT_SECRET
import com.payriff.android.card.FakeTransport
import com.payriff.android.card.PUBLISHABLE_KEY
import com.payriff.android.card.credentials
import com.payriff.android.card.http
import com.payriff.android.card.ok
import com.payriff.android.card.testCard
import com.payriff.android.internal.DeviceIntegrityGuard
import com.payriff.android.internal.PaymentGuard
import com.payriff.android.internal.attestation.AttestationBinding
import com.payriff.android.internal.attestation.DeviceAttestation
import com.payriff.android.internal.card.CardApiClient
import com.payriff.android.internal.card.CardConfirmation
import com.payriff.android.internal.card.CardCrypto
import com.payriff.android.internal.card.CardHandoffs
import com.payriff.android.internal.card.CardSheetRequest
import com.payriff.android.internal.card.NextAction
import com.payriff.android.internal.card.PaymentViewController
import com.payriff.android.internal.card.PaymentViewState
import com.payriff.android.internal.wallet.GooglePayApi
import com.payriff.android.internal.wallet.GooglePayButtonController
import com.payriff.android.internal.wallet.GooglePayOutcome
import com.payriff.android.internal.wallet.GooglePayPayment
import com.payriff.android.internal.wallet.GooglePayTransaction
import com.payriff.android.testing.FakePlayIntegrity
import com.payriff.android.testing.HostAppRule
import com.payriff.android.testing.LogCapture
import com.payriff.android.testing.Vectors
import com.payriff.android.testing.Vectors.objects
import com.payriff.android.testing.offeredGooglePay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.security.SecureRandom

/**
 * CONTRACT §21 in the payment flows: the card flow attests with its own order read (§16.7 step 2), Google Pay with the
 * read of the view or button (§17.7), with a fresh token on every attempt; Payriff's `14030` ends the payment with
 * `DEVICE_COMPROMISED`, and the payment view and the standalone button then behave as on a device that failed the
 * integrity check (§16.16, §17.10). Fakes only: Play Integrity, Google Pay and the Client API.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AttestationFlowsTest {

    @get:Rule
    val logs = LogCapture()

    @get:Rule
    val hostApp = HostAppRule(debuggable = true)

    private val binding = Vectors.load("attestation.json").getJSONArray("binding").objects()[1]
    private val orderId: String = binding.getString("orderId")
    private val challenge: String = binding.getString("challenge")
    private val orderPath = "/api/v3/client/orders/$orderId"
    private val payPath = "$orderPath/pay"
    private val scopes = mutableListOf<CoroutineScope>()
    private val refused = http(403, """{"code":"14030","message":"Device integrity check failed"}""")

    private val transaction = GooglePayTransaction(
        gateway = "payriff",
        gatewayMerchantId = "BCR2DN4T",
        totalPrice = "10.50",
        currencyCode = "AZN",
        countryCode = "AZ",
        merchantName = "Test Merchant",
        merchantId = null,
    )

    @Before
    fun setUp() {
        Payriff.reset()
        Payriff.configure(PayriffConfig(publishableKey = PUBLISHABLE_KEY, enableLogging = true, googlePay = PayriffGooglePayConfig()))
        PaymentGuard.clock = { 0L }
    }

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
        DeviceAttestation.forTests = null
        Payriff.reset()
    }

    private fun TestScope.supervisorScope(): CoroutineScope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()).also { scopes += it }

    /** The SDK's process-wide attestation, with a fake Play Integrity: what `Payriff.retrieveOrder` and the flows use. */
    private fun TestScope.sharedAttestation(integrity: FakePlayIntegrity): DeviceAttestation =
        DeviceAttestation({ integrity }, supervisorScope()).also { DeviceAttestation.forTests = it }

    private fun payload(mobileAttestation: Boolean = true) =
        """{"orderId":"$orderId","amount":10.5,"currency":"AZN","merchantName":"Test Merchant","status":"CREATED",""" +
            """"paymentMethods":["CARD","GOOGLE_PAY"],"googlePay":{"gateway":"payriff","gatewayMerchantId":"BCR2DN4T"}""" +
            (if (mobileAttestation) ""","mobileAttestation":{"mode":"enforce","challenge":"$challenge","androidCloudProjectNumber":123456789012}""" else "") +
            "}"

    private val testKey = CardCrypto.publicKey(java.util.Base64.getDecoder().decode(Vectors.load("card_crypto.json").getString("testPublicKeySpki")))

    // region Card

    @Test
    fun theCardFlowAttestsWithItsOwnOrderRead() = runTest {
        val integrity = FakePlayIntegrity()
        val transport = FakeTransport { testScheduler.currentTime }
        transport.on("GET", orderPath, http(200, ok(payload())))
        transport.on("POST", payPath, http(429, ""), http(200, ok("""{"nextAction":"CHECK_STATUS"}""")))
        val confirmation = CardConfirmation(
            api = CardApiClient(credentials(), transport, DeviceAttestation({ integrity }, supervisorScope())),
            encrypt = { CardCrypto.encrypt(it, testKey, SecureRandom()) },
            newIdempotencyKey = { "idem-1" },
        )
        assertTrue(confirmation.run(orderId, testCard()) === NextAction.CheckStatus)
        val posts = transport.requestsTo(payPath)
        assertEquals(2, posts.size)
        assertEquals(listOf("eyJhbGciOi.TOKEN-1", "eyJhbGciOi.TOKEN-2"), posts.map { it.headers["X-Integrity-Token"] })
        assertEquals(listOf("android", "android"), posts.map { it.headers["X-Integrity-Platform"] })
        assertEquals(List(2) { binding.getString("requestHash") }, integrity.requests)
        assertEquals("the same ciphertext on the retry", posts[0].bodyText, posts[1].bodyText)
    }

    @Test
    fun payriffsRefusalEndsTheCardPaymentWithDeviceCompromised() = runTest {
        val transport = FakeTransport { testScheduler.currentTime }
        transport.on("GET", orderPath, http(200, ok(payload())))
        transport.on("POST", payPath, refused)
        val confirmation = CardConfirmation(
            api = CardApiClient(credentials(), transport, DeviceAttestation({ FakePlayIntegrity() }, supervisorScope())),
            encrypt = { CardCrypto.encrypt(it, testKey, SecureRandom()) },
        )
        val card = testCard()
        val error = try {
            confirmation.run(orderId, card)
            fail("expected DEVICE_COMPROMISED")
            throw AssertionError()
        } catch (e: PayriffError) {
            e
        }
        assertEquals(PayriffErrorCode.DEVICE_COMPROMISED, error.code)
        assertEquals("Card payments are not available on this device.", error.message)
        assertFalse(error.isRetryable || error.isFatal)
        assertEquals(1, transport.requestsTo(payPath).size)
        assertTrue("the card is wiped", card.pan.all { it == '\u0000' })
    }

    // endregion

    // region Google Pay

    private class FakeGooglePay : GooglePayApi {
        override suspend fun isReadyToPay(request: String): Boolean = true

        override fun loadPaymentData(request: String) = Unit
    }

    private class FakeHost : GooglePayPayment.Host {
        val results = mutableListOf<PayriffResult>()

        override fun resumableOrder(orderId: String): GooglePayPayment.Order? = null

        override fun onResumed(orderId: String) = Unit

        override fun onClosed(orderId: String) = Unit

        override fun onFinished(result: PayriffResult) {
            results += result
        }
    }

    private fun paymentData(token: String) = JSONObject()
        .put("apiVersion", 2)
        .put("apiVersionMinor", 0)
        .put("paymentMethodData", JSONObject().put("type", "CARD").put("tokenizationData", JSONObject().put("type", "PAYMENT_GATEWAY").put("token", token)))
        .toString()

    @Test
    fun googlePayAttestsWithTheReadOfTheViewOrButton() = runTest {
        val integrity = FakePlayIntegrity()
        val attestation = sharedAttestation(integrity)
        val transport = FakeTransport { testScheduler.currentTime }.also { Payriff.transportForTests = it }
        transport.on("GET", orderPath, http(200, ok(payload())))
        transport.on("POST", payPath, http(429, ""), http(200, ok("""{"nextAction":"CHECK_STATUS"}""")))
        // The view's (or button's) read of the order, as Payriff.retrieveOrder makes it.
        Payriff.retrieveOrder(orderId, CLIENT_SECRET)
        assertNotNull(attestation.requestFor(credentials().host, orderId))

        val host = FakeHost()
        val sheets = mutableListOf<CardSheetRequest>()
        val payment = GooglePayPayment(
            scope = supervisorScope(),
            api = FakeGooglePay(),
            openThreeDs = { sheets += it },
            host = host,
            credentials = { credentials() },
            clientApi = { CardApiClient(it, transport) },
        )
        payment.start(GooglePayPayment.Order(orderId, CLIENT_SECRET, PayriffLanguage.EN), transaction)
        payment.onSheetOutcome(GooglePayOutcome.Ok(paymentData("WALLET-TOKEN")))
        advanceUntilIdle()

        val posts = transport.requestsTo(payPath)
        assertEquals(2, posts.size)
        assertEquals(listOf("eyJhbGciOi.TOKEN-1", "eyJhbGciOi.TOKEN-2"), posts.map { it.headers["X-Integrity-Token"] })
        assertEquals(List(2) { AttestationBinding.requestHash(challenge, orderId) }, integrity.requests)
        assertEquals("""{"method":"GOOGLE_PAY","encryptedMessage":"WALLET-TOKEN"}""", posts[1].bodyText)
        assertFalse(posts[1].headers.keys.any { it.equals("x-secret-key", ignoreCase = true) })
        assertTrue(CardHandoffs.take(sheets.single().flowId) === NextAction.CheckStatus)
        PaymentGuard.release(sheets.single().flowId)
    }

    @Test
    fun payriffsRefusalEndsTheGooglePayPaymentWithDeviceCompromised() = runTest {
        sharedAttestation(FakePlayIntegrity())
        val transport = FakeTransport { testScheduler.currentTime }.also { Payriff.transportForTests = it }
        transport.on("GET", orderPath, http(200, ok(payload())))
        transport.on("POST", payPath, refused)
        Payriff.retrieveOrder(orderId, CLIENT_SECRET)
        val host = FakeHost()
        val payment = GooglePayPayment(
            scope = supervisorScope(),
            api = FakeGooglePay(),
            openThreeDs = { fail("no 3-D Secure after a refusal") },
            host = host,
            credentials = { credentials() },
            clientApi = { CardApiClient(it, transport) },
        )
        payment.start(GooglePayPayment.Order(orderId, CLIENT_SECRET, PayriffLanguage.EN), transaction)
        payment.onSheetOutcome(GooglePayOutcome.Ok(paymentData("WALLET-TOKEN")))
        advanceUntilIdle()
        val error = (host.results.single() as PayriffResult.Failed).error
        assertEquals(PayriffErrorCode.DEVICE_COMPROMISED, error.code)
        assertEquals(DeviceIntegrityGuard.BLOCK_MESSAGE, error.message)
        assertFalse(Payriff.isPaymentInProgress)
    }

    // endregion

    // region The payment view and the standalone button

    private fun refusal() = PayriffError(
        PayriffErrorCode.DEVICE_COMPROMISED,
        DeviceIntegrityGuard.BLOCK_MESSAGE,
        httpStatus = 403,
        payriffCode = "14030",
    )

    @Test
    fun aRefusalBlocksThePaymentViewLikeTheIntegrityCheckUntilAnotherOrder() = runTest {
        sharedAttestation(FakePlayIntegrity())
        val api = FakeTransport { testScheduler.currentTime }.also { Payriff.transportForTests = it }
        api.on("GET", orderPath, http(200, ok(payload())))
        api.on("GET", "/api/v3/client/orders/o2", http(200, ok(payload().replace("\"$orderId\"", "\"o2\""))))
        val delivered = mutableListOf<PayriffResult>()
        val controller = PaymentViewController(
            scope = this,
            loadOrder = { id, secret -> Payriff.retrieveOrder(id, secret) },
            onStateChanged = {},
            deliver = { delivered += it },
            startGooglePay = { offeredGooglePay(transaction) },
        )
        val state = controller.state
        controller.setOrder(orderId, CLIENT_SECRET)
        controller.appear()
        advanceUntilIdle()
        state.isFormComplete = true
        assertTrue(state.isPayEnabled && state.isGooglePayShown)

        controller.pay { _, _, done -> done(PayriffResult.Failed(refusal())) }
        // CONTRACT §16.16: the message under Pay, Pay disabled, Google Pay hidden, and the result reported once.
        val blockedLine = PaymentViewState().apply { deviceDidBlock(refusal()) }.errorMessage(PayriffLanguage.EN)
        assertEquals("Card payments aren't available on this device for security reasons", blockedLine)
        assertEquals(blockedLine, state.errorMessage(PayriffLanguage.EN))
        assertFalse(state.isPayEnabled)
        assertFalse(state.isGooglePayShown || state.isGooglePayEnabled)
        assertEquals(PayriffErrorCode.DEVICE_COMPROMISED, (delivered.single() as PayriffResult.Failed).error.code)

        // The local check passes when the view appears again: Payriff's refusal stays, and nothing more is reported.
        controller.disappear()
        controller.appear()
        advanceUntilIdle()
        assertFalse(state.isPayEnabled)
        assertEquals(blockedLine, state.errorMessage(PayriffLanguage.EN))
        assertEquals(1, delivered.size)
        assertEquals("the order is not read again", 1, api.requestsTo(orderPath).size)

        // Another order starts afresh.
        controller.setOrder("o2", CLIENT_SECRET)
        advanceUntilIdle()
        state.isFormComplete = true
        assertNull(state.deviceBlock)
        assertTrue(state.isPayEnabled)
    }

    @Test
    fun aLocalDeviceBlockOfAPaymentKeepsTheViewAsIn100() = runTest {
        sharedAttestation(FakePlayIntegrity())
        val api = FakeTransport { testScheduler.currentTime }.also { Payriff.transportForTests = it }
        api.on("GET", orderPath, http(200, ok(payload())))
        val delivered = mutableListOf<PayriffResult>()
        val controller = PaymentViewController(
            scope = this,
            loadOrder = { id, secret -> Payriff.retrieveOrder(id, secret) },
            onStateChanged = {},
            deliver = { delivered += it },
            startGooglePay = { offeredGooglePay(transaction) },
        )
        controller.setOrder(orderId, CLIENT_SECRET)
        controller.appear()
        advanceUntilIdle()
        controller.state.isFormComplete = true
        // The local check right before encryption found a hooking tool: only Payriff's 14030 blocks the view, so the
        // failure is reported and the view stays as in 1.0.0.
        controller.pay { _, _, done -> done(PayriffResult.Failed(PayriffError(PayriffErrorCode.DEVICE_COMPROMISED, DeviceIntegrityGuard.BLOCK_MESSAGE))) }
        assertEquals(PayriffErrorCode.DEVICE_COMPROMISED, (delivered.single() as PayriffResult.Failed).error.code)
        assertNull(controller.state.deviceBlock)
        assertTrue(controller.state.isPayEnabled)
        assertNull(controller.state.errorMessage(PayriffLanguage.EN))
        assertTrue(controller.state.isGooglePayShown && controller.state.isGooglePayEnabled)
    }

    @Test
    fun aRefusalHidesTheStandaloneButtonUntilAnotherOrder() = runTest {
        sharedAttestation(FakePlayIntegrity())
        val api = FakeTransport { testScheduler.currentTime }.also { Payriff.transportForTests = it }
        api.on("GET", orderPath, http(200, ok(payload())))
        api.on("GET", "/api/v3/client/orders/o2", http(200, ok(payload().replace("\"$orderId\"", "\"o2\""))))
        val delivered = mutableListOf<PayriffResult>()
        val controller = GooglePayButtonController(
            scope = this,
            loadOrder = { id, secret -> Payriff.retrieveOrder(id, secret) },
            decide = { transaction },
            onStateChanged = {},
            deliver = { delivered += it },
            // The local check passes whenever the button appears.
            deviceBlock = { null },
        )
        controller.setOrder(orderId, CLIENT_SECRET)
        controller.appear()
        advanceUntilIdle()
        assertTrue(controller.state.isShown)

        controller.pay { _, _, _ -> controller.finishPayment(PayriffResult.Failed(refusal())) }
        assertFalse(controller.state.isShown)
        assertEquals(PayriffErrorCode.DEVICE_COMPROMISED, (delivered.single() as PayriffResult.Failed).error.code)
        assertEquals(1, logs.lines.count { it.endsWith("Google Pay offered: false (the device failed the integrity check)") })
        controller.disappear()
        controller.appear()
        advanceUntilIdle()
        assertFalse("the local check passes, Payriff's refusal stays", controller.state.isShown)
        assertEquals(1, delivered.size)

        // Another order shows the button again. A local block of a payment keeps the 1.0.0 behaviour: the failure is
        // reported, and the button stays, enabled.
        controller.setOrder("o2", CLIENT_SECRET)
        advanceUntilIdle()
        assertTrue(controller.state.isShown && controller.state.isEnabled)
        assertNotEquals(0, api.requestsTo("/api/v3/client/orders/o2").size)
        controller.pay { _, _, _ -> controller.finishPayment(PayriffResult.Failed(PayriffError(PayriffErrorCode.DEVICE_COMPROMISED, DeviceIntegrityGuard.BLOCK_MESSAGE))) }
        assertEquals(2, delivered.size)
        assertTrue(controller.state.isShown && controller.state.isEnabled)
        assertFalse(controller.state.isRefusedByPayriff)
        assertEquals(1, logs.lines.count { it.endsWith("Google Pay offered: false (the device failed the integrity check)") })
    }

    // endregion
}
