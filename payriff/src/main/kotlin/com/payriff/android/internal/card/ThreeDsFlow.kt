package com.payriff.android.internal.card

import com.payriff.android.PayriffError
import com.payriff.android.PayriffErrorCode
import com.payriff.android.PayriffResult
import com.payriff.android.internal.PayriffLog
import com.payriff.android.internal.Urls
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLEncoder

/** Timings of CONTRACT §16.7 and of the 3-D Secure Method step of §19.1 (`card_next_action.json` → `threeDsTiming`). */
internal class CardTimings(
    val methodLoadTimeoutMillis: Long = 10_000L,
    val waitIntervalMillis: Long = 2_000L,
    val waitLimitMillis: Long = 30_000L,
    val statusIntervalMillis: Long = 2_500L,
    val statusTimeoutMillis: Long = 120_000L,
)

/** Effects of [ThreeDsFlow] on the 3DS sheet (CONTRACT §16.8). Called on the main thread. */
internal interface ThreeDsUi {
    /** The native loader over the page; [verifying] adds the "Checking payment…" text. */
    fun showLoader(verifying: Boolean)

    /** The 3DS page is visible. */
    fun showPage()

    /** Loads [url] in the visible WebView with a native form POST of [body] (`application/x-www-form-urlencoded`). */
    fun postChallenge(url: String, body: ByteArray)

    /** Loads [url] in the visible WebView (GET). */
    fun loadRedirect(url: String)

    /**
     * 3DS Method: POSTs [methodBody] to [methodUrl] in hidden WebView 1 and an empty body to [methodUrlServer] in hidden
     * WebView 2, each when set, back to back. The hidden WebViews stay invisible under the native loader. For each one
     * it starts, the UI calls [ThreeDsFlow.onMethodPageLoaded] once its first page has loaded or failed, or at once when
     * it cannot create it.
     */
    fun runMethod(methodUrl: String?, methodBody: ByteArray?, methodUrlServer: String?)
    fun destroyHiddenWebViews()
    fun stopWebViews()
    fun showPageLoadError()
    fun confirmClose(onConfirm: () -> Unit)
    fun dismissCloseConfirmation()
    fun setCloseEnabled(enabled: Boolean)

    /** Delivers [result] and closes the sheet. Called exactly once. */
    fun finishWith(result: PayriffResult)
}

/**
 * Step 4–5 of CONTRACT §16.7 and the 3DS sheet of §16.8, after `/pay` answered: runs the next action, the 3-D Secure
 * Method step of §19.1, the 3DS WebView navigation, status polling and the close path. Main thread only. The card flow
 * never ends as `cancelled(userClosed)`: the card was already submitted.
 */
internal class ThreeDsFlow(
    private val scope: CoroutineScope,
    private val ui: ThreeDsUi,
    private val api: CardApi,
    private val orderId: String,
    apiBase: String,
    private val clock: () -> Long,
    private val timings: CardTimings = CardTimings(),
) {
    private enum class Phase { IDLE, LOADER, PAGE, VERIFYING, DONE }

    /** The policy of the visible WebView. */
    val navigator = ThreeDsNavigator(apiBase)

    private var phase = Phase.IDLE
    private var loopJob: Job? = null
    private var pollJob: Job? = null
    private var checkJob: Job? = null
    private var reload: (() -> Unit)? = null
    private var challengeBody: ByteArray? = null
    private var pageShown = false
    private var errorShown = false

    /** Whether the gateway callback switched the sheet to the verifying loader (CONTRACT §16.8, revision 13). */
    private var callbackLoaderShown = false

    /** The hidden Method WebViews whose first page has not loaded yet, and what completes when none is left. */
    private var methodPagesPending = 0
    private var methodPagesLoaded: CompletableDeferred<Unit>? = null

    var isFinished: Boolean = false
        private set

    /** Runs [action], or resumes with a single status check when it is gone (after process death). */
    fun start(action: NextAction?) {
        if (action == null) {
            PayriffLog.info { "3DS sheet restored for orderId=$orderId: checking the status once." }
            checkOnce { CardResults.notFinal(orderId, it) }
            return
        }
        run(action)
    }

    private fun run(action: NextAction) {
        PayriffLog.info { "3DS next action: $action" }
        when (action) {
            is NextAction.Challenge -> {
                val body = formBody(action.form)
                challengeBody = body
                openPage { ui.postChallenge(action.url, body) }
            }
            is NextAction.Redirect -> openPage { ui.loadRedirect(action.url) }
            is NextAction.Method -> startMethod(action)
            // CONTRACT §19.1: a wait from /pay is handled like a wait from /three-ds.
            NextAction.Wait -> startMethod(null)
            NextAction.CheckStatus -> verify()
            NextAction.Invalid -> checkOnce {
                PayriffError(PayriffErrorCode.UNEXPECTED_RESPONSE, "Payriff answered with a next step the SDK cannot run.").let(PayriffResult::Failed)
            }
        }
    }

    // region WebView events (main WebView only)

    /** The policy verdict for a navigation of the visible WebView; also updates the flow. */
    fun onNavigation(url: String, isMainFrame: Boolean): ThreeDsNav {
        if (phase != Phase.PAGE) return ThreeDsNav.BLOCK
        val nav = navigator.classify(url, isMainFrame)
        when (nav) {
            ThreeDsNav.ALLOW_CALLBACK -> onCallbackObserved()
            ThreeDsNav.FINISH -> {
                PayriffLog.info { "3DS finished at ${Urls.redact(url)}" }
                verify()
            }
            ThreeDsNav.BLOCK -> PayriffLog.debug { "3DS blocked ${Urls.redact(url)}" }
            ThreeDsNav.ALLOW, ThreeDsNav.EXTERNAL -> Unit
        }
        return nav
    }

    /**
     * The main frame requested or loaded the gateway callback (CONTRACT §16.8, revision 13): the sheet switches to the
     * verifying loader at once, and status polling starts. The WebView is not shown again in this step, so the page the
     * callback redirects to (the merchant's return page or Payriff's result page) never appears. As under every verifying
     * loader (§9.1), the close button is disabled and the close requests are ignored. The next main-frame navigation
     * still ends the flow, and polling closes the sheet with its result, `pending` when no status was final.
     */
    fun onCallbackObserved() {
        if (phase != Phase.PAGE) return
        navigator.markCallback()
        if (!callbackLoaderShown) {
            callbackLoaderShown = true
            ui.dismissCloseConfirmation()
            ui.setCloseEnabled(false)
            ui.showLoader(verifying = true)
        }
        startPolling()
    }

    /**
     * A subframe requested the gateway callback (some bank pages post the result from an iframe). It neither arms nor
     * ends the navigation policy (`card_3ds_navigation.json`), but status polling starts, so a final status still
     * closes the sheet.
     */
    fun onSubframeCallbackObserved() {
        if (phase == Phase.PAGE) startPolling()
    }

    /**
     * A hidden 3-D Secure Method WebView has loaded its first page, or failed to (CONTRACT §19.1 step 2). Called once per
     * WebView that [ThreeDsUi.runMethod] started.
     */
    fun onMethodPageLoaded() {
        val loaded = methodPagesLoaded ?: return
        methodPagesPending--
        if (methodPagesPending > 0) return
        methodPagesLoaded = null
        loaded.complete(Unit)
    }

    /**
     * Page content of the visible WebView is showing. After the gateway callback it stays under the loader, also while
     * the callback seen on the network thread has not reached [onCallbackObserved] yet (CONTRACT §16.8, revision 13).
     */
    fun onPageVisible() {
        if (phase != Phase.PAGE || pageShown || errorShown || navigator.callbackSeen) return
        pageShown = true
        ui.showPage()
    }

    /** A main-frame load of the visible WebView failed. */
    fun onMainFrameError() {
        if (phase != Phase.PAGE || errorShown) return
        if (navigator.callbackSeen) {
            // The bank already answered Payriff's callback; the status decides.
            verify()
            return
        }
        errorShown = true
        ui.showPageLoadError()
    }

    /** "Try again" on the page-load error: repeats the original load. */
    fun onRetry() {
        if (phase != Phase.PAGE || !errorShown) return
        errorShown = false
        pageShown = false
        ui.showLoader(verifying = false)
        reload?.invoke()
    }

    /** No WebView could be created, so the bank page cannot be shown. */
    fun onWebViewUnavailable() {
        checkOnce {
            PayriffResult.Failed(
                PayriffError(PayriffErrorCode.PRESENTATION_FAILED, "The 3-D Secure page cannot be shown: Android System WebView is unavailable."),
            )
        }
    }

    // endregion

    /**
     * ✕, swipe-down or back: the confirmation dialog, then a single status check (CONTRACT §16.8). Ignored under a
     * verifying loader (§9.1), also the one after the gateway callback.
     */
    fun onUserClose() {
        if (isFinished || phase == Phase.VERIFYING || callbackLoaderShown) return
        ui.confirmClose {
            if (!isFinished && phase != Phase.VERIFYING && !callbackLoaderShown) {
                PayriffLog.info { "The customer closed the 3DS sheet: checking the status once." }
                checkOnce { CardResults.notFinal(orderId, it) }
            }
        }
    }

    fun dispose() {
        loopJob?.cancel()
        pollJob?.cancel()
        checkJob?.cancel()
        challengeBody?.fill(0)
    }

    private fun openPage(load: () -> Unit) {
        phase = Phase.PAGE
        reload = load
        pageShown = false
        errorShown = false
        callbackLoaderShown = false
        ui.setCloseEnabled(true)
        ui.showLoader(verifying = false)
        load()
    }

    /**
     * The 3-D Secure Method step (CONTRACT §19.1), under the native loader:
     * 1. the hidden WebViews of [method] (the issuer's only with both its URL and its data, the 3DS Server's with its URL);
     * 2. at most 10 s for their first pages to load, because the bank needs the browser data before `/three-ds`;
     * 3. one `GET /three-ds` (60 s, one retry, [CardApi.threeDs]);
     * 4. while it answers `wait`: again every 2 s, for at most 30 s from the first answer;
     * 5. a challenge or a redirect runs in the sheet; anything else, also an error, goes to status polling.
     *
     * A `wait` from `/pay` ([method] `null`) starts at step 4, with `/pay`'s answer as the first one.
     */
    private fun startMethod(method: NextAction.Method?) {
        phase = Phase.LOADER
        ui.setCloseEnabled(true)
        ui.showLoader(verifying = false)
        val pagesLoaded = method?.let(::runMethod)
        loopJob = scope.launch {
            var next: NextAction? = NextAction.Wait
            if (method != null) {
                if (pagesLoaded != null && withTimeoutOrNull(timings.methodLoadTimeoutMillis) { pagesLoaded.await() } == null) {
                    PayriffLog.info { "The 3-D Secure Method pages did not load in ${timings.methodLoadTimeoutMillis / MILLIS_PER_SECOND} s." }
                }
                next = threeDsOrNull()
            }
            val firstAnswer = clock()
            while (next === NextAction.Wait && clock() - firstAnswer + timings.waitIntervalMillis <= timings.waitLimitMillis) {
                delay(timings.waitIntervalMillis)
                next = threeDsOrNull()
            }
            // Step 6: the hidden WebViews live until the step hands over.
            ui.destroyHiddenWebViews()
            methodPagesLoaded = null
            when (val answer = next) {
                is NextAction.Challenge -> run(answer)
                is NextAction.Redirect -> run(answer)
                else -> {
                    PayriffLog.info { "3DS step after the Method: ${answer ?: "no answer"}; polling the status." }
                    verify()
                }
            }
        }
    }

    /**
     * Starts the hidden WebViews of [method] back to back (CONTRACT §19.1 step 1). Returns what completes once each has
     * loaded its first page, or `null` when none was started.
     */
    private fun runMethod(method: NextAction.Method): CompletableDeferred<Unit>? {
        val issuer = method.methodUrl?.takeIf { method.runsIssuer }
        val server = method.methodUrlServer
        val started = listOfNotNull(issuer, server).size
        if (started == 0) return null
        PayriffLog.info { "3DS Method: $method" }
        val loaded = CompletableDeferred<Unit>()
        methodPagesLoaded = loaded
        methodPagesPending = started
        val body = issuer?.let { formBody(listOf(METHOD_DATA to method.methodData.orEmpty())) }
        ui.runMethod(issuer, body, server)
        return loaded
    }

    /** `GET /three-ds`; `null` when it failed after its retry (CONTRACT §19.1 step 5: status polling decides). */
    private suspend fun threeDsOrNull(): NextAction? = try {
        api.threeDs(orderId)
    } catch (e: PayriffError) {
        PayriffLog.warning { "/three-ds failed: ${e.code}" }
        null
    }

    /** Status polling behind the "Checking payment…" loader (CONTRACT §16.7 step 5). */
    private fun verify() {
        if (isFinished || phase == Phase.VERIFYING) return
        phase = Phase.VERIFYING
        loopJob?.cancel()
        ui.dismissCloseConfirmation()
        ui.stopWebViews()
        ui.destroyHiddenWebViews()
        ui.setCloseEnabled(false)
        ui.showLoader(verifying = true)
        startPolling()
    }

    private fun startPolling() {
        if (isFinished || pollJob?.isActive == true) return
        PayriffLog.debug { "Status polling started for orderId=$orderId" }
        pollJob = scope.launch { finish(poll()) }
    }

    /** `GET /status` every 2.5 s with a 120 s timeout; network errors keep polling, other errors end it. */
    private suspend fun poll(): PayriffResult {
        val started = clock()
        var last: CardStatus? = null
        while (true) {
            try {
                val status = api.status(orderId)
                last = status
                CardResults.finalResult(orderId, status)?.let { return it }
            } catch (e: PayriffError) {
                if (e.code != PayriffErrorCode.NETWORK_ERROR) return PayriffResult.Failed(e)
            }
            if (clock() - started + timings.statusIntervalMillis > timings.statusTimeoutMillis) {
                PayriffLog.info { "Status still not final after ${timings.statusTimeoutMillis / MILLIS_PER_SECOND} s." }
                return CardResults.notFinal(orderId, last)
            }
            delay(timings.statusIntervalMillis)
        }
    }

    /** One status check: a final status maps (§8.2), anything else gives [onNotFinal] of the last status seen. */
    private fun checkOnce(onNotFinal: (CardStatus?) -> PayriffResult) {
        if (isFinished) return
        phase = Phase.VERIFYING
        loopJob?.cancel()
        pollJob?.cancel()
        ui.dismissCloseConfirmation()
        ui.stopWebViews()
        ui.destroyHiddenWebViews()
        ui.setCloseEnabled(false)
        ui.showLoader(verifying = true)
        checkJob = scope.launch {
            val status = try {
                api.status(orderId)
            } catch (e: PayriffError) {
                PayriffLog.warning { "Status check failed: ${e.code}" }
                null
            }
            finish(status?.let { CardResults.finalResult(orderId, it) } ?: onNotFinal(status))
        }
    }

    private fun finish(result: PayriffResult) {
        if (isFinished) return
        isFinished = true
        phase = Phase.DONE
        PayriffLog.info { "Card payment finished: ${result.javaClass.simpleName} for orderId=$orderId" }
        loopJob?.cancel()
        challengeBody?.fill(0)
        ui.dismissCloseConfirmation()
        ui.stopWebViews()
        ui.destroyHiddenWebViews()
        ui.finishWith(result)
        pollJob?.cancel()
        checkJob?.cancel()
    }

    private companion object {
        const val METHOD_DATA = "threeDSMethodData"
        const val MILLIS_PER_SECOND = 1_000L

        /** `application/x-www-form-urlencoded` bytes of [pairs], as a browser form submits them. */
        fun formBody(pairs: List<Pair<String, String>>): ByteArray =
            pairs.joinToString("&") { (key, value) -> encode(key) + "=" + encode(value) }.toByteArray(Charsets.US_ASCII)

        fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")
    }
}
