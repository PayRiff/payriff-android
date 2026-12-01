package com.payriff.android.card

import com.payriff.android.PayriffCancelReason
import com.payriff.android.PayriffErrorCode
import com.payriff.android.PayriffPaymentStatus
import com.payriff.android.PayriffPendingReason
import com.payriff.android.PayriffResult
import com.payriff.android.internal.card.CardApiClient
import com.payriff.android.internal.card.NextAction
import com.payriff.android.internal.card.ThreeDsFlow
import com.payriff.android.internal.card.ThreeDsNav
import com.payriff.android.testing.LogCapture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.math.BigDecimal

/** The 3DS sheet's state machine (CONTRACT §16.7 step 4–5, §16.8, §19.1) with a fake transport and virtual time. */
@OptIn(ExperimentalCoroutinesApi::class)
class ThreeDsFlowTest {

    @get:Rule
    val logs = LogCapture()

    private val scopes = mutableListOf<CoroutineScope>()
    private val statusPath = "/api/v3/client/orders/o1/status"
    private val threeDsPath = "/api/v3/client/orders/o1/three-ds"
    private val callback = "https://api.payriff.com/api/v3/gateway/kapital/callback/ORD-1"

    @After
    fun cancelScopes() = scopes.forEach { it.cancel() }

    private class Harness(val flow: ThreeDsFlow, val ui: FakeThreeDsUi, val transport: FakeTransport)

    private fun TestScope.harness(): Harness {
        val transport = FakeTransport { testScheduler.currentTime }
        val ui = FakeThreeDsUi()
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()).also { scopes += it }
        val flow = ThreeDsFlow(scope, ui, CardApiClient(credentials(), transport), "o1", HOST, { testScheduler.currentTime })
        return Harness(flow, ui, transport)
    }

    private fun challenge() = NextAction.Challenge("https://acs.bank.example/challenge", listOf("creq" to "a b+c", "threeDSSessionData" to ""))

    @Test
    fun challengeCallbackThenNextPageEndsWithTheStatus() = runTest {
        val h = harness()
        h.transport.on("GET", statusPath, http(200, ok(statusPayload("PENDING"))), http(200, ok(statusPayload("APPROVED"))))
        h.flow.start(challenge())
        assertEquals(listOf("https://acs.bank.example/challenge" to "creq=a+b%2Bc&threeDSSessionData="), h.ui.challenges)
        assertEquals("loader", h.ui.events.first())
        h.flow.onPageVisible()
        assertEquals(ThreeDsNav.ALLOW, h.flow.onNavigation("https://acs.bank.example/otp", isMainFrame = true))
        assertTrue(h.transport.requests.isEmpty())
        assertEquals(ThreeDsNav.ALLOW_CALLBACK, h.flow.onNavigation(callback, isMainFrame = true))
        // CONTRACT §16.8, revision 13: the callback switches the sheet to the verifying loader at once, with ✕ disabled,
        // and status polling starts in parallel.
        assertEquals("verifying", h.ui.events.last())
        assertFalse(h.ui.closeButtonEnabled)
        runCurrent()
        assertEquals(1, h.transport.requestsTo(statusPath).size)
        assertEquals(ThreeDsNav.FINISH, h.flow.onNavigation("https://merchant.example/return?status=success", isMainFrame = true))
        assertTrue("stop" in h.ui.events && "verifying" in h.ui.events)
        assertFalse(h.ui.closeButtonEnabled)
        advanceUntilIdle()
        val result = h.ui.result as PayriffResult.Success
        assertEquals(1, h.ui.finishCount)
        assertEquals(PayriffPaymentStatus.APPROVED, result.payment.status)
        assertEquals(0, BigDecimal("10.5").compareTo(result.payment.amount))
        assertEquals("AZN", result.payment.currency)
        assertNull(result.payment.transactionId)
        assertEquals(listOf(0L, 2_500L), h.transport.requestsTo(statusPath).map { it.time })
        // Anything after the end is blocked.
        assertEquals(ThreeDsNav.BLOCK, h.flow.onNavigation("https://merchant.example/again", isMainFrame = true))
    }

    @Test
    fun aFinalStatusClosesTheSheetWithoutAnotherNavigation() = runTest {
        val h = harness()
        h.transport.on("GET", statusPath, http(200, ok(statusPayload("DECLINED"))))
        h.flow.start(NextAction.Redirect("https://bank.example/frictionless"))
        assertEquals(listOf("https://bank.example/frictionless"), h.ui.redirects)
        h.flow.onCallbackObserved()
        assertEquals("verifying", h.ui.events.last())
        // The page the callback leads to stays under the loader until a final poll closes the sheet.
        h.flow.onPageVisible()
        advanceUntilIdle()
        assertTrue(h.ui.result is PayriffResult.Declined)
        assertEquals(1, h.ui.finishCount)
        assertFalse("page" in h.ui.events)
    }

    @Test
    fun aCallbackRequestSwitchesToTheLoaderAndStartsPolling() = runTest {
        // CONTRACT §16.8, revision 13: the bank POSTs cres to the callback, which Android sees only in
        // shouldInterceptRequest; it posts onCallbackObserved to the main thread.
        val h = harness()
        h.transport.on("GET", statusPath, http(200, ok(statusPayload("PENDING"))))
        h.flow.start(challenge())
        h.flow.onPageVisible()
        assertEquals("page", h.ui.events.last())
        h.flow.onCallbackObserved()
        assertEquals("verifying", h.ui.events.last())
        runCurrent()
        assertEquals("polling starts", listOf(0L), h.transport.requestsTo(statusPath).map { it.time })
        // Seen again (shouldOverrideUrlLoading or onPageStarted): still one loader and one polling loop.
        assertEquals(ThreeDsNav.ALLOW_CALLBACK, h.flow.onNavigation(callback, isMainFrame = true))
        runCurrent()
        assertEquals(1, h.ui.events.count { it == "verifying" })
        assertEquals(1, h.transport.requestsTo(statusPath).size)
        assertNull(h.ui.result)
    }

    @Test
    fun closeIsDisabledUnderTheCallbackLoaderAndAPollTimeoutClosesWithPending() = runTest {
        val h = harness()
        h.transport.on("GET", statusPath, http(200, ok(statusPayload("PENDING"))))
        h.flow.start(challenge())
        h.flow.onPageVisible()
        assertTrue(h.ui.closeButtonEnabled)
        // A close confirmation that is open when the callback comes is dismissed.
        h.flow.onUserClose()
        assertEquals("confirmClose", h.ui.events.last())
        h.flow.onCallbackObserved()
        assertNull(h.ui.pendingConfirmation)
        assertFalse(h.ui.closeButtonEnabled)
        // ✕, swipe-down and back are ignored under this loader (CONTRACT §9.1).
        h.flow.onUserClose()
        assertEquals(1, h.ui.events.count { it == "confirmClose" })
        // No final status: polling ends after 120 s and closes the sheet with pending, so it never gets stuck.
        advanceUntilIdle()
        val result = h.ui.result as PayriffResult.Pending
        assertEquals(PayriffPendingReason.NOT_FINAL, result.reason)
        assertEquals(PayriffPaymentStatus.PENDING, result.payment.status)
        assertEquals(1, h.ui.finishCount)
        assertEquals((0..48).map { it * 2_500L }, h.transport.requestsTo(statusPath).map { it.time })
    }

    @Test
    fun thePageTheCallbackRedirectsToIsNeverShownAndItsStartFinishes() = runTest {
        val h = harness()
        h.transport.on("GET", statusPath, http(200, ok(statusPayload("PENDING"))), http(200, ok(statusPayload("APPROVED"))))
        h.flow.start(NextAction.Redirect("https://bank.example/frictionless"))
        // The network thread marked the callback, and its onCallbackObserved has not run yet: nothing is shown.
        h.flow.navigator.markCallback()
        h.flow.onPageVisible()
        assertFalse("page" in h.ui.events)
        h.flow.onCallbackObserved()
        assertEquals("verifying", h.ui.events.last())
        // The merchant's return page commits under the loader; its start still ends the flow.
        h.flow.onPageVisible()
        assertEquals(ThreeDsNav.FINISH, h.flow.onNavigation("https://merchant.example/return?orderId=o1", isMainFrame = true))
        assertTrue("stop" in h.ui.events)
        assertFalse(h.ui.closeButtonEnabled)
        advanceUntilIdle()
        assertTrue(h.ui.result is PayriffResult.Success)
        assertEquals(1, h.ui.finishCount)
        assertFalse("the page is never shown after the callback", "page" in h.ui.events)
    }

    @Test
    fun statusPollingTimesOutAsPendingNotFinal() = runTest {
        val h = harness()
        h.transport.on("GET", statusPath, http(200, ok(statusPayload("PENDING"))))
        h.flow.start(NextAction.CheckStatus)
        advanceUntilIdle()
        val result = h.ui.result as PayriffResult.Pending
        assertEquals(PayriffPendingReason.NOT_FINAL, result.reason)
        assertEquals(PayriffPaymentStatus.PENDING, result.payment.status)
        val times = h.transport.requestsTo(statusPath).map { it.time }
        assertEquals((0..48).map { it * 2_500L }, times)
    }

    @Test
    fun pollingContinuesOnNetworkErrorsAndStopsOnOtherErrors() = runTest {
        val h = harness()
        h.transport.on("GET", statusPath, FakeTransport.Reply.NoResponse(), http(404, """{"code":"01000","message":"Order not found"}"""))
        h.flow.start(NextAction.CheckStatus)
        advanceUntilIdle()
        val error = (h.ui.result as PayriffResult.Failed).error
        assertEquals(PayriffErrorCode.SESSION_EXPIRED, error.code)
        assertTrue(error.isFatal)
        assertEquals(2, h.transport.requestsTo(statusPath).size)
    }

    @Test
    fun theMethodPagesLoadThenThreeDsIsAskedUntilAChallenge() = runTest {
        // CONTRACT §19.1: both hidden WebViews start; /three-ds waits for their first pages; a wait is asked again 2 s later
        // and a network error is retried once, 1 s later.
        val h = harness()
        h.transport.on(
            "GET",
            threeDsPath,
            http(200, ok("""{"nextAction":"WAIT"}""")),
            FakeTransport.Reply.NoResponse(),
            http(200, ok("""{"nextAction":"THREE_DS","accessUrl":"https://acs.bank.example/c","clientRequest":[{"key":"creq","value":"x"}]}""")),
        )
        h.flow.start(NextAction.Method("https://acs.bank.example/method", "eyJ0aHJlZURTU2VydmVyVHJhbnNJRCI6IjEifQ", "https://api.payriff.com/api/v3/gateway/atb/method"))
        assertEquals(
            listOf(Triple("https://acs.bank.example/method", "threeDSMethodData=eyJ0aHJlZURTU2VydmVyVHJhbnNJRCI6IjEifQ", "https://api.payriff.com/api/v3/gateway/atb/method")),
            h.ui.methods,
        )
        assertTrue(h.ui.closeButtonEnabled)
        advanceTimeBy(3_000)
        assertTrue("nothing is asked while the pages load", h.transport.requestsTo(threeDsPath).isEmpty())
        h.flow.onMethodPageLoaded()
        runCurrent()
        assertTrue("one page is still loading", h.transport.requestsTo(threeDsPath).isEmpty())
        h.flow.onMethodPageLoaded()
        advanceUntilIdle()
        assertEquals(listOf(3_000L, 5_000L, 6_000L), h.transport.requestsTo(threeDsPath).map { it.time })
        assertEquals(listOf("https://acs.bank.example/c" to "creq=x"), h.ui.challenges)
        val destroyed = h.ui.events.indexOf("destroyHidden")
        assertTrue(destroyed in 0 until h.ui.events.indexOf("challenge"))
        assertNull(h.ui.result)
    }

    @Test
    fun aWaitFromPayIsAskedEveryTwoSecondsForThirtySecondsThenTheStatusIsPolled() = runTest {
        // CONTRACT §19.1: a wait from /pay is handled like a wait from /three-ds.
        val h = harness()
        h.transport.on("GET", threeDsPath, http(200, ok("""{"nextAction":"WAIT"}""")))
        h.transport.on("GET", statusPath, http(200, ok(statusPayload("APPROVED"))))
        h.flow.start(NextAction.Wait)
        assertTrue(h.ui.methods.isEmpty())
        advanceUntilIdle()
        assertEquals((1..15).map { it * 2_000L }, h.transport.requestsTo(threeDsPath).map { it.time })
        assertEquals(listOf(30_000L), h.transport.requestsTo(statusPath).map { it.time })
        assertTrue(h.ui.result is PayriffResult.Success)
    }

    @Test
    fun aMethodStepAfterTheMethodGoesToStatusPolling() = runTest {
        val h = harness()
        h.transport.on(
            "GET",
            threeDsPath,
            http(200, ok("""{"nextAction":"THREE_DS","clientRequest":[{"key":"threeDSMethodUrlServer","value":"https://api.payriff.com/api/v3/gateway/atb/method2"}]}""")),
        )
        h.transport.on("GET", statusPath, http(200, ok(statusPayload("APPROVED"))))
        h.flow.start(NextAction.Method(null, null, null))
        advanceUntilIdle()
        // CONTRACT §19.1: nothing to start, so /three-ds is asked at once; a second Method step is not run.
        assertTrue(h.ui.methods.isEmpty())
        assertEquals(listOf(0L), h.transport.requestsTo(threeDsPath).map { it.time })
        assertEquals(listOf(0L), h.transport.requestsTo(statusPath).map { it.time })
        assertTrue(h.ui.result is PayriffResult.Success)
    }

    @Test
    fun anInvalidStepEndsWithOneStatusCheck() = runTest {
        for ((status, expected) in listOf("PENDING" to "failed", "APPROVED" to "success")) {
            val h = harness()
            h.transport.on("GET", statusPath, http(200, ok(statusPayload(status))))
            h.flow.start(NextAction.Invalid)
            advanceUntilIdle()
            assertEquals(1, h.transport.requests.size)
            when (expected) {
                "failed" -> assertEquals(PayriffErrorCode.UNEXPECTED_RESPONSE, (h.ui.result as PayriffResult.Failed).error.code)
                else -> assertTrue(h.ui.result is PayriffResult.Success)
            }
        }
    }

    @Test
    fun closingChecksOnceAndIsNeverUserClosed() = runTest {
        for ((status, check) in listOf<Pair<String, (PayriffResult?) -> Boolean>>(
            "CREATED" to { it is PayriffResult.Pending && it.reason == PayriffPendingReason.NOT_FINAL },
            "PENDING" to { it is PayriffResult.Pending && it.reason == PayriffPendingReason.NOT_FINAL },
            "CANCELED" to { it is PayriffResult.Cancelled && it.reason == PayriffCancelReason.CANCELED },
            "APPROVED" to { it is PayriffResult.Success },
        )) {
            val h = harness()
            h.transport.on("GET", statusPath, http(200, ok(statusPayload(status))))
            h.flow.start(challenge())
            h.flow.onPageVisible()
            h.flow.onUserClose()
            assertEquals("confirmClose", h.ui.events.last())
            assertTrue(h.transport.requests.isEmpty())
            h.ui.confirm()
            assertFalse(h.ui.closeButtonEnabled)
            advanceUntilIdle()
            assertTrue("$status -> ${h.ui.result}", check(h.ui.result))
            assertEquals(1, h.transport.requestsTo(statusPath).size)
        }
    }

    @Test
    fun aFailedCheckOnCloseIsPendingNotFinal() = runTest {
        val h = harness()
        h.transport.on("GET", statusPath, FakeTransport.Reply.NoResponse())
        h.flow.start(NextAction.Wait)
        h.transport.on("GET", threeDsPath, http(200, ok("""{"nextAction":"WAIT"}""")))
        h.flow.onUserClose()
        h.ui.confirm()
        advanceUntilIdle()
        val result = h.ui.result as PayriffResult.Pending
        assertEquals(PayriffPendingReason.NOT_FINAL, result.reason)
        assertEquals(PayriffPaymentStatus.UNKNOWN, result.payment.status)
        assertTrue(h.transport.requestsTo(threeDsPath).isEmpty())
    }

    @Test
    fun closeIsIgnoredWhileVerifying() = runTest {
        val h = harness()
        h.transport.on("GET", statusPath, http(200, ok(statusPayload("PENDING"))), http(200, ok(statusPayload("APPROVED"))))
        h.flow.start(NextAction.CheckStatus)
        h.flow.onUserClose()
        assertFalse("confirmClose" in h.ui.events)
        advanceUntilIdle()
        assertTrue(h.ui.result is PayriffResult.Success)
    }

    @Test
    fun restoringChecksTheStatusOnce() = runTest {
        val h = harness()
        h.transport.on("GET", statusPath, http(200, ok(statusPayload("PENDING"))))
        h.flow.start(null)
        advanceUntilIdle()
        assertEquals(PayriffPendingReason.NOT_FINAL, (h.ui.result as PayriffResult.Pending).reason)
        assertEquals(1, h.transport.requests.size)
    }

    @Test
    fun aPageLoadErrorOffersTryAgainUntilTheCallback() = runTest {
        val h = harness()
        h.transport.on("GET", statusPath, http(200, ok(statusPayload("APPROVED"))))
        h.flow.start(challenge())
        h.flow.onMainFrameError()
        assertEquals("pageLoadError", h.ui.events.last())
        // The error page itself finishing must not hide the error.
        h.flow.onPageVisible()
        assertFalse("page" in h.ui.events)
        h.flow.onRetry()
        assertEquals(2, h.ui.challenges.size)
        assertEquals(h.ui.challenges[0], h.ui.challenges[1])
        h.flow.onNavigation(callback, isMainFrame = true)
        h.flow.onMainFrameError()
        advanceUntilIdle()
        assertTrue(h.ui.result is PayriffResult.Success)
        assertEquals(1, h.ui.finishCount)
    }

    @Test
    fun aThreeDsServerErrorIsRetriedOnceThenTheStatusDecides() = runTest {
        val h = harness()
        h.transport.on("GET", threeDsPath, http(500, """{"code":"15000","message":"Internal error"}"""))
        h.transport.on("GET", statusPath, http(200, ok(statusPayload("APPROVED"))))
        h.flow.start(NextAction.Wait)
        advanceUntilIdle()
        // CONTRACT §19.1: an HTTP 5xx gets one retry, 1 s later; an error after it goes to status polling.
        assertEquals(listOf(2_000L, 3_000L), h.transport.requestsTo(threeDsPath).map { it.time })
        assertEquals(listOf(3_000L), h.transport.requestsTo(statusPath).map { it.time })
        assertTrue(h.ui.result is PayriffResult.Success)
    }

    @Test
    fun aMissingWebViewChecksTheStatus() = runTest {
        val h = harness()
        h.transport.on("GET", statusPath, http(200, ok(statusPayload("PENDING"))))
        h.flow.start(challenge())
        h.flow.onWebViewUnavailable()
        advanceTimeBy(1)
        advanceUntilIdle()
        assertEquals(PayriffErrorCode.PRESENTATION_FAILED, (h.ui.result as PayriffResult.Failed).error.code)
    }

    @Test
    fun aCallbackInASubframeStartsPollingWithoutArmingTheFlow() = runTest {
        val h = harness()
        h.transport.on("GET", statusPath, http(200, ok(statusPayload("PENDING"))), http(200, ok(statusPayload("APPROVED"))))
        h.flow.start(challenge())
        h.flow.onSubframeCallbackObserved()
        // Polling only: no loader, and the page still shows.
        assertFalse("verifying" in h.ui.events)
        h.flow.onPageVisible()
        assertEquals("page", h.ui.events.last())
        assertEquals(ThreeDsNav.ALLOW, h.flow.onNavigation("https://acs.bank.example/next", isMainFrame = true))
        advanceUntilIdle()
        assertTrue(h.ui.result is PayriffResult.Success)
    }
}
