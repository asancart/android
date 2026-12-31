package io.github.asancart.android

import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.DeviceApi
import io.github.asancart.android.core.deviceapi.PairRequest
import io.github.asancart.android.core.deviceapi.PairResponse
import io.github.asancart.android.core.profile.ApiTarget
import io.github.asancart.android.core.profile.InMemoryCredentialStore
import io.github.asancart.android.core.profile.TargetUrl
import io.github.asancart.android.profile.PrefsPairJournal
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** What the app itself wires up around pairing (qa-91 S4): nothing of one service is left for another. */
@RunWith(RobolectricTestRunner::class)
class AppStartTest {
    /** The last process ended between storing the credential and the Profile. */
    class CutShortApp : TestApp() {
        val credentials = InMemoryCredentialStore().apply { put("cut-short", "https://api.example.test", "dev-1", "dvc_cut") }

        override fun createContainer(): AppContainer = AppContainer(this, deviceApiFor = { _, _ -> api }, credentials = credentials)
    }

    @Test
    @Config(application = CutShortApp::class)
    fun aCredentialNoPairedProfileOwnsIsGoneAfterTheStart() {
        val credentials = (RuntimeEnvironment.getApplication() as CutShortApp).credentials
        for (i in 0 until 100) if (credentials.stored("cut-short") != null) Thread.sleep(50)
        assertEquals(null, credentials.stored("cut-short"))
    }

    @Test
    fun anotherServiceEndsTheCrashReportOptIn() = runBlocking<Unit> {
        val container = (RuntimeEnvironment.getApplication() as AsancartApp).container
        val p = container.profiles.ensureDefaultProfile("main")
        container.crashReports.setOptIn(p.id, p.target.baseUrl, true)
        container.connections.setUp(p.id, "renamed", p.target)
        assertTrue(container.crashReports.isOptedIn(p.id))
        container.connections.setUp(p.id, "renamed", ApiTarget.custom(TargetUrl.Valid("https://pay.example.com")))
        assertFalse(container.crashReports.isOptedIn(p.id))
    }

    /** The note about a lost answer must outlive the process, so the app itself keeps it on disk. */
    @Test
    fun theNoteAboutALostAnswerIsOnDisk() {
        val app = RuntimeEnvironment.getApplication() as TestApp
        val tasks = app.container.profileTasks
        val p = app.container.profiles.ensureDefaultProfile("main")
        app.api = object : DeviceApi by app.deviceApi {
            override suspend fun pair(request: PairRequest): ApiResult<PairResponse> = ApiResult.Unreachable("SocketTimeoutException", maybeReceived = true)
        }
        tasks.pair(p.id, "AAAA-BBBB", "Galaxy")
        for (i in 0 until 100) if (tasks.leftovers.value.isEmpty()) Thread.sleep(50)
        assertEquals(p.target.baseUrl, PrefsPairJournal.of(app).all()[p.id]?.left?.service)
    }
}
