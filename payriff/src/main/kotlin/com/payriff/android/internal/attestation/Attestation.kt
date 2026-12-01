package com.payriff.android.internal.attestation

import com.google.android.play.core.integrity.model.StandardIntegrityErrorCode
import com.payriff.android.PayriffError
import com.payriff.android.PayriffErrorCode
import com.payriff.android.internal.ApiParsing
import com.payriff.android.internal.DeviceIntegrityGuard
import com.payriff.android.internal.PayriffLog
import com.payriff.android.internal.card.Base64Codec
import org.json.JSONObject
import java.math.BigInteger
import java.security.MessageDigest

/**
 * What the order's `mobileAttestation` asks for (CONTRACT §21.2, `attestation.json` → `orderField`), read from the
 * `payload` of `GET order`. Internal only: [com.payriff.android.PayriffClientOrder] does not expose it.
 *
 * @property challenge The order's challenge, exactly as Payriff sent it. Never logged: [toString] leaves it out.
 * @property cloudProjectNumber `androidCloudProjectNumber` when it is a positive whole number, else `null` (missing).
 */
internal class AttestationRequest(val challenge: String, val cloudProjectNumber: Long?) {

    override fun toString(): String = "AttestationRequest(cloudProjectNumber=$cloudProjectNumber)"

    companion object {
        private const val FIELD = "mobileAttestation"
        private const val MODE_OFF = "off"

        /**
         * The attestation [payload] asks for, or `null`. It asks when `mobileAttestation` is an object whose `challenge`
         * is a non-blank string and whose `mode` is not `off` (compared case-insensitively); a missing or unknown `mode`
         * attests. Never throws: anything malformed means no attestation.
         */
        fun of(payload: JSONObject): AttestationRequest? {
            val field = payload.opt(FIELD) as? JSONObject ?: return null
            val challenge = field.opt("challenge") as? String ?: return null
            if (challenge.isBlank()) return null
            val mode = field.opt("mode")
            if (mode is String && mode.equals(MODE_OFF, ignoreCase = true)) return null
            return AttestationRequest(challenge, projectNumber(field.opt("androidCloudProjectNumber")))
        }

        /**
         * A positive whole number, sent as a string of ASCII digits or as a JSON integer; anything else (a sign, spaces,
         * a fraction, zero, too large for a `Long`) counts as missing.
         */
        fun projectNumber(value: Any?): Long? {
            val number: Long? = when (value) {
                // toLongOrNull alone would also take a sign; it gives null when the digits do not fit in a Long.
                is String -> if (value.isNotEmpty() && value.all { it in '0'..'9' }) value.toLongOrNull() else null
                is Int -> value.toLong()
                is Long -> value
                is BigInteger -> value.takeIf { it.bitLength() < Long.SIZE_BITS }?.toLong()
                else -> null
            }
            return number?.takeIf { it > 0 }
        }
    }
}

/** The bytes that bind Play Integrity's token to the payment (CONTRACT §21.3, `attestation.json` → `binding`). */
internal object AttestationBinding {

    /**
     * `requestHash`: base64url without padding of SHA-256 over the UTF-8 bytes of `challenge + "." + orderId` (43
     * characters), where [orderId] is the trimmed order id of the path. Never logged.
     */
    fun requestHash(challenge: String, orderId: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("$challenge.$orderId".toByteArray(Charsets.UTF_8))
        return Base64Codec.encodeUrlNoPadding(digest)
    }
}

/** The attestation headers of `/pay` on Android (CONTRACT §21.4, `attestation.json` → `headers`). */
internal object AttestationHeaders {
    const val PLATFORM = "X-Integrity-Platform"
    const val TOKEN = "X-Integrity-Token"
    const val ERROR = "X-Integrity-Error"
    const val ANDROID = "android"

    /** `X-Integrity-Platform: android` with the Play Integrity [token]. */
    fun token(token: String): Map<String, String> = linkedMapOf(PLATFORM to ANDROID, TOKEN to token)

    /** `X-Integrity-Platform: android` with the [reason] the token is missing ([AttestationReasons]). */
    fun error(reason: String): Map<String, String> = linkedMapOf(PLATFORM to ANDROID, ERROR to reason)
}

/** The `X-Integrity-Error` values of Android (CONTRACT §21.4, `attestation.json` → `androidErrors`). */
internal object AttestationReasons {
    /** No Google Play on the device, for example a Huawei phone. */
    const val PLAY_SERVICES_UNAVAILABLE = "PLAY_SERVICES_UNAVAILABLE"
    private const val PREFIX = "PLAY_INTEGRITY_ERROR:"

    /** The 10 s of the step passed. */
    const val TIMEOUT = PREFIX + "TIMEOUT"

    /** The order has no valid `androidCloudProjectNumber`; Play Integrity is not called. */
    const val NO_CLOUD_PROJECT = PREFIX + "NO_CLOUD_PROJECT"

    /** Any other failure. */
    const val UNKNOWN = PREFIX + "UNKNOWN"

    /** The reason for a `StandardIntegrityException` with [errorCode], one of the library's `StandardIntegrityErrorCode`s. */
    fun of(errorCode: Int): String = when (errorCode) {
        StandardIntegrityErrorCode.API_NOT_AVAILABLE,
        StandardIntegrityErrorCode.PLAY_STORE_NOT_FOUND,
        StandardIntegrityErrorCode.PLAY_SERVICES_NOT_FOUND,
        -> PLAY_SERVICES_UNAVAILABLE
        else -> PREFIX + errorCode
    }
}

/** Payriff's attestation answers to `/pay` (CONTRACT §21.6, `attestation.json` → `payErrors`), checked before §16.3. */
internal object AttestationPayErrors {
    private const val HTTP_FORBIDDEN = 403

    /** The device failed attestation: `failed(DEVICE_COMPROMISED)`. */
    const val DEVICE_REFUSED_CODE = "14030"

    /** Attestation was required and missing; the §16.3 mapping applies, with a warning. */
    const val ATTESTATION_REQUIRED_CODE = "14032"

    /**
     * The error of a `/pay` answer that §21.6 maps itself: 403 with `14030` gives `DEVICE_COMPROMISED` with the message
     * of §16.16, not retryable and not fatal. Any other answer gives `null` (the §16.3 mapping, unchanged), and 403
     * with `14032` also logs a warning. `14031` is iOS's; on Android it takes the §16.3 mapping.
     */
    fun map(httpStatus: Int, json: JSONObject?): PayriffError? {
        if (httpStatus != HTTP_FORBIDDEN) return null
        when (json?.opt("code") as? String) {
            DEVICE_REFUSED_CODE -> return PayriffError(
                code = PayriffErrorCode.DEVICE_COMPROMISED,
                message = DeviceIntegrityGuard.BLOCK_MESSAGE,
                isRetryable = false,
                httpStatus = httpStatus,
                payriffCode = DEVICE_REFUSED_CODE,
                supportTicket = ApiParsing.splitMessage(json.opt("message") as? String).second,
                isFatal = false,
            )
            ATTESTATION_REQUIRED_CODE -> PayriffLog.warning { "Payriff requires device attestation for this payment (14032)." }
        }
        return null
    }

    /** Whether [error] is Payriff's verdict that this device failed attestation (403 with `14030`), not a local check. */
    fun isPayriffVerdict(error: PayriffError?): Boolean =
        error != null && error.code == PayriffErrorCode.DEVICE_COMPROMISED && error.httpStatus == HTTP_FORBIDDEN &&
            error.payriffCode == DEVICE_REFUSED_CODE
}
