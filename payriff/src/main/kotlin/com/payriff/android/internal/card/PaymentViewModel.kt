package com.payriff.android.internal.card

import com.payriff.android.Payriff
import com.payriff.android.PayriffClientOrder
import com.payriff.android.PayriffError
import com.payriff.android.PayriffErrorCode
import com.payriff.android.PayriffLanguage
import com.payriff.android.PayriffPaymentMethod
import com.payriff.android.PayriffPaymentViewStyle
import com.payriff.android.PayriffResult
import com.payriff.android.internal.attestation.AttestationPayErrors
import com.payriff.android.internal.wallet.GooglePayAvailability
import com.payriff.android.internal.wallet.GooglePayTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch

/**
 * The state of [com.payriff.android.PayriffPaymentView] and the rules that turn it into what the view shows (CONTRACT
 * §16.14, §17.9, §20.3): the Pay button's title, whether it is enabled or busy, the error line under it, and whether
 * the Google Pay button shows and can be tapped. Pure Kotlin, so the JVM unit tests check the rules.
 */
internal class PaymentViewState {

    /** The order, as `Payriff.retrieveOrder` described it when the view appeared. */
    sealed class Order {
        /** Not loaded yet, or loading. */
        object Loading : Order() {
            override fun toString(): String = "Loading"
        }

        /** The order can be paid by card. */
        class Payable(val order: PayriffClientOrder) : Order()

        /** The order exists, but its status or payment methods do not allow a card payment. */
        class NotPayable(val order: PayriffClientOrder) : Order()

        /** `retrieveOrder` failed. */
        class Failed(val error: PayriffError) : Order()
    }

    var order: Order = Order.Loading
        private set

    /** Whether every field of the card form is valid. */
    var isFormComplete: Boolean = false

    /** Whether the card form is locked by a running payment. */
    var isFormProcessing: Boolean = false

    /** Whether a payment of the view runs, from Pay until its result. */
    var isPaying: Boolean = false
        private set

    /** A payment reached a status: the view does not pay the order again. */
    var isFinished: Boolean = false
        private set

    /** The error of a payment that ended the order (a fatal error, or `ORDER_NOT_PAYABLE`); the error line shows it. */
    var endedBy: PayriffError? = null
        private set

    /**
     * Set when the device failed the integrity check when the view appeared (CONTRACT §16.16), or Payriff refused the
     * device's attestation at `/pay` (CONTRACT §21.6): the error line shows it, Pay stays off and Google Pay is hidden.
     */
    var deviceBlock: PayriffError? = null
        private set

    /** Whether a fatal error was already reported through the result listener; it is reported once. */
    private var fatalReported = false

    /** Whether the device block was already reported through the result listener; it is reported once per order. */
    private var deviceBlockReported = false

    /**
     * Whether Payriff refused this device for the order (403 `14030`, CONTRACT §21.6). Unlike a local check, a later
     * local check that passes cannot lift it; another order does.
     */
    private var refusedByPayriff = false

    /**
     * The order's Google Pay values (CONTRACT §17.3) once it is applied and can take Google Pay; `null` before, when it
     * cannot, and when the device cannot pay or did not answer in time.
     */
    var googlePayOffer: GooglePayTransaction? = null
        private set

    /**
     * Whether the device check said that the device can pay, in time for this order (CONTRACT §20.3): before the order,
     * or at most a second after it arrived.
     */
    var isGooglePayReady: Boolean = false
        private set

    /** Whether Google Pay was decided for the applied order: offered, or not (the order, the device, or no answer in time). */
    var isGooglePayDecided: Boolean = false
        private set

    /** The order once loaded, payable or not. */
    val loadedOrder: PayriffClientOrder?
        get() = when (val current = order) {
            is Order.Payable -> current.order
            is Order.NotPayable -> current.order
            else -> null
        }

    /**
     * The Pay button's title in [language]: "Pay 1.02 AZN" once the order is loaded, "Pay" before. The style's [label]
     * replaces the word "Pay" when it is set.
     */
    fun payTitle(language: PayriffLanguage, label: String? = null): String = PaymentViewPlan.payTitle(language, loadedOrder, label)

    /** The Pay button's title for [style] with [texts] (CONTRACT §18.1): [PaymentViewPlan.payTitle]. */
    fun payTitle(texts: ResolvedStrings, style: PayriffPaymentViewStyle): String = PaymentViewPlan.payTitle(texts, loadedOrder, style)

    /**
     * Whether the Google Pay button shows (CONTRACT §20.3): the device can pay and was not blocked, and the order is
     * still loading or can take Google Pay. While the order loads the button is disabled.
     */
    val isGooglePayShown: Boolean
        get() = deviceBlock == null && isGooglePayReady && (order === Order.Loading || googlePayOffer != null)

    /**
     * Whether the Google Pay button can be tapped: it shows, the order is applied and can take Google Pay, it is not paid
     * from this view yet and no payment runs, card or wallet. Otherwise it is dimmed to 50% (CONTRACT §17.9, §20.3).
     */
    val isGooglePayEnabled: Boolean
        get() = isGooglePayShown && googlePayOffer != null && !isFinished && endedBy == null && !isPaying && !isFormProcessing

    /**
     * Whether the device still has to answer for the applied order, which can take Google Pay: its check was stopped
     * when the view left its window (CONTRACT §20.3).
     */
    val needsGooglePayDecision: Boolean
        get() = googlePayOffer != null && !isGooglePayDecided

    /**
     * Whether Pay can be tapped: the order is payable and not paid from this view yet, every field is valid and no
     * payment runs. Otherwise the button is dimmed to 50%.
     */
    val isPayEnabled: Boolean
        get() = deviceBlock == null && order is Order.Payable && !isFinished && endedBy == null && isFormComplete && !isPaying && !isFormProcessing

    /** Whether a spinner replaces the Pay button's title. */
    val isBusy: Boolean
        get() = isPaying || isFormProcessing

    /**
     * The error line under the button in [language]: why a payment ended the order, `retrieveOrder`'s error message,
     * or "This order cannot be paid by card" (`view.notPayable`); `null` while the order loads or can be paid.
     */
    fun errorMessage(language: PayriffLanguage): String? = errorMessage(ResolvedStrings(language))

    /**
     * The error line with the app's texts ([texts], CONTRACT §18.6): [com.payriff.android.PayriffStrings.errorMessages]
     * for the error's code in place of its developer-facing message; for the lines that have a text of their own
     * (`notPayable`, `deviceNotSupported`), that text first, then the code's entry (`ORDER_NOT_PAYABLE`,
     * `DEVICE_COMPROMISED`).
     */
    fun errorMessage(texts: ResolvedStrings): String? {
        // The device block takes precedence: it is shown while the order never loads (CONTRACT §16.16).
        if (deviceBlock != null) return texts.errorLine(StringField.DEVICE_NOT_SUPPORTED, PayriffErrorCode.DEVICE_COMPROMISED)
        endedBy?.let { return messageOf(it, texts) }
        return when (val current = order) {
            is Order.NotPayable -> texts.errorLine(StringField.NOT_PAYABLE, PayriffErrorCode.ORDER_NOT_PAYABLE)
            is Order.Failed -> messageOf(current.error, texts)
            else -> null
        }
    }

    /**
     * Whether the order should be loaded when the view appears: it was never loaded, or loading failed with an error
     * that is not fatal, such as `NETWORK_ERROR`.
     */
    val needsOrder: Boolean
        get() = when (val current = order) {
            Order.Loading -> true
            is Order.Failed -> !current.error.isFatal
            else -> false
        }

    /** Another order was set: everything about the previous one is forgotten. */
    fun newOrder() {
        order = Order.Loading
        isFinished = false
        endedBy = null
        fatalReported = false
        deviceBlock = null
        deviceBlockReported = false
        refusedByPayriff = false
        googlePayOffer = null
        isGooglePayReady = false
        isGooglePayDecided = false
    }

    /** The device check said that the device can pay before the order arrived (CONTRACT §20.3): the button shows, disabled. */
    fun googlePayDeviceIsReady() {
        isGooglePayReady = true
    }

    /**
     * Google Pay was decided for the applied order (CONTRACT §17.3, §20.3): [offer] when the device can pay in time, else
     * `null`.
     */
    fun googlePayDidDecide(offer: GooglePayTransaction?) {
        googlePayOffer = offer
        isGooglePayReady = offer != null
        isGooglePayDecided = true
    }

    /**
     * The device failed the integrity check (CONTRACT §16.16). Returns the failure to report through the result
     * listener, only the first time per order; afterwards the view only keeps showing the message.
     */
    fun deviceDidBlock(error: PayriffError): PayriffResult? {
        deviceBlock = error
        if (deviceBlockReported) return null
        deviceBlockReported = true
        return PayriffResult.Failed(error)
    }

    /** The device passed the integrity check: clears a block left from a previous check, but not Payriff's refusal. */
    fun deviceDidPass() {
        if (!refusedByPayriff) deviceBlock = null
    }

    /** A load starts: its order and its Google Pay are not known yet. */
    fun orderLoading() {
        order = Order.Loading
        googlePayOffer = null
        isGooglePayReady = false
        isGooglePayDecided = false
    }

    /**
     * The order arrived and is applied at once (CONTRACT §20.3). [googlePayOffer] holds its Google Pay values when it can
     * take Google Pay, and the device's answer decides next; `null` means that Google Pay is not offered.
     */
    fun orderDidLoad(loaded: PayriffClientOrder, googlePayOffer: GooglePayTransaction? = null) {
        order = if (loaded.isPayableByCard) Order.Payable(loaded) else Order.NotPayable(loaded)
        this.googlePayOffer = googlePayOffer
        isGooglePayDecided = googlePayOffer == null
    }

    /** Takes a failed load. Returns the result to report: a fatal error (CONTRACT §16.9), only the first time. */
    fun orderDidFail(error: PayriffError): PayriffResult? {
        order = Order.Failed(error)
        if (!error.isFatal || fatalReported) return null
        fatalReported = true
        return PayriffResult.Failed(error)
    }

    fun paymentDidStart() {
        isPaying = true
    }

    /**
     * Takes a payment's result. A result with a status ends the payments of this view; a fatal error or
     * `ORDER_NOT_PAYABLE` also ends the order and shows why. Payriff's refusal of the device's attestation (403 `14030`,
     * CONTRACT §21.6) blocks the view for the order as the integrity check does when the view appears (CONTRACT §16.16);
     * the result was its one report. Any other failure (for example `PAYMENT_FAILED`, or `DEVICE_COMPROMISED` from the
     * local check) lets the customer try again.
     */
    fun paymentDidFinish(result: PayriffResult) {
        isPaying = false
        if (result !is PayriffResult.Failed) isFinished = true
        val error = result.error ?: return
        if (error.isFatal || error.code == PayriffErrorCode.ORDER_NOT_PAYABLE) endedBy = error
        if (error.isFatal) fatalReported = true
        if (AttestationPayErrors.isPayriffVerdict(error)) {
            deviceBlock = error
            deviceBlockReported = true
            refusedByPayriff = true
        }
    }

    /**
     * The payment stopped without a result: before the 3-D Secure sheet (the view left its window), or the customer closed
     * the Google Pay sheet (CONTRACT §17.8).
     */
    fun paymentAbandoned() {
        isPaying = false
    }

    private fun messageOf(error: PayriffError, texts: ResolvedStrings): String =
        texts.errorMessage(error.code) ?: error.message.trim().ifEmpty { texts.view(CardStrings.VIEW_NOT_PAYABLE) }
}

/**
 * Google Pay for one load of [com.payriff.android.PayriffPaymentView]'s order (CONTRACT §17.3, §20.3). It is created when
 * the load starts, so the device check runs alongside the order read:
 * [com.payriff.android.internal.wallet.GooglePayViewDecision], or a fake in the JVM unit tests.
 */
internal interface PaymentViewGooglePay {

    /** Returns once the device check says that the device can pay; while it has not answered, or when it says no, never. */
    suspend fun awaitDevice()

    /**
     * CONTRACT §17.3 for the [order] that has just arrived, up to the device: its Google Pay values when only the device
     * is left to decide, else `null`, with the availability line.
     */
    fun offer(order: PayriffClientOrder): GooglePayTransaction?

    /**
     * The device's answer for the order's [offer] (CONTRACT §17.3 point 4), awaited for at most
     * [com.payriff.android.internal.wallet.GooglePayAvailability.WAIT_MS] (CONTRACT §20.3): [offer] when the device can
     * pay, else `null`, with the availability line.
     */
    suspend fun decide(offer: GooglePayTransaction): GooglePayTransaction?
}

/**
 * What [com.payriff.android.PayriffPaymentView] does (CONTRACT §16.14, §17.9, §20.3), apart from drawing: it loads the
 * order when the view appears and decides Google Pay for it, runs Pay and Google Pay, and reports every payment result,
 * and a fatal load error once, to [deliver]. Pure Kotlin with coroutines; the view passes the main-thread scope,
 * `Payriff.retrieveOrder`, Google Pay and the launchers, the JVM unit tests a test scope and fakes. Main thread only.
 *
 * Google Pay does not wait for the order (CONTRACT §20.3): its device check starts with the load, and a yes before the
 * order shows the button, disabled. The order is applied as soon as it arrives; it enables the button when it can take
 * Google Pay, and hides it when it cannot or did not load. A yes up to a second after the order still shows the button;
 * a later answer is ignored.
 *
 * @param onStateChanged Called after every change of [state], before [deliver].
 * @param startGooglePay CONTRACT §17.3 and §20.3: Google Pay for a load that starts now, created with the load's scope
 *   so that its device check runs alongside the order read; `null` without Google Pay. What it starts in the scope is
 *   cancelled when the load ends.
 * @param onPaymentStarted CONTRACT §18.5: once per attempt, when Pay or the Google Pay button starts a payment, before
 *   anything is sent or the Google Pay sheet opens.
 * @param onOrderLoaded CONTRACT §18.5: after every successful load of the order, payable by card or not, when the order
 *   is applied.
 * @param onLoadFailed CONTRACT §18.5: when the view gets no order: every failed load, and a device block once per
 *   order (the order is not loaded then). Called before a fatal error goes to [deliver].
 */
internal class PaymentViewController(
    private val scope: CoroutineScope,
    private val loadOrder: suspend (orderId: String, clientSecret: String) -> PayriffClientOrder,
    private val onStateChanged: () -> Unit,
    private val deliver: (PayriffResult) -> Unit,
    private val deviceBlock: () -> PayriffError? = { null },
    private val startGooglePay: (CoroutineScope) -> PaymentViewGooglePay? = { null },
    private val onPaymentStarted: (PayriffPaymentMethod) -> Unit = {},
    private val onOrderLoaded: (PayriffClientOrder) -> Unit = {},
    private val onLoadFailed: (PayriffError) -> Unit = {},
) {
    val state = PaymentViewState()

    /** The order id of [setOrder]. */
    var orderId: String? = null
        private set

    /** The order's `clientSecret` of [setOrder]. */
    var clientSecret: String? = null
        private set
    private var onScreen = false
    private var loadJob: Job? = null

    /** Bumped for every load and every cancel, so a late answer of an older load is dropped. */
    private var loadGeneration = 0

    /** Sets the order to pay. Another order resets the view, and is loaded at once while the view is on screen. */
    fun setOrder(orderId: String, clientSecret: String) {
        if (orderId == this.orderId && clientSecret == this.clientSecret) return
        this.orderId = orderId
        this.clientSecret = clientSecret
        cancelLoad()
        state.newOrder()
        onStateChanged()
        if (onScreen) load()
    }

    /**
     * The view is on screen. First the device-integrity check (CONTRACT §16.16, §17.11): a block shows the message, keeps
     * Pay disabled, hides Google Pay, skips the order load and reports the failure once. Otherwise it loads the order
     * when it needs one ([PaymentViewState.needsOrder]), or asks the device again for a loaded order whose device check
     * was interrupted ([PaymentViewState.needsGooglePayDecision]).
     */
    fun appear() {
        onScreen = true
        val blocked = deviceBlock()
        if (blocked != null) {
            cancelLoad()
            val report = state.deviceDidBlock(blocked)
            onStateChanged()
            if (report != null) {
                GooglePayAvailability.deviceBlocked(Payriff.config)
                onLoadFailed(blocked)
                deliver(report)
            }
            return
        }
        state.deviceDidPass()
        if (loadJob?.isActive == true) return
        if (state.needsOrder) {
            load()
        } else {
            state.loadedOrder?.takeIf { state.needsGooglePayDecision }?.let { decide(it, ++loadGeneration) }
        }
    }

    /** The view left its window: a running load stops, and starts again when the view appears. */
    fun disappear() {
        onScreen = false
        cancelLoad()
    }

    /**
     * Pay was tapped. When Pay is enabled, [confirm] runs the payment of the order and calls back with its result,
     * which goes to [deliver]; a second call back is ignored.
     */
    fun pay(confirm: (orderId: String, clientSecret: String, done: (PayriffResult) -> Unit) -> Unit) {
        val id = orderId ?: return
        val secret = clientSecret ?: return
        if (!state.isPayEnabled) return
        state.paymentDidStart()
        onStateChanged()
        onPaymentStarted(PayriffPaymentMethod.CARD)
        if (replacedDuring(id, secret)) return
        var done = false
        confirm(id, secret) { result ->
            if (!done) {
                done = true
                finishPayment(result)
            }
        }
    }

    /**
     * The Google Pay button was tapped (CONTRACT §17.5). When it is enabled, [start] opens Google Pay for the order with
     * its Google Pay values; the payment then ends in [finishPayment], or in [paymentAbandoned] when the customer closes
     * the Google Pay sheet.
     */
    fun payWithGooglePay(start: (orderId: String, clientSecret: String, transaction: GooglePayTransaction) -> Unit) {
        val id = orderId ?: return
        val secret = clientSecret ?: return
        val offer = state.googlePayOffer ?: return
        if (!state.isGooglePayEnabled) return
        state.paymentDidStart()
        onStateChanged()
        onPaymentStarted(PayriffPaymentMethod.GOOGLE_PAY)
        if (replacedDuring(id, secret)) return
        start(id, secret, offer)
    }

    /**
     * Whether the started-listener set another order than [id] with [secret]: then the payment does not start, and the
     * view is no longer busy.
     */
    private fun replacedDuring(id: String, secret: String): Boolean {
        if (orderId == id && clientSecret == secret) return false
        paymentAbandoned()
        return true
    }

    /** A Google Pay payment continues after the activity was recreated: the view is busy until its result. */
    fun paymentResumed() {
        if (state.isPaying) return
        state.paymentDidStart()
        onStateChanged()
    }

    /** A payment's result: also one that arrived after the activity was recreated during 3-D Secure. */
    fun finishPayment(result: PayriffResult) {
        state.paymentDidFinish(result)
        onStateChanged()
        deliver(result)
    }

    /** The payment stopped without a result: before the 3-D Secure sheet, or the Google Pay sheet was closed. */
    fun paymentAbandoned() {
        if (!state.isPaying) return
        state.paymentAbandoned()
        onStateChanged()
    }

    private fun load() {
        val id = orderId ?: return
        val secret = clientSecret ?: return
        val generation = ++loadGeneration
        state.orderLoading()
        onStateChanged()
        launchLoad {
            // CONTRACT §20.3: Google Pay's device check starts with the load, alongside the order read. A yes before the
            // order shows the button, disabled until the order is applied.
            val googlePay = startGooglePay(this)
            val early = googlePay?.let { check -> launch { check.awaitDevice(); googlePayReady(generation) } }
            val loaded = try {
                loadOrder(id, secret)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: PayriffError) {
                if (generation == loadGeneration) loadFailed(error)
                return@launchLoad
            } catch (unexpected: Exception) {
                if (generation == loadGeneration) loadFailed(PayriffError(PayriffErrorCode.UNKNOWN, LOAD_FAILED_MESSAGE))
                return@launchLoad
            }
            early?.cancel()
            if (generation != loadGeneration) return@launchLoad
            // The order is applied as soon as it arrives, never held for the device check.
            val offer = googlePay?.let { offerOf(it, loaded) }
            state.orderDidLoad(loaded, offer)
            onStateChanged()
            onOrderLoaded(loaded)
            if (googlePay != null && offer != null && generation == loadGeneration) decideDevice(googlePay, offer, generation)
        }
    }

    /**
     * Asks the device again for the applied [order], whose device check stopped when the view left its window (CONTRACT
     * §20.3): a new check starts now, and its yes within a second shows the button.
     */
    private fun decide(order: PayriffClientOrder, generation: Int) {
        launchLoad {
            val googlePay = startGooglePay(this)
            val offer = googlePay?.let { offerOf(it, order) }
            if (googlePay != null && offer != null) {
                decideDevice(googlePay, offer, generation)
            } else if (generation == loadGeneration) {
                state.googlePayDidDecide(null)
                onStateChanged()
            }
        }
    }

    /** CONTRACT §20.3: the device can pay before the order arrived: the Google Pay button shows, disabled. */
    private fun googlePayReady(generation: Int) {
        if (generation != loadGeneration) return
        state.googlePayDeviceIsReady()
        onStateChanged()
    }

    /** [PaymentViewGooglePay.offer] for [order]; an unexpected error means that Google Pay is not offered. */
    private fun offerOf(googlePay: PaymentViewGooglePay, order: PayriffClientOrder): GooglePayTransaction? = try {
        googlePay.offer(order)
    } catch (unexpected: Exception) {
        GooglePayAvailability.notOffered("the check failed (${unexpected.javaClass.simpleName})")
    }

    /**
     * CONTRACT §20.3: the device's answer for the applied order, which can take Google Pay, at most a second after the
     * order: a yes shows the button, enabled; a no, or no answer in time, keeps it hidden, and a later answer is ignored.
     */
    private suspend fun decideDevice(googlePay: PaymentViewGooglePay, offer: GooglePayTransaction, generation: Int) {
        val decided = try {
            googlePay.decide(offer)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (unexpected: Exception) {
            GooglePayAvailability.notOffered("the check failed (${unexpected.javaClass.simpleName})")
        }
        if (generation != loadGeneration) return
        state.googlePayDidDecide(decided)
        onStateChanged()
    }

    /**
     * Runs [block] as the load job. The job may finish inside launch (an invalid order id throws before suspending);
     * isActive covers that. What Google Pay started in it, such as the device check, ends with the job.
     */
    private fun launchLoad(block: suspend CoroutineScope.() -> Unit) {
        loadJob = scope.launch {
            try {
                block()
            } finally {
                coroutineContext.cancelChildren()
            }
        }
    }

    private fun loadFailed(error: PayriffError) {
        val fatal = state.orderDidFail(error)
        onStateChanged()
        onLoadFailed(error)
        fatal?.let(deliver)
    }

    private fun cancelLoad() {
        loadGeneration++
        loadJob?.cancel()
        loadJob = null
    }

    private companion object {
        const val LOAD_FAILED_MESSAGE = "The order could not be loaded."
    }
}
