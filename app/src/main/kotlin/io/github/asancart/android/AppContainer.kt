package io.github.asancart.android

import android.content.Context
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.asancart.android.capture.AndroidInbox
import io.github.asancart.android.capture.CaptureService
import io.github.asancart.android.capture.CaptureStore
import io.github.asancart.android.capture.InboxSource
import io.github.asancart.android.capture.SmsPermissions
import io.github.asancart.android.core.deviceapi.DeviceApi
import io.github.asancart.android.core.deviceapi.HttpDeviceApi
import io.github.asancart.android.core.profile.ApiTarget
import io.github.asancart.android.core.profile.BindingEditor
import io.github.asancart.android.core.profile.CredentialStore
import io.github.asancart.android.core.profile.JsonFileProfileRepository
import io.github.asancart.android.core.profile.ProfileConnections
import io.github.asancart.android.core.profile.ProfileRepository
import io.github.asancart.android.core.profile.ProfileTasks
import io.github.asancart.android.log.AppLog
import io.github.asancart.android.log.CrashReportPrefs
import io.github.asancart.android.log.FileLog
import io.github.asancart.android.profile.KeystoreCredentialStore
import io.github.asancart.android.profile.PrefsPairJournal
import io.github.asancart.android.sending.AndroidDeviceClock
import io.github.asancart.android.sending.RevokeNotifier
import io.github.asancart.android.sending.SendJobs
import io.github.asancart.android.sending.SendingService
import io.github.asancart.android.settings.SettingsStore
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

/**
 * Hand-wired dependencies for the whole app; one instance per process. [deviceApiFor] gives a
 * target's Device API with a credential or none; the app uses [HttpDeviceApi], tests a stand-in.
 */
class AppContainer(
    context: Context,
    deviceApiFor: ((ApiTarget, String?) -> DeviceApi)? = null,
    credentials: CredentialStore? = null,
    sendJobs: SendJobs? = null,
    inbox: InboxSource? = null,
) {
    private val app = context.applicationContext

    val settings = SettingsStore(app.getSharedPreferences("settings", Context.MODE_PRIVATE))

    /** REQ-OPS-010: 5 × 1 MB in app-private storage. */
    val fileLog = FileLog(File(app.filesDir, "logs"), env = if (BuildConfig.DEBUG) "debug" else "release")

    val log: AppLog = AppLog.app(fileLog, BuildConfig.DEBUG)

    /** The Platform address is a build setting (app/build.gradle.kts, REQ-APP-022), never written in code. */
    val platform = ApiTarget.platform(BuildConfig.PLATFORM_API_BASE_URL)

    /** Profiles on disk (REQ-APP-020); the Platform target always takes this build's address. */
    private val profileFile = JsonFileProfileRepository(
        File(app.filesDir, "profiles.json"),
        platform,
        onUnreadable = { e -> log.error("profiles_unreadable", e) },
    )
    val profiles: ProfileRepository = profileFile

    /** Device credentials, encrypted with a Keystore key (T4.3). */
    val credentials: CredentialStore = credentials ?: KeystoreCredentialStore.of(app)

    val deviceApiFor: (ApiTarget, String?) -> DeviceApi = deviceApiFor ?: { target, credential -> HttpDeviceApi(target.baseUrl, credential, USER_AGENT) }

    val smsPermissions = SmsPermissions(app)

    /** REQ-OPS-013 opt-ins. */
    val crashReports = CrashReportPrefs.of(app)

    /**
     * SMS capture: receiver, inbox re-scan, unparsed list, outgoing queue (REQ-APP-010..017). The
     * official Parser Templates come from the Platform (REQ-DEV-004, no credential).
     */
    val captureStore = CaptureStore(app, shopOf = { id -> profileFile.profiles.value.firstOrNull { it.id == id }?.connection?.shop?.id })

    val capture = CaptureService(captureStore, profiles, inbox ?: AndroidInbox(app, smsPermissions), this.deviceApiFor(platform, null), log)

    /** Saves and deletes Card Bindings by their rules (T4.23). */
    val bindings = BindingEditor(profiles, captureStore::templates) { name, fields -> log.info(name, *fields) }

    /** Pair, Cards refresh, revoked state and removal with Unpair (T4.3). */
    val connections: ProfileConnections = ProfileConnections(
        profiles = profiles,
        credentials = this.credentials,
        apiFor = this.deviceApiFor,
        appVersion = BuildConfig.VERSION_NAME,
        defaultProfileName = { app.getString(R.string.profile_default_name) },
        onRemoved = { id ->
            capture.forgetProfile(id)
            crashReports.forget(id)
        },
        // The opt-in holds the address it was given for; the new target's credential must not go there.
        onTargetChanging = { id -> crashReports.forget(id) },
        events = { name, fields -> log.info(name, *fields) },
        onCards = { id, shop, resendFrom -> sending.cardsAnswered(id, shop, resendFrom) },
    )

    /** Pair, Cards refresh and removal for the Profile screens (T4.22); they outlive a screen. */
    val profileTasks = ProfileTasks(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> log.error("profile_task_failed", e) }),
        profiles = profiles,
        connections = connections,
        journal = PrefsPairJournal.of(app),
        events = { name, fields -> log.info(name, *fields) },
        beforePair = { p ->
            try {
                p.connection?.let { captureStore.noteShop(p.id, it.shop) }
                true
            } catch (e: RuntimeException) {
                log.error("shops_not_noted", e)
                false
            }
        },
    )

    private val revokeNotifier = RevokeNotifier(app)

    private val deviceClock = AndroidDeviceClock(app)

    /** The JobScheduler jobs that wake the app to send (T4.4). */
    val sendJobs: SendJobs = sendJobs ?: SendJobs(app, deviceClock)

    /** The outgoing queues and heartbeats (T4.4, REQ-APP-013, REQ-APP-004, REQ-APP-028). */
    val sending = SendingService(
        store = captureStore,
        profiles = profiles,
        connections = connections,
        jobs = this.sendJobs,
        log = log,
        appVersion = BuildConfig.VERSION_NAME,
        onQueueChanged = { capture.refreshQueueSizes() },
        onRevoked = revokeNotifier::notify,
        onRevokedNow = revokeNotifier::keepOnly,
        clock = deviceClock,
    )

    init {
        capture.queueing = sending::queueing
        capture.onQueued = { sending.kick() }
        // REQ-APP-021: the app never opens empty; the first launch already has its default Profile.
        val profile = profiles.ensureDefaultProfile(app.getString(R.string.profile_default_name))
        log.info("profile_ready", "profile_id" to profile.id)
    }

    companion object {
        /** Sent with every Device API call. */
        const val USER_AGENT = "Asancart-Android/" + BuildConfig.VERSION_NAME
    }
}

val LocalAppContainer = staticCompositionLocalOf<AppContainer> { error("AppContainer not provided") }
