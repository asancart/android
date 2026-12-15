package io.github.asancart.android

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import io.github.asancart.android.log.AcraSetup
import io.github.asancart.android.log.CrashReportFiles
import io.github.asancart.android.log.MainThreadCrashGuard
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.acra.ACRA
import org.acra.file.ReportLocator
import java.time.Instant

open class AsancartApp : Application() {
    lateinit var container: AppContainer
        private set

    /** Work that outlives a screen: the Cards refresh on start (REQ-APP-040). Failures are logged. */
    val appScope: CoroutineScope by lazy {
        CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> container.log.error("app_job_failed", e) })
    }

    /** The app's dependencies; tests replace the Device API here. */
    protected open fun createContainer(): AppContainer = AppContainer(this)

    /** Main-thread crashes go to [handler] before Android logs them (qa-40 (c)). Robolectric skips it. */
    protected open fun guardMainThread(handler: Thread.UncaughtExceptionHandler) = MainThreadCrashGuard.install(handler)

    /** REQ-APP-013 "flush when the network returns", while the app runs; the send job covers the rest. */
    protected open fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        try {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    container.sending.onNetworkAvailable()
                }
            })
        } catch (e: RuntimeException) {
            container.log.warn("network_watch_failed", "reason" to e.javaClass.simpleName)
        }
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // REQ-OPS-013: ACRA, no Google services, collecting only AcraSetup.FIELDS. CrashRedaction masks
        // the trace before ACRA stores it; CrashSender sends to opted-in Profiles only. Release builds
        // keep crash traces out of logcat (AcraSetup.install, and MainThreadCrashGuard below).
        AcraSetup.install(this)
    }

    override fun onCreate() {
        super.onCreate()
        // ACRA's sender process needs nothing of the app.
        if (ACRA.isACRASenderServiceProcess()) return
        container = createContainer()
        // The crash goes to the local log first (REQ-OPS-013, masked), then to ACRA.
        val acra = Thread.getDefaultUncaughtExceptionHandler()
        val crash = Thread.UncaughtExceptionHandler { thread, error ->
            container.fileLog.errorNow("crash", error, "thread" to thread.name)
            acra?.uncaughtException(thread, error)
        }
        Thread.setDefaultUncaughtExceptionHandler(crash)
        guardMainThread(crash)
        // REQ-APP-011: every start re-scans the inbox from the last checkpoint.
        container.capture.start()
        // T4.4: queues and heartbeats; when a network comes up, the queues flush (REQ-APP-013).
        container.sending.start()
        watchNetwork()
        appScope.launch {
            // Crash reports no target took stay bounded (T4.6 QA note).
            val stored = ReportLocator(this@AsancartApp)
            val pruned = CrashReportFiles.prune(stored.approvedReports.toList() + stored.unapprovedReports.toList(), Instant.now())
            if (pruned > 0) container.log.info("crash_reports_pruned", "files" to pruned)
            // A removal cut short leaves no credential behind; then REQ-APP-040's Cards refresh.
            container.connections.dropOrphanCredentials()
            container.connections.refreshAllCards()
        }
    }
}
