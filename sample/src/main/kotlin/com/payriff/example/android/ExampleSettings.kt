package com.payriff.example.android

import android.content.Context
import com.payriff.android.PayriffConfig
import com.payriff.android.PayriffEnvironment
import com.payriff.android.PayriffGooglePayConfig
import com.payriff.android.PayriffRegion

/**
 * The example's settings, compiled into the debug build from the git-ignored local.properties: the publishable key
 * (`payriff.publishableKey`), the environment (`payriff.environment`), the region (`payriff.region`) and Google Pay
 * (`payriff.googlePay`, `payriff.googlePayMerchantId`, `payriff.googlePayGatewayMerchantId`). Release builds have no
 * publishable key and no Google Pay. SDK
 * logs go to Logcat (tag `Payriff`). There is no secret key: the order comes from your backend.
 */
object ExampleSettings {

    /** Whether this build has a publishable key; without one the main screen says how to add it. */
    val hasPublishableKey: Boolean
        get() = BuildConfig.PAYRIFF_PUBLISHABLE_KEY.isNotBlank()

    /** The configuration of this build. */
    fun config(): PayriffConfig = config(
        BuildConfig.PAYRIFF_PUBLISHABLE_KEY,
        BuildConfig.PAYRIFF_ENVIRONMENT,
        BuildConfig.PAYRIFF_REGION,
        BuildConfig.PAYRIFF_GOOGLE_PAY,
        BuildConfig.PAYRIFF_GOOGLE_PAY_MERCHANT_ID,
        BuildConfig.PAYRIFF_GOOGLE_PAY_GATEWAY_MERCHANT_ID,
    )

    /**
     * [publishableKey] (blank: none) in [environment], `SANDBOX` or `PRODUCTION` in any case (anything else is
     * `SANDBOX`), and [region], `AZ` or `KSA` in any case (1.1's `SA` also gives `KSA`; anything else is `AZ`), with
     * logging on. Region `KSA` has no sandbox: with it, `SANDBOX` payments go to production and charge real cards, and
     * the SDK logs a warning. The SDK's
     * security defaults stay: to pay from a rooted or hooked test device, add `allowCompromisedDevices = true` here for
     * that run of the debug build. Release builds ignore it, with a warning.
     *
     * [googlePay] turns on Google Pay in the payment view (`PayriffConfig.googlePay`), with [googlePayMerchantId] (blank:
     * none) from the Google Pay & Wallet Console and [googlePayGatewayMerchantId] (blank: none), Payriff's gateway
     * merchant ID for orders that carry no `googlePay` object. The Payriff sandbox has no wallets: Google Pay shows only
     * for production orders, and the app needs production access in the Google Pay & Wallet Console.
     */
    fun config(
        publishableKey: String,
        environment: String,
        region: String,
        googlePay: Boolean = false,
        googlePayMerchantId: String = "",
        googlePayGatewayMerchantId: String = "",
    ): PayriffConfig = PayriffConfig(
        publishableKey = publishableKey,
        environment = PayriffEnvironment.entries.firstOrNull { it.name.equals(environment.trim(), ignoreCase = true) }
            ?: PayriffEnvironment.SANDBOX,
        region = region(region),
        enableLogging = true,
        googlePay = if (googlePay) {
            PayriffGooglePayConfig(merchantId = googlePayMerchantId, gatewayMerchantId = googlePayGatewayMerchantId)
        } else {
            null
        },
    )

    /** `payriff.region`: `AZ` or `KSA` in any case, and the legacy `SA` as `KSA`; anything else is `AZ`. */
    private fun region(value: String): PayriffRegion {
        val name = value.trim()
        if (name.equals(LEGACY_SAUDI_REGION, ignoreCase = true)) return PayriffRegion.KSA
        return PayriffRegion.entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: PayriffRegion.AZ
    }

    /** The Saudi region's name before 1.2, still accepted in local.properties. */
    private const val LEGACY_SAUDI_REGION = "SA"

    /**
     * Deletes the settings files of earlier versions of the example, which had a Settings screen, so none of them stays
     * on the device. They are never read.
     */
    fun forgetSavedSettings(context: Context) {
        for (name in LEGACY_FILES) context.applicationContext.deleteSharedPreferences(name)
    }

    /** The hosted checkout's settings, then the card flow's Settings screen. */
    private val LEGACY_FILES = listOf("payriff_example_settings", "payriff_example_card_settings")
}
