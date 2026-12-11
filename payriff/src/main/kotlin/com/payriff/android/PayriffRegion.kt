package com.payriff.android

/**
 * The Payriff region the SDK talks to (CONTRACT §16.2). With [PayriffConfig.environment] it selects the API host of
 * every card call, [PayriffConfig.apiBaseUrl]. The names match Payriff.js: `AZ` and `KSA`.
 */
public enum class PayriffRegion {
    /** Azerbaijan: `https://api.payriff.com`, and `https://sb-api.payriff.com` in the sandbox. This is the default. */
    AZ,

    /**
     * Saudi Arabia (GCC Pay): `https://api.gccpay.sa`. There is no Saudi sandbox: with [PayriffEnvironment.SANDBOX]
     * card payments also go to `https://api.gccpay.sa` and charge real cards, and [Payriff.configure] logs a warning.
     */
    KSA,
    ;

    public companion object {
        /**
         * The 1.1 name of [KSA], the same value. A static field, so `PayriffRegion.SA` keeps working from Kotlin and
         * Java and code compiled against 1.1 still links. It goes in 2.0.
         */
        @Deprecated("Renamed to KSA.", ReplaceWith("PayriffRegion.KSA"))
        @JvmField
        public val SA: PayriffRegion = KSA
    }
}
