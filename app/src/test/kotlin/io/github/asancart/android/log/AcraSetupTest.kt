package io.github.asancart.android.log

import android.app.Application
import io.github.asancart.android.BuildConfig
import org.acra.ACRA
import org.acra.ReportField
import org.acra.builder.ReportBuilder
import org.acra.collector.Collector
import org.acra.config.CoreConfiguration
import org.acra.data.CrashReportData
import org.acra.data.CrashReportDataFactory
import org.acra.file.CrashReportPersister
import org.acra.file.ReportLocator
import org.acra.log.AndroidLogDelegate
import org.acra.log.HollowLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.time.Instant

/**
 * T4.33: the app's ACRA setup collects every field REQ-DEV-057 needs. ACRA loads its collectors through
 * the app's plugin loader, so a loader that leaves them out sends empty reports the Platform refuses.
 */
@RunWith(RobolectricTestRunner::class)
class AcraSetupTest {
    private val app: Application = RuntimeEnvironment.getApplication()

    private val secretTrace = "card 6037991234565678 Authorization: Bearer dvc_acrasetuptestAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"

    private fun assertComplete(data: CrashReportData, exception: String) {
        // Only the fields asked for; ACRA adds IS_SILENT (true or false) to every report.
        assertEquals(AcraSetup.FIELDS.map { it.name }.toSet() + ReportField.IS_SILENT.name, data.toMap().keys)
        for (f in AcraSetup.FIELDS) assertTrue("$f collected", data.getString(f).isNotBlank())
        assertEquals(BuildConfig.VERSION_NAME, data.getString(ReportField.APP_VERSION_NAME))
        assertTrue(data.getString(ReportField.STACK_TRACE).startsWith("java.lang.IllegalStateException: $exception"))
        val crash = CrashUploader.crashOf({ data.getString(it) }, CrashDefaults("fallback", "fallback", "fallback"), Instant.EPOCH)
        assertEquals(BuildConfig.VERSION_NAME, crash.appVersion)
        assertEquals(data.getString(ReportField.ANDROID_VERSION), crash.androidVersion)
        assertEquals(data.getString(ReportField.PHONE_MODEL), crash.deviceModel)
        // The crash time is ACRA's, not the fallback. (Robolectric's clock stands still, so no "now" here.)
        val date = data.getString(ReportField.USER_CRASH_DATE)
        assertNotNull(date, CrashUploader.crashDate(date))
        assertEquals(CrashUploader.crashDate(date), crash.happenedAt)
    }

    @Test
    fun everyCollectorTheFieldsNeedLoads() {
        val config: CoreConfiguration = AcraSetup.config(debug = false).build()
        val collectors = config.pluginLoader.loadEnabled(config, Collector::class.java).map { it.javaClass.simpleName }.toSet()
        assertEquals(setOf("SimpleValuesCollector", "PackageManagerCollector", "StacktraceCollector", "TimeCollector"), collectors)
        assertEquals(AcraSetup.FIELDS, config.reportContent)
    }

    @Test
    fun theReleaseSetupCollectsEveryField() {
        val data = CrashReportDataFactory(app, AcraSetup.config(debug = false).build())
            .createCrashData(ReportBuilder().exception(IllegalStateException("collect")).uncaughtExceptionThread(Thread.currentThread()))
        assertComplete(data, "collect")
    }

    /** Through the ACRA the app started: collected, masked and cut by CrashRedaction, then stored. */
    @Test
    fun theAppsAcraStoresAReportWithEveryFieldMaskedAndCut() {
        val locator = ReportLocator(app)
        fun stored(): List<File> = (locator.approvedReports.toList() + locator.unapprovedReports.toList())
        stored().forEach { it.delete() }
        ACRA.errorReporter.handleSilentException(IllegalStateException(secretTrace + "\n" + "x".repeat(100_000)))
        val files = stored()
        assertEquals(1, files.size)
        // Named by the crash time; a report with no time was stored as a hidden ".stacktrace" (qa-43).
        assertFalse(files[0].name, files[0].name.startsWith("."))
        val data = CrashReportPersister().load(files[0])
        assertComplete(data, "card 6037********5678")
        val trace = data.getString(ReportField.STACK_TRACE)
        assertFalse(trace.contains("6037991234565678"))
        assertFalse(trace.contains("dvc_acrasetuptest"))
        assertTrue(trace.toByteArray().size <= CrashUploader.MAX_TRACE_BYTES)
        files.forEach { it.delete() }
    }

    /** qa-43's Q11: release builds keep ACRA's log off and don't hand the crash to Android's handler. */
    @Test
    fun releaseBuildsKeepCrashTracesOutOfLogcat() {
        var config: CoreConfiguration? = null
        try {
            AcraSetup.install(app, debug = false) { _, c -> config = c.build() }
            assertTrue(ACRA.log is HollowLog)
            assertFalse(config!!.alsoReportToAndroidFramework)
            AcraSetup.install(app, debug = true) { _, c -> config = c.build() }
            assertTrue(ACRA.log is AndroidLogDelegate)
            assertTrue(config!!.alsoReportToAndroidFramework)
            assertNotNull(config!!.pluginLoader)
        } finally {
            ACRA.log = AndroidLogDelegate()
        }
    }
}
