package io.github.asancart.android.core.deviceapi

import io.github.asancart.android.core.queue.TransferReport
import java.time.Instant

/**
 * Device API seam: the typed contract of `api/device-api.md` (base path `/v1/device`, DEC-010).
 *
 * One instance talks to one API target with one Device credential (none for Pair and Parser
 * Templates). [HttpDeviceApi] is the real client (T4.3, DEC-034); [StubDeviceApi] stays for demos and
 * tests. Field names here are Kotlin style; the adapter maps them to the snake_case JSON of the
 * contract.
 */
interface DeviceApi {
    /** REQ-DEV-001, no auth. */
    suspend fun pair(request: PairRequest): ApiResult<PairResponse>

    /**
     * REQ-DEV-002: 1..100 reports; results in request order. The adapter sets `device_time` to the
     * phone clock of each send attempt.
     */
    suspend fun submitReports(reports: List<TransferReport>): ApiResult<List<ReportResult>>

    /** REQ-DEV-003. */
    suspend fun heartbeat(request: HeartbeatRequest): ApiResult<Unit>

    /** REQ-DEV-008. */
    suspend fun cards(): ApiResult<CardsResponse>

    /** REQ-DEV-009: revokes the calling credential. */
    suspend fun unpair(): ApiResult<Unit>

    /** REQ-DEV-004, no auth. [since] is always a previous `server_time` (REQ-DEV-006). */
    suspend fun parserTemplates(since: Instant?): ApiResult<ParserTemplatesResponse>

    /** REQ-DEV-057, only when the user enabled crash reports for the Profile (REQ-OPS-013). */
    suspend fun crashReport(report: CrashReport): ApiResult<Unit>
}

/**
 * Every call either returns a value, a contract error (REQ-DEV-031), never reached the target, or was
 * never sent because the phone has no usable Device credential for it.
 */
sealed interface ApiResult<out T> {
    data class Ok<T>(val value: T) : ApiResult<T>

    /**
     * [message] is the target's own text for [code] (Persian on the Platform, device-api.md Error
     * messages), empty when the answer had no REQ-DEV-031 body. [retryAfterSec] is `Retry-After` of a
     * `429` (REQ-DEV-034, REQ-DEV-035); [requestId] is the body's `request_id`, for support.
     * [httpStatus] is [NO_REQUEST] for an error of the phone's own, found before any request (the
     * client codes in [ErrorCode]).
     */
    data class Error(
        val httpStatus: Int,
        val code: String,
        val message: String,
        val retryAfterSec: Long? = null,
        val requestId: String? = null,
    ) : ApiResult<Nothing> {
        /**
         * REQ-DEV-030, REQ-APP-030: a `401` the target sent to an authenticated call means the credential
         * is revoked. Only a target's answer is an [Error] with a status; a credential the phone lost is
         * [NoCredential].
         */
        val unauthorized: Boolean get() = httpStatus == 401

        companion object {
            /** [httpStatus] of an error found on the phone before any request was sent. */
            const val NO_REQUEST = 0
        }
    }

    /**
     * Network error or no response: the queue keeps the item and retries (REQ-DEV-011). [maybeReceived]:
     * a connection was up when it failed, so the target may have handled the request and only its answer
     * was lost. A one-time pairing code can be used up then (T4.22).
     */
    data class Unreachable(val reason: String, val maybeReceived: Boolean = false) : ApiResult<Nothing>

    /**
     * An authenticated call that was not sent: the phone holds no usable Device credential for it (none
     * stored, its Keystore key lost, or a value that is no [DeviceCredential]). Not a `401`: the target
     * refused nothing, so the Profile is not revoked (REQ-APP-030). It has to be paired again, and its
     * Device may still be listed in the dashboard (T4.3 QA, qa-40 (d)).
     */
    data object NoCredential : ApiResult<Nothing>
}

/** Request-level error codes (device-api.md "Error codes"). */
object ErrorCode {
    const val UNAUTHORIZED = "UNAUTHORIZED"
    const val VALIDATION_FAILED = "VALIDATION_FAILED"
    const val PAIRING_INVALID = "PAIRING_INVALID"
    const val PLAN_LIMIT = "PLAN_LIMIT"
    const val RATE_LIMITED = "RATE_LIMITED"

    /** Not a contract code: an error status whose body isn't a REQ-DEV-031 error (a proxy page, a redirect). */
    const val HTTP_ERROR = "HTTP_ERROR"

    /** Not a contract code: a success status whose body doesn't have the documented shape. */
    const val INVALID_RESPONSE = "INVALID_RESPONSE"

    /**
     * Not a contract code (T4.34): the phone's credential store (the Android Keystore) can't be used
     * right now, so nothing was paired or sent, or a Pair was undone with Unpair. Try again later.
     */
    const val CREDENTIAL_STORE_UNAVAILABLE = "CREDENTIAL_STORE_UNAVAILABLE"

    /**
     * Not a contract code (T4.34): the target paired the Device, but the phone could neither store its
     * credential nor undo the Pair, so the Device may stay listed in the dashboard until the Shop
     * removes it there. Pair again later.
     */
    const val CREDENTIAL_NOT_STORED = "CREDENTIAL_NOT_STORED"

    /** Not a contract code (T4.34): the Profile was removed meanwhile; nothing was sent. */
    const val PROFILE_NOT_FOUND = "PROFILE_NOT_FOUND"
}

/** [pairingCode] is a single-use secret (F-04): never logged, so [toString] hides it. */
data class PairRequest(val pairingCode: String, val deviceName: String, val appVersion: String) {
    override fun toString(): String = "PairRequest(pairingCode=<redacted>, deviceName=$deviceName, appVersion=$appVersion)"
}

/**
 * [deviceCredential] is shown once and is a secret: never logged (REQ-OPS-003), so [toString]
 * hides it.
 */
data class PairResponse(
    val deviceId: String,
    val deviceCredential: String,
    val shop: ShopRef,
    val cards: List<Card>,
    val banks: List<Bank>,
) {
    override fun toString(): String =
        "PairResponse(deviceId=$deviceId, deviceCredential=<redacted>, shop=$shop, cards=$cards, banks=$banks)"
}

data class ShopRef(val id: String, val name: String)

/** A Shop's VERIFIED, enabled Card. [maskedNumber] is already masked by the server. */
data class Card(
    val cardId: String,
    val cardKey: String,
    val maskedNumber: String,
    val bankId: String,
    /** `sms_bank_ids` (REQ-DEV-017): the Banks whose SMS this Card's reports may come from; empty when the target sent none. */
    val smsBankIds: List<String> = emptyList(),
) {
    /** The banks whose SMS can be this Card's: `sms_bank_ids`, or without the field the Card's own bank. */
    val smsBanks: Set<String> get() = if (smsBankIds.isEmpty()) setOf(bankId) else smsBankIds.toSet()
}

/** DEC-011: [requiredFields] lists Transfer Report fields the bank needs, e.g. `reference`. */
data class Bank(val id: String, val name: String, val requiredFields: List<String>)

data class CardsResponse(
    val cards: List<Card>,
    val banks: List<Bank>,
    /** `resend_accepted_from` (REQ-DEV-008): the target lost reports it had answered since then, and asks for them again, once for each time. */
    val resendAcceptedFrom: Instant? = null,
)

data class ReportResult(val clientReportId: String, val result: Outcome, val reason: String? = null) {
    /** REQ-DEV-011: every outcome removes the item from the queue. */
    enum class Outcome { ACCEPTED, DUPLICATE, REJECTED }
}

data class HeartbeatRequest(
    /** `0` turns monitoring off (REQ-DEV-022); otherwise 60..86400. */
    val intervalSec: Int,
    val appVersion: String,
    val queueLength: Int,
    val lastSmsAt: Instant?,
)

data class ParserTemplatesResponse(val serverTime: Instant, val items: List<ParserTemplateItem>)

/** [body] is schema v1 JSON, null when [status] is `retired` (REQ-DEV-006: apply by [id]). */
data class ParserTemplateItem(
    val id: String,
    val bankId: String,
    val name: String,
    val version: Int,
    val status: Status,
    val publishedAt: Instant,
    val retiredAt: Instant?,
    val body: String?,
) {
    enum class Status { PUBLISHED, RETIRED }
}

/** REQ-DEV-057: no SMS text, amounts or credentials in [stackTrace] (REQ-OPS-003). */
data class CrashReport(
    val appVersion: String,
    val androidVersion: String,
    val deviceModel: String?,
    val stackTrace: String,
    val happenedAt: Instant,
)
