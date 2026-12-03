package io.github.asancart.android.core.deviceapi

/**
 * What a Device credential can be (REQ-DEV-030). It goes in `Authorization: Bearer <device_credential>`,
 * so it must be an RFC 6750 `b64token`: one or more of `A-Z a-z 0-9 - . _ ~ + /`, then any number of
 * `=`, and at most [MAX_LENGTH] characters (my call). The Platform's is `dvc_` and 43 base64url
 * characters (`10_security.md` REQ-SEC-002a); another service's may differ (DEC-010).
 *
 * Anything else, such as a line break, tab, space, non-ASCII letter or an empty string, can't be sent
 * in the header (T4.3 QA, qa-40 (b)). A Pair answer carrying one is [ErrorCode.INVALID_RESPONSE] and
 * nothing is stored; a stored value that fails this check is no usable credential
 * ([ApiResult.NoCredential]). Callers never log the value itself.
 */
object DeviceCredential {
    const val MAX_LENGTH = 4096

    private val B64TOKEN = Regex("[A-Za-z0-9._~+/-]+=*")

    fun isValid(value: String?): Boolean = value != null && value.length <= MAX_LENGTH && B64TOKEN.matches(value)
}
