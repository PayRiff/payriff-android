package com.payriff.android.testing

import com.payriff.android.PayriffClientOrder
import com.payriff.android.internal.card.PaymentViewGooglePay
import com.payriff.android.internal.wallet.GooglePayTransaction

/**
 * Google Pay for one load of the payment view in which the device can pay at once and every order takes Google Pay with
 * [offer]: the button shows while the order loads, and the order enables it.
 */
internal fun offeredGooglePay(offer: GooglePayTransaction): PaymentViewGooglePay = object : PaymentViewGooglePay {
    override suspend fun awaitDevice() = Unit

    override fun offer(order: PayriffClientOrder): GooglePayTransaction = offer

    override suspend fun decide(offer: GooglePayTransaction): GooglePayTransaction = offer
}
