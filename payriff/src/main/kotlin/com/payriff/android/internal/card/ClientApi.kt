package com.payriff.android.internal.card

import com.payriff.android.PayriffClientOrder
import com.payriff.android.PayriffConfig
import com.payriff.android.PayriffEnvironment
import com.payriff.android.PayriffError
import com.payriff.android.PayriffErrorCode
import com.payriff.android.PayriffLanguage
import com.payriff.android.PayriffPaymentStatus
import com.payriff.android.PayriffRegion
import com.payriff.android.internal.ApiParsing
import com.payriff.android.internal.CertificatePinning
import com.payriff.android.internal.CertificatePinningException
import com.payriff.android.internal.HostApp
import com.payriff.android.internal.HttpRequest
import com.payriff.android.internal.HttpResponse
import com.payriff.android.internal.HttpLog
import com.payriff.android.internal.HttpTransport
import com.payriff.android.internal.PayriffLog
import com.payriff.android.internal.SDK_VERSION
import com.payriff.android.internal.Urls
import com.payriff.android.internal.attestation.AttestationPayErrors
import com.payriff.android.internal.attestation.AttestationRequest
import com.payriff.android.internal.attestation.DeviceAttestation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.math.BigDecimal
import java.util.Locale

/**
 * The Client API host of each region and environment (CONTRACT §16.2, `card_api.json` → `hosts`). The one place that
 * resolves them: [PayriffConfig.apiBaseUrl] returns [of], and every card call, the 3-D Secure callback check, pinning
 * and log redaction use that host. The card flow ignores `PayriffConfig.baseUrl`.
 */
internal object ClientApiHosts {
    const val AZ_PRODUCTION = "https://api.payriff.com"

    /** **Provisional**: the backend has not confirmed the sandbox host yet (CONTRACT §16.13). Keep it this one constant. */
    const val AZ_SANDBOX = "https://sb-api.payriff.com"

    /** Saudi Arabia (GCC Pay). There is no Saudi sandbox (owner decision 2026-10-27): the sandbox goes here too. */
    const val KSA_PRODUCTION = "https://api.gccpay.sa"

    fun of(region: PayriffRegion, environment: PayriffEnvironment): String = when (region) {
        PayriffRegion.AZ -> when (environment) {
            PayriffEnvironment.PRODUCTION -> AZ_PRODUCTION
            PayriffEnvironment.SANDBOX -> AZ_SANDBOX
        }
        PayriffRegion.KSA -> KSA_PRODUCTION
    }

    /** The one warning [com.payriff.android.Payriff.configure] logs for [region] and [environment], or `null`. */
    fun warning(region: PayriffRegion, environment: PayriffEnvironment): String? =
        if (region == PayriffRegion.KSA && environment == PayriffEnvironment.SANDBOX) {
            "Region ksa has no sandbox: card payments go to production ($KSA_PRODUCTION) and charge real cards."
        } else {
            null
        }
}

/** What every Client API request carries. Never logged: [toString] leaves the key and the secret out. */
internal class CardCredentials(val host: String, val publishableKey: String, val clientSecret: String, val appId: String?) {
    override fun toString(): String = "CardCredentials(host=$host, appId=$appId)"
}

/** Key and secret rules of CONTRACT §16.2–§16.3 (`card_api.json` → `keys`, `clientSecrets`). */
internal object CardKeys {
    const val PUBLISHABLE_PREFIX = "pr_pk_live_"
    const val CLIENT_SECRET_PREFIX = "pr_cs_"
    private const val MAX_APP_ID_LENGTH = 255
    private val APP_ID = Regex("[A-Za-z][A-Za-z0-9_-]*(\\.[A-Za-z0-9_-]+)+")

    /** A publishable key: `pr_pk_live_…` of visible ASCII. A secret key (32 hex digits) never matches. */
    fun isValidPublishableKey(key: String?): Boolean = key != null && key.startsWith(PUBLISHABLE_PREFIX) && isHeaderSafe(key)

    /** The value sent as `X-Client-Secret`: trimmed, otherwise as is; `null` when it is not a `pr_cs_…` secret. */
    fun clientSecretToSend(raw: String?): String? =
        raw?.trim()?.takeIf { it.startsWith(CLIENT_SECRET_PREFIX) && isHeaderSafe(it) }

    /** The app's package name as `X-Client-App-Id`, or `null` (header omitted) when unknown or not reverse-DNS. */
    fun appId(packageName: String?): String? =
        packageName?.takeIf { it.length <= MAX_APP_ID_LENGTH && APP_ID.matches(it) }

    /** Visible ASCII only, so the value can never break or smuggle an HTTP header. */
    private fun isHeaderSafe(value: String): Boolean = value.all { it.code in 0x21..0x7E }
}

/**
 * `X-Payriff-Sdk` (CONTRACT §16.3, revision 17; `card_api.json` → `sdkHeader`): the platform letter `k`, for the
 * Android SDK, and the SDK version, for example `k.1.2.0`, so Payriff sees which SDK versions its merchants use. Every
 * Client API request carries it ([CardApiClient]), the wallet `/pay` included, and nothing else does: not the 3-D Secure
 * pages, and not Google's own Google Pay and Play Integrity calls. It is not secret, so the debug HTTP lines show it as
 * is.
 */
internal object SdkHeader {
    const val NAME = "X-Payriff-Sdk"
    const val PLATFORM = "k"
    const val VALUE = "$PLATFORM.$SDK_VERSION"
}

/** Builds the Client API setup from the configuration. Every failure is a [PayriffError]; none contains a secret. */
internal object CardSetup {

    fun credentials(config: PayriffConfig?, clientSecret: String?, packageName: String? = HostApp.packageName): CardCredentials {
        if (config == null) throw PayriffError(PayriffErrorCode.NOT_CONFIGURED, "Payriff.configure() has not been called.")
        val key = config.publishableKey
        if (!CardKeys.isValidPublishableKey(key)) {
            throw PayriffError(
                PayriffErrorCode.INVALID_CONFIG,
                "PayriffConfig.publishableKey must be your publishable key (pr_pk_live_…). Never use the secret key in the app.",
            )
        }
        val secret = CardKeys.clientSecretToSend(clientSecret) ?: throw PayriffError(
            PayriffErrorCode.INVALID_ORDER,
            "clientSecret must be the order's pr_cs_… value from your backend.",
        )
        return CardCredentials(config.apiBaseUrl, checkNotNull(key), secret, CardKeys.appId(packageName))
    }

    /** The trimmed order id. Throws [PayriffErrorCode.INVALID_ORDER] when it is blank. */
    fun orderId(raw: String?): String =
        raw?.trim()?.takeIf { it.isNotEmpty() } ?: throw PayriffError(PayriffErrorCode.INVALID_ORDER, "orderId must not be blank.")
}

/** One `/status` answer. */
internal class CardStatus(val rawStatus: String?, val amount: BigDecimal?, val currency: String?) {
    val status: PayriffPaymentStatus = PayriffPaymentStatus.fromRaw(rawStatus)

    /** Final in the Client API's sense (CONTRACT §16.7; `card_api.json` → `status`). */
    val isFinal: Boolean get() = rawStatus?.trim()?.uppercase(Locale.ROOT) in FINAL_STATUSES

    companion object {
        val FINAL_STATUSES = setOf(
            "APPROVED", "PREAUTH_APPROVED", "DECLINED", "CANCELED", "EXPIRED", "PREAUTH_EXPIRED", "REFUNDED", "PARTIAL_REFUND",
            "REVERSE",
        )
    }
}

/** The Client API calls the card and wallet flows need. Interface so flow tests can fake it. */
internal interface CardApi {
    suspend fun order(orderId: String): PayriffClientOrder
    suspend fun pay(orderId: String, card: EncryptedCard, idempotencyKey: String): NextAction

    /**
     * `/pay` with a wallet token (CONTRACT §17.7): [method] is `GOOGLE_PAY` or `APPLE_PAY`, [token] is sent as the wallet
     * returned it, without `x-secret-key`. [idempotencyKey] is new for every token.
     */
    suspend fun payWithWallet(orderId: String, method: String, token: String, idempotencyKey: String): NextAction

    /**
     * `GET /three-ds` of the 3-D Secure Method step (CONTRACT §19.1): it waits up to 60 s, because Payriff answers once
     * the bank does, and a network error or an HTTP 5xx is retried once.
     */
    suspend fun threeDs(orderId: String): NextAction
    suspend fun status(orderId: String): CardStatus
}

/**
 * The Client API over [HttpTransport] (CONTRACT §16.3). Every call throws [PayriffError] and is cancellable.
 *
 * - Headers on every request: `X-Public-Key`, `X-Client-Secret`, `X-Client-App-Id` (omitted when unknown),
 *   `X-Payriff-Sdk` ([SdkHeader]) and `Accept`. `/pay` adds `Content-Type`, `x-secret-key` (cards only, never for a
 *   wallet token) and `X-Idempotency-Key`. Never `Origin`, `X-Parent-Origin` or `Authorization`.
 * - Device attestation (CONTRACT §21): when the latest `GET order` of the order asked for it ([DeviceAttestation]),
 *   every `/pay` attempt, card or wallet, retries included, also carries `X-Integrity-Platform` with a fresh
 *   `X-Integrity-Token` or an `X-Integrity-Error`. Without it, `/pay` has no attestation header.
 * - Timeouts: GET 15 s (`/three-ds` 60 s), POST 30 s.
 * - HTTP 429 is retried 3 times after 1 s, 2 s and 4 s; a `/pay` without any response is retried once after 1 s, and a
 *   `/three-ds` without any response or with an HTTP 5xx once after 1 s (CONTRACT §19.1).
 *   Retries resend the same request: the same bytes (the same ciphertext or wallet token) and the same idempotency
 *   key; only the attestation is new for each attempt.
 * - `/pay` answers 403 `14030` with `DEVICE_COMPROMISED` (CONTRACT §21.6), before the §16.3 mapping.
 * - Nothing secret is logged: the method, the path ([Urls.redact], so a long order id is shortened) and the HTTP
 *   status, and in debuggable apps every request and response with its secrets redacted ([HttpLog], CONTRACT §11).
 */
internal class CardApiClient(
    private val credentials: CardCredentials,
    private val transport: HttpTransport,
    private val attestation: DeviceAttestation = DeviceAttestation.shared(),
) : CardApi {

    override suspend fun order(orderId: String): PayriffClientOrder {
        val payload = call("GET", orderPath(orderId), null, null)
        val id = orderId.trim()
        val order = parseOrder(payload, id)
        // CONTRACT §21.2: the latest read decides whether the next /pay attests. It never fails the read.
        attestation.orderRead(credentials.host, id, AttestationRequest.of(payload))
        return order
    }

    override suspend fun pay(orderId: String, card: EncryptedCard, idempotencyKey: String): NextAction {
        val body = payBody(card)
        try {
            val headers = PayHeaders(card.wrappedKey, idempotencyKey, attestationOf(orderId))
            val payload = call("POST", orderPath(orderId) + "/pay", body, headers)
            return NextAction.parse(payload)
        } finally {
            body.fill(0)
        }
    }

    override suspend fun payWithWallet(orderId: String, method: String, token: String, idempotencyKey: String): NextAction {
        val body = walletPayBody(method, token)
        try {
            val headers = PayHeaders(wrappedKey = null, idempotencyKey = idempotencyKey, attestation = attestationOf(orderId))
            val payload = call("POST", orderPath(orderId) + "/pay", body, headers)
            return NextAction.parse(payload)
        } finally {
            body.fill(0)
        }
    }

    /**
     * CONTRACT §21: the attestation of every attempt of a `/pay` of [orderId], a fresh one each time; `null` when the
     * order does not ask for it.
     */
    private fun attestationOf(orderId: String): (suspend () -> Map<String, String>)? {
        val id = CardSetup.orderId(orderId)
        val request = attestation.requestFor(credentials.host, id)
        if (request == null) {
            PayriffLog.info { "Device attestation: not requested" }
            return null
        }
        return { attestation.headers(request, id) }
    }

    override suspend fun threeDs(orderId: String): NextAction {
        val payload = call("GET", orderPath(orderId) + "/three-ds", null, null, THREE_DS_TIMEOUT_MILLIS, Retry.NETWORK_OR_SERVER_ERROR)
        return NextAction.parse(payload)
    }

    override suspend fun status(orderId: String): CardStatus {
        val payload = call("GET", orderPath(orderId) + "/status", null, null)
        return CardStatus(payload.opt("status") as? String, decimal(payload.opt("amount")), payload.opt("currency") as? String)
    }

    /**
     * The `/pay` headers: the card's `x-secret-key` ([wrappedKey], `null` for a wallet token), the idempotency key, and
     * the [attestation] headers of each attempt (`null` when the order does not ask for them).
     */
    private class PayHeaders(val wrappedKey: String?, val idempotencyKey: String, val attestation: (suspend () -> Map<String, String>)?)

    /** What a call retries once, after 1 s, besides HTTP 429. */
    private enum class Retry { NONE, NETWORK_ERROR, NETWORK_OR_SERVER_ERROR }

    private suspend fun call(
        method: String,
        path: String,
        body: ByteArray?,
        pay: PayHeaders?,
        timeoutMillis: Long = if (method == "POST") POST_TIMEOUT_MILLIS else GET_TIMEOUT_MILLIS,
        retry: Retry = if (pay != null) Retry.NETWORK_ERROR else Retry.NONE,
    ): JSONObject {
        val headers = LinkedHashMap<String, String>()
        headers["X-Public-Key"] = credentials.publishableKey
        headers["X-Client-Secret"] = credentials.clientSecret
        credentials.appId?.let { headers["X-Client-App-Id"] = it }
        headers[SdkHeader.NAME] = SdkHeader.VALUE
        headers["Accept"] = JSON
        if (pay != null) {
            headers["Content-Type"] = JSON
            pay.wrappedKey?.let { headers["x-secret-key"] = it }
            headers["X-Idempotency-Key"] = pay.idempotencyKey
        }
        val request = HttpRequest(method, credentials.host + path, headers, body, timeoutMillis.toInt())
        val response = send(request, timeoutMillis, retry, pay?.attestation)
        val json = ApiParsing.parseObject(response.body)
        if (response.status in SUCCESS_RANGE && json != null && json.opt("code") == ApiParsing.SUCCESS_CODE) {
            return json.opt("payload") as? JSONObject ?: JSONObject()
        }
        // CONTRACT §21.6: Payriff's attestation answers to /pay come before the §16.3 mapping.
        val error = (if (pay != null) AttestationPayErrors.map(response.status, json) else null) ?: CardApiErrors.map(response.status, json)
        PayriffLog.warning { "$method ${loggedPath(request)} failed: ${error.code} (HTTP ${response.status}, code ${error.payriffCode})" }
        throw error
    }

    /**
     * The path of [request] as the log shows it: its URL redacted with [Urls.redact] (CONTRACT §11), which shortens a
     * long segment such as the order id, without the API host.
     */
    private fun loggedPath(request: HttpRequest): String = Urls.redact(request.url).removePrefix(credentials.host)

    /**
     * Sends [base] with its retries. [attest] gives every attempt its own attestation headers, added to [base]'s
     * (CONTRACT §21.1: a fresh token each time, because Google decodes a token only once).
     */
    private suspend fun send(base: HttpRequest, timeoutMillis: Long, retry: Retry, attest: (suspend () -> Map<String, String>)?): HttpResponse {
        var rateLimitRetries = 0
        var retried = false
        val path = loggedPath(base)
        while (true) {
            val request = if (attest == null) base else HttpRequest(base.method, base.url, base.headers + attest(), base.body, base.timeoutMillis)
            PayriffLog.debug { "${request.method} $path" }
            HttpLog.logRequest(request)
            val response = try {
                withTimeoutOrNull(timeoutMillis) { transport.execute(request) }
            } catch (e: CertificatePinningException) {
                // CONTRACT §16.15: a pinning failure is a non-retryable NETWORK_ERROR; nothing was sent.
                PayriffLog.warning { "${request.method} $path failed: the server certificate is not pinned." }
                throw PayriffError(PayriffErrorCode.NETWORK_ERROR, CertificatePinning.FAILURE_MESSAGE, isRetryable = false)
            } catch (e: IOException) {
                null
            } catch (e: RuntimeException) {
                if (e is CancellationException) throw e
                // For example IllegalArgumentException from header validation, whose message may quote a header value.
                // The cause is dropped on purpose (CONTRACT §11).
                throw PayriffError(PayriffErrorCode.UNKNOWN, "The request to Payriff could not be sent (${e.javaClass.simpleName}).")
            }
            if (response == null) {
                if (retry != Retry.NONE && !retried) {
                    retried = true
                    PayriffLog.debug { "No response for ${request.method} $path; retrying once with the same request." }
                    delay(NETWORK_RETRY_DELAY_MILLIS)
                    continue
                }
                throw PayriffError(PayriffErrorCode.NETWORK_ERROR, "No response from Payriff (offline or timed out).", isRetryable = true)
            }
            PayriffLog.debug { "HTTP ${response.status} for ${request.method} $path" }
            HttpLog.logResponse(request, response)
            if (response.status == HTTP_TOO_MANY_REQUESTS && rateLimitRetries < RATE_LIMIT_BACKOFF_MILLIS.size) {
                delay(RATE_LIMIT_BACKOFF_MILLIS[rateLimitRetries++])
                continue
            }
            if (retry == Retry.NETWORK_OR_SERVER_ERROR && response.status in SERVER_ERROR_RANGE && !retried) {
                retried = true
                PayriffLog.debug { "HTTP ${response.status} for ${request.method} $path; retrying once." }
                delay(NETWORK_RETRY_DELAY_MILLIS)
                continue
            }
            return response
        }
    }

    companion object {
        const val GET_TIMEOUT_MILLIS = 15_000L
        const val POST_TIMEOUT_MILLIS = 30_000L

        /** `GET /three-ds` of the 3-D Secure Method step (CONTRACT §19.1, `card_next_action.json` → `threeDsTiming`). */
        const val THREE_DS_TIMEOUT_MILLIS = 60_000L
        private val SERVER_ERROR_RANGE = 500..599
        const val NETWORK_RETRY_DELAY_MILLIS = 1_000L
        val RATE_LIMIT_BACKOFF_MILLIS = listOf(1_000L, 2_000L, 4_000L)
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private val SUCCESS_RANGE = 200..299
        private const val JSON = "application/json"
        private const val ORDERS_PATH = "/api/v3/client/orders/"
        private const val FIRST_PRINTABLE = 0x20

        /** The characters of a wallet `/pay` body around the token. */
        private const val WALLET_BODY_EXTRA_CHARS = 64

        /** `/api/v3/client/orders/{orderId}`: the id trimmed and percent-encoded as one segment (CONTRACT §6, §16.3). */
        fun orderPath(orderId: String): String = ORDERS_PATH + Urls.encodePathSegment(CardSetup.orderId(orderId))

        /** `{"method":"CARD","encryptedMessage":"<base64>"}` as bytes, built without a String holding the ciphertext. */
        fun payBody(card: EncryptedCard): ByteArray {
            val head = "{\"method\":\"CARD\",\"encryptedMessage\":\"".toByteArray(Charsets.US_ASCII)
            val tail = "\"}".toByteArray(Charsets.US_ASCII)
            val out = ByteArray(head.size + card.encryptedMessage.size + tail.size)
            System.arraycopy(head, 0, out, 0, head.size)
            System.arraycopy(card.encryptedMessage, 0, out, head.size, card.encryptedMessage.size)
            System.arraycopy(tail, 0, out, head.size + card.encryptedMessage.size, tail.size)
            return out
        }

        /**
         * `{"method":"<method>","encryptedMessage":"<token>"}` as UTF-8 bytes (CONTRACT §17.7): the wallet token exactly
         * as the wallet returned it, as a JSON string. Only `"`, `\` and control characters are escaped, so the
         * server reads back the same text; `/` and non-ASCII characters stay as they are.
         */
        fun walletPayBody(method: String, token: String): ByteArray {
            val json = StringBuilder(token.length + WALLET_BODY_EXTRA_CHARS)
            json.append("{\"method\":")
            appendJsonString(json, method)
            json.append(",\"encryptedMessage\":")
            appendJsonString(json, token)
            json.append('}')
            return json.toString().toByteArray(Charsets.UTF_8)
        }

        private fun appendJsonString(out: StringBuilder, value: String) {
            out.append('"')
            for (c in value) {
                when {
                    c == '"' -> out.append("\\\"")
                    c == '\\' -> out.append("\\\\")
                    c.code < FIRST_PRINTABLE -> out.append("\\u").append(String.format(Locale.ROOT, "%04x", c.code))
                    else -> out.append(c)
                }
            }
            out.append('"')
        }

        fun parseOrder(payload: JSONObject, requestedOrderId: String): PayriffClientOrder {
            val rawStatus = payload.opt("status") as? String
            val methods = payload.opt("paymentMethods") as? JSONArray
            return PayriffClientOrder(
                orderId = (payload.opt("orderId") as? String)?.takeIf { it.isNotBlank() } ?: requestedOrderId,
                amount = decimal(payload.opt("amount")),
                currency = payload.opt("currency") as? String,
                description = payload.opt("description") as? String,
                merchantName = payload.opt("merchantName") as? String,
                status = PayriffPaymentStatus.fromRaw(rawStatus),
                rawStatus = rawStatus,
                language = (payload.opt("language") as? String)?.let { name ->
                    PayriffLanguage.entries.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }
                },
                paymentMethods = if (methods == null) emptyList() else (0 until methods.length()).mapNotNull { methods.opt(it) as? String },
                // As the web SDK: an object only, its values as they are (CONTRACT §17.3).
                applePay = (payload.opt("applePay") as? JSONObject)?.let { PayriffClientOrder.ApplePay(it.opt("merchantIdentifier") as? String) },
                googlePay = (payload.opt("googlePay") as? JSONObject)?.let {
                    PayriffClientOrder.GooglePay(it.opt("gateway") as? String, it.opt("gatewayMerchantId") as? String)
                },
            )
        }

        private fun decimal(value: Any?): BigDecimal? = when (value) {
            is Number -> value.toString().toBigDecimalOrNull()
            is String -> value.trim().toBigDecimalOrNull()
            else -> null
        }
    }
}

/** Error mapping of CONTRACT §16.3 (`card_api.json` → `errors`), the same as the web SDK. */
internal object CardApiErrors {

    private const val HTTP_BAD_REQUEST = 400
    private const val HTTP_UNAUTHORIZED = 401
    private const val HTTP_NOT_FOUND = 404
    private const val HTTP_TOO_MANY_REQUESTS = 429
    private const val INVALID_REQUEST_CODE = "15400"

    fun map(httpStatus: Int, body: String): PayriffError = map(httpStatus, ApiParsing.parseObject(body))

    /** Whether the client retries this response itself before failing (429 only). */
    fun isRetried(httpStatus: Int): Boolean = httpStatus == HTTP_TOO_MANY_REQUESTS

    fun map(httpStatus: Int, json: JSONObject?): PayriffError {
        val payriffCode = json?.opt("code") as? String
        val (serverMessage, ticket) = ApiParsing.splitMessage(json?.opt("message") as? String)
        fun error(code: PayriffErrorCode, fallback: String, fatal: Boolean, retryable: Boolean = false) = PayriffError(
            code = code,
            message = serverMessage ?: fallback,
            isRetryable = retryable,
            httpStatus = httpStatus,
            payriffCode = payriffCode,
            supportTicket = ticket,
            isFatal = fatal,
        )
        return when {
            httpStatus == HTTP_UNAUTHORIZED -> error(
                PayriffErrorCode.UNAUTHORIZED,
                "Payriff refused the publishable key or this app (HTTP 401).",
                fatal = true,
            )
            httpStatus == HTTP_NOT_FOUND -> error(
                PayriffErrorCode.SESSION_EXPIRED,
                "The order was not found or its clientSecret expired (HTTP 404). Create a new order.",
                fatal = true,
            )
            httpStatus == HTTP_TOO_MANY_REQUESTS -> error(
                PayriffErrorCode.RATE_LIMITED,
                "Too many requests to Payriff (HTTP 429).",
                fatal = true,
            )
            httpStatus == HTTP_BAD_REQUEST && payriffCode == INVALID_REQUEST_CODE -> error(
                PayriffErrorCode.INVALID_REQUEST,
                "Payriff rejected the request format (code 15400).",
                fatal = false,
            )
            httpStatus == HTTP_BAD_REQUEST -> error(
                PayriffErrorCode.ORDER_NOT_PAYABLE,
                "The order cannot be paid (HTTP 400).",
                fatal = false,
            )
            else -> error(
                PayriffErrorCode.PAYMENT_FAILED,
                "Payriff did not accept the payment (HTTP $httpStatus).",
                fatal = false,
                retryable = true,
            )
        }
    }
}
