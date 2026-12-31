package io.github.asancart.android

import io.github.asancart.android.capture.InboxMark
import io.github.asancart.android.capture.InboxSms
import io.github.asancart.android.capture.InboxSource
import io.github.asancart.android.core.deviceapi.DeviceApi
import io.github.asancart.android.core.deviceapi.StubDeviceApi
import io.github.asancart.android.core.profile.InMemoryCredentialStore
import java.time.Instant

/**
 * The app under Robolectric (robolectric.properties): every target answers from one in-memory
 * [StubDeviceApi], and credentials stay in memory, as the JVM has no Android Keystore.
 */
open class TestApp : AsancartApp() {
    val deviceApi = StubDeviceApi()

    /** What the app's calls reach; a test puts its own in front. */
    @Volatile
    var api: DeviceApi = deviceApi

    /** The app asks for Parser Templates through the client it made at its start. */
    private val atStart = object : DeviceApi by deviceApi {
        override suspend fun parserTemplates(since: Instant?) = api.parserTemplates(since)
    }

    /** The phone's SMS inbox; null: it can't be read. */
    @Volatile
    var inbox: List<InboxSms>? = null

    private val inboxSource = object : InboxSource {
        override fun readSince(mark: InboxMark) =
            inbox.orEmpty().filter { it.dateMillis > mark.dateMillis || mark.lastId?.let { id -> it.id > id } == true }.sortedBy { it.dateMillis }

        override fun lastId() = inbox?.let { rows -> rows.maxOfOrNull { it.id } ?: 0 }
    }

    override fun createContainer(): AppContainer =
        AppContainer(this, deviceApiFor = { _, _ -> if (api === deviceApi) atStart else api }, credentials = InMemoryCredentialStore(), inbox = inboxSource)

    /** Robolectric drives the main looper itself; a nested loop would never return. */
    override fun guardMainThread(handler: Thread.UncaughtExceptionHandler) = Unit
}
