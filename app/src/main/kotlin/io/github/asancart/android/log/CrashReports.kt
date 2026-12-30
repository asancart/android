package io.github.asancart.android.log

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import io.github.asancart.android.AppContainer
import io.github.asancart.android.BuildConfig
import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.CrashReport
import io.github.asancart.android.core.deviceapi.DeviceApi
import io.github.asancart.android.core.deviceapi.HttpDeviceApi
import io.github.asancart.android.core.profile.CredentialStore
import io.github.asancart.android.profile.KeystoreCredentialStore
import kotlinx.coroutines.runBlocking
import org.acra.ReportField
import org.acra.config.CoreConfiguration
import org.acra.config.ReportingAdministrator
import org.acra.data.CrashReportData
import org.acra.sender.ReportSender
import org.acra.sender.ReportSenderException
import org.acra.sender.ReportSenderFactory
import java.io.File
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime

/**
 * Who gets crash reports (REQ-OPS-013): only Profiles whose user turned it on. Default off for
 * custom targets; the Asancart Profile is asked once (my call in the docs). Kept in its own
 * preferences file, because ACRA sends from its own process.
 */
// commit(), not apply(): ACRA reads these from its own process right after a crash.
@SuppressLint("ApplySharedPref")
class CrashReportPrefs(private val prefs: SharedPreferences) {
    /** Opted-in Profile id → its target base URL. */
    fun optedIn(): Map<String, String> = prefs.all.filterKeys { it.startsWith(PREFIX) }
        .mapNotNull { (k, v) -> (v as? String)?.let { k.removePrefix(PREFIX) to it } }
        .toMap()

    fun isOptedIn(profileId: String): Boolean = prefs.contains(PREFIX + profileId)

    fun setOptIn(profileId: String, baseUrl: String, on: Boolean) {
        val e = prefs.edit()
        if (on) e.putString(PREFIX + profileId, baseUrl) else e.remove(PREFIX + profileId)
        e.putBoolean(ASKED, true).commit()
    }

    /** A removed Profile (REQ-APP-040): its opt-in goes; whether the user was asked stays. */
    fun forget(profileId: String) {
        prefs.edit().remove(PREFIX + profileId).commit()
    }

    /** True once the user answered for the Asancart Profile (or set any switch). */
    val asked: Boolean get() = prefs.getBoolean(ASKED, false)

    fun markAsked() {
        prefs.edit().putBoolean(ASKED, true).commit()
    }

    companion object {
        private const val PREFIX = "optin:"
        private const val ASKED = "platform_asked"

        fun of(context: Context) = CrashReportPrefs(context.getSharedPreferences("crash_reports", Context.MODE_PRIVATE))
    }
}

/**
 * Sends one crash to every opted-in Profile's target (`POST /v1/device/crash-reports`,
 * REQ-DEV-057). The stack trace is redacted (REQ-OPS-003) and cut to 64 KB. With no opt-in nothing
 * is sent at all.
 */
class CrashUploader(private val apiFor: (profileId: String, baseUrl: String) -> DeviceApi) {
    /** Number of targets that accepted it; null when every send failed (ACRA keeps it to retry). */
    fun upload(optedIn: Map<String, String>, crash: CrashReport): Int? {
        if (optedIn.isEmpty()) return 0
        var ok = 0
        for ((id, url) in optedIn) {
            if (runBlocking { apiFor(id, url).crashReport(crash) } is ApiResult.Ok) ok++
        }
        return if (ok == 0) null else ok
    }

    companion object {
        /** Each target gets the report with the credential it issued itself, or none (qa-91 S4). */
        fun with(credentials: CredentialStore, apiFor: (baseUrl: String, credential: String?) -> DeviceApi) =
            CrashUploader { id, url -> apiFor(url, credentials.get(id, url)) }

        const val MAX_TRACE_BYTES = 64 * 1024

        /** REQ-DEV-057's single-line fields: at most this many code points. */
        const val MAX_FIELD = 100

        /** Sent when neither ACRA nor the device has a value for a required field (REQ-DEV-057). */
        const val UNKNOWN = "unknown"

        /** Sent as the trace when ACRA collected none, so the crash still arrives (REQ-DEV-057 `required`). */
        const val NO_TRACE = "no stack trace collected"

        /**
         * The report REQ-DEV-057 takes, every required field filled: a value that isn't a valid single-line
         * value ([singleLine]) is missing, and a missing one becomes [UNKNOWN] (device_model: none). The
         * trace is redacted and cut ([redactTrace]); one with no letter or digit left becomes [NO_TRACE].
         */
        fun crash(appVersion: String?, androidVersion: String?, deviceModel: String?, stackTrace: String?, happenedAt: Instant): CrashReport =
            CrashReport(
                appVersion = singleLine(appVersion) ?: UNKNOWN,
                androidVersion = singleLine(androidVersion) ?: UNKNOWN,
                deviceModel = singleLine(deviceModel),
                stackTrace = redactTrace(stackTrace.orEmpty()).takeIf { t -> t.any { it.isLetterOrDigit() } } ?: NO_TRACE,
                happenedAt = happenedAt,
            )

        /**
         * The report from what ACRA collected. ACRA answers `""` for a field it didn't collect and `"N/A"`
         * for one it couldn't read, never null (T4.33), so both are missing here and [defaults] fill them
         * (this device's values, which are what ACRA would have collected).
         */
        fun crashOf(collected: (ReportField) -> String?, defaults: CrashDefaults, now: Instant): CrashReport {
            fun field(f: ReportField) = singleLine(collected(f))
            return crash(
                appVersion = field(ReportField.APP_VERSION_NAME) ?: defaults.appVersion,
                androidVersion = field(ReportField.ANDROID_VERSION) ?: defaults.androidVersion,
                deviceModel = field(ReportField.PHONE_MODEL) ?: defaults.deviceModel,
                stackTrace = collected(ReportField.STACK_TRACE),
                happenedAt = crashDate(collected(ReportField.USER_CRASH_DATE)) ?: now,
            )
        }

        /** REQ-OPS-003: redacted, then cut to [MAX_TRACE_BYTES] of UTF-8 (REQ-DEV-057). */
        fun redactTrace(stackTrace: String): String {
            var trace = LogRedactor.redact(stackTrace)
            while (trace.toByteArray().size > MAX_TRACE_BYTES) trace = trace.dropLast(trace.length / 10 + 1)
            return trace
        }

        /**
         * A value the Platform takes in a single-line field (REQ-DAPI-016, REQ-DEV-057): trimmed, a letter
         * or digit in it, no refused character, cut to [MAX_FIELD] code points. Null otherwise, and for
         * ACRA's `N/A`. A refused value would make the Platform answer 422 for the whole report, which
         * ACRA would then keep sending.
         */
        fun singleLine(value: String?): String? {
            val v = value?.trim { it.isWhitespace() || it.code in ALLOWED_FORMAT } ?: return null
            if (v == ACRA_NOT_AVAILABLE || v.none { it.isLetterOrDigit() }) return null
            var i = 0
            while (i < v.length) {
                val cp = Character.codePointAt(v, i)
                if (!allowed(cp)) return null
                i += Character.charCount(cp)
            }
            val cut = v.codePointCount(0, v.length).coerceAtMost(MAX_FIELD)
            return v.substring(0, v.offsetByCodePoints(0, cut)).trimEnd().takeIf { c -> c.any { it.isLetterOrDigit() } }
        }

        /** ACRA's time (`yyyy-MM-dd'T'HH:mm:ss.SSSZZZZZ`): `+03:30` on Android, `+0330` on a JVM. */
        fun crashDate(value: String?): Instant? = value?.trim()?.takeIf { it.isNotEmpty() }?.let {
            runCatching { OffsetDateTime.parse(it.replace(NO_COLON_OFFSET, "$1:$2")).toInstant() }.getOrNull()
        }

        private const val ACRA_NOT_AVAILABLE = "N/A"

        /** ZWNJ, ZWJ, LRM, RLM, ALM: the format characters REQ-DAPI-016 allows. */
        private val ALLOWED_FORMAT = setOf(0x200C, 0x200D, 0x200E, 0x200F, 0x061C)
        private val NO_COLON_OFFSET = Regex("([+-]\\d\\d)(\\d\\d)$")

        /** REQ-DAPI-016's characters rule for a single-line field. */
        private fun allowed(cp: Int): Boolean = when {
            cp < 0x20 || cp in 0x7F..0x9F -> false
            cp in 0xD800..0xDFFF -> false
            Character.getType(cp) == Character.FORMAT.toInt() -> cp in ALLOWED_FORMAT
            else -> true
        }
    }
}

/** This device's own values, for fields ACRA didn't collect (T4.33). */
data class CrashDefaults(val appVersion: String, val androidVersion: String, val deviceModel: String?) {
    companion object {
        fun ofThisDevice() = CrashDefaults(
            appVersion = BuildConfig.VERSION_NAME,
            androidVersion = Build.VERSION.RELEASE?.takeIf { it.isNotBlank() } ?: "API ${Build.VERSION.SDK_INT}",
            deviceModel = Build.MODEL,
        )
    }
}

/**
 * ACRA's sender, in ACRA's own process: each opted-in Profile's target over HTTP, with that Profile's
 * Device credential, if that target issued it (REQ-DEV-057, qa-91 S4). A Profile not paired yet has none, so its send fails and ACRA keeps
 * the report for a later start; [CrashReportFiles] bounds what is kept. Each report goes out once
 * ([CrashDelivery], T4.35).
 */
class CrashSender(private val context: Context) : ReportSender {
    override fun send(context: Context, errorContent: CrashReportData) {
        val prefs = CrashReportPrefs.of(this.context)
        val collected: (ReportField) -> String? = { errorContent.getString(it) }
        val crash = CrashUploader.crashOf(collected, CrashDefaults.ofThisDevice(), Instant.now())
        val uploader = CrashUploader.with(KeystoreCredentialStore.of(this.context)) { url, credential -> HttpDeviceApi(url, credential, AppContainer.USER_AGENT) }
        val delivered = CrashDelivery(uploader, SentCrashReports.of(this.context)).deliver(CrashDelivery.reportKey(collected), prefs.optedIn(), crash)
        if (!delivered) throw ReportSenderException("no target accepted the crash report")
    }
}

/**
 * Sends each crash report once (T4.35). ACRA can run two send jobs over the same stored reports: it
 * schedules its one send job (JobScheduler id 0) at a crash and at a start that finds reports left, and
 * scheduling it while it runs stops that job, whose thread sends on, while the new job lists the same
 * files (qa-46: every report posted twice within the same millisecond on API 34). A report also goes
 * out again when ACRA's process ends after a target took it but before ACRA deleted its file. So
 * reports are sent one at a time in this process, and one a target already took ([sent]) counts as
 * delivered without being sent again. Only an answer lost on its way back (the target took the
 * report, the phone never heard) can still bring a report twice (REQ-DEV-057).
 */
class CrashDelivery(
    private val uploader: CrashUploader,
    private val sent: SentCrashReports,
    private val clock: () -> Instant = Instant::now,
) {
    /** True when a target has the report (now or before, or no Profile opted in); false to keep it for later. */
    fun deliver(key: String, optedIn: Map<String, String>, crash: CrashReport): Boolean = synchronized(LOCK) {
        if (sent.contains(key)) return true
        val accepted = uploader.upload(optedIn, crash) ?: return false
        if (accepted > 0) sent.add(key, clock())
        true
    }

    companion object {
        /** One per process: ACRA's send jobs all run in its `:acra` process. */
        private val LOCK = Any()

        /**
         * ACRA's report id, the same in every send of one stored report. Without one, the crash time and
         * trace, which are stored with the report too.
         */
        fun reportKey(collected: (ReportField) -> String?): String {
            val id = collected(ReportField.REPORT_ID)?.trim().orEmpty()
            if (id.isNotEmpty() && id != "N/A") return id
            val digest = MessageDigest.getInstance("SHA-256")
                .digest((collected(ReportField.USER_CRASH_DATE).orEmpty() + "\n" + collected(ReportField.STACK_TRACE).orEmpty()).toByteArray())
            return "sha256:" + digest.joinToString("") { "%02x".format(it) }
        }
    }
}

/**
 * The crash reports a target took (T4.35), by [CrashDelivery.reportKey], in ACRA's process: report ids
 * and times only, nothing of the crash. Kept [KEEP] (stored reports live at most
 * [CrashReportFiles.MAX_AGE]) and at most [MAX_ENTRIES].
 */
// commit(): the record must be on disk before ACRA deletes the report file.
@SuppressLint("ApplySharedPref")
class SentCrashReports(private val prefs: SharedPreferences) {
    fun contains(key: String): Boolean = prefs.contains(PREFIX + key)

    fun add(key: String, now: Instant) {
        val entries = prefs.all.filterKeys { it.startsWith(PREFIX) }.mapValues { (it.value as? Long) ?: 0L }
        val cutoff = now.minus(KEEP).toEpochMilli()
        val (old, recent) = entries.entries.partition { it.value < cutoff }
        val surplus = recent.sortedByDescending { it.value }.drop(MAX_ENTRIES - 1)
        val e = prefs.edit()
        (old + surplus).forEach { e.remove(it.key) }
        e.putLong(PREFIX + key, now.toEpochMilli()).commit()
    }

    companion object {
        private const val PREFIX = "sent:"
        val KEEP: Duration = CrashReportFiles.MAX_AGE.plusDays(1)
        const val MAX_ENTRIES = 100

        fun of(context: Context) = SentCrashReports(context.getSharedPreferences("crash_reports_sent", Context.MODE_PRIVATE))
    }
}

class CrashSenderFactory : ReportSenderFactory {
    override fun create(context: Context, config: CoreConfiguration): ReportSender = CrashSender(context.applicationContext)
}

/**
 * Redacts the stack trace as ACRA collects it, before ACRA stores the report in app storage (T4.6 QA
 * note): a report kept while sending fails is already masked on disk (REQ-OPS-003), not only when it
 * is sent. ACRA calls this after collecting and before saving the report file.
 */
class CrashRedaction : ReportingAdministrator {
    override fun shouldSendReport(context: Context, config: CoreConfiguration, crashReportData: CrashReportData): Boolean {
        crashReportData.put(ReportField.STACK_TRACE, CrashUploader.redactTrace(crashReportData.getString(ReportField.STACK_TRACE)))
        return true
    }
}

/**
 * Crash reports ACRA keeps while no target accepts them (T4.6 QA note): at most [MAX_FILES], none older
 * than [MAX_AGE] (my call), pruned on every app start. A report that can't reach any target is not
 * worth keeping for long; the local log has the crash too (REQ-OPS-013).
 */
object CrashReportFiles {
    const val MAX_FILES = 5
    val MAX_AGE: Duration = Duration.ofDays(7)

    /** Deletes reports older than [maxAge], then the oldest beyond [maxFiles]. Returns how many it deleted. */
    fun prune(files: List<File>, now: Instant, maxAge: Duration = MAX_AGE, maxFiles: Int = MAX_FILES): Int {
        val cutoff = now.minus(maxAge).toEpochMilli()
        val (old, recent) = files.filter { it.isFile }.partition { it.lastModified() < cutoff }
        val surplus = recent.sortedByDescending { it.lastModified() }.drop(maxFiles)
        return (old + surplus).count { it.delete() }
    }
}
