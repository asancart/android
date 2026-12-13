package io.github.asancart.android.log

import android.app.Application
import io.github.asancart.android.BuildConfig
import org.acra.ACRA
import org.acra.ReportField
import org.acra.collector.PackageManagerCollector
import org.acra.collector.SimpleValuesCollector
import org.acra.collector.StacktraceCollector
import org.acra.collector.TimeCollector
import org.acra.config.CoreConfigurationBuilder
import org.acra.data.StringFormat
import org.acra.log.AndroidLogDelegate
import org.acra.log.HollowLog
import org.acra.plugins.Plugin
import org.acra.plugins.SimplePluginLoader
import org.acra.startup.UnapprovedStartupProcessor

/**
 * The app's ACRA setup (REQ-OPS-013, REQ-DEV-057), one place for [io.github.asancart.android.AsancartApp]
 * and the tests.
 */
object AcraSetup {
    /** Only what REQ-DEV-057 sends, and ACRA's report id: no logcat, no preferences, no device ids. */
    val FIELDS: List<ReportField> = listOf(
        ReportField.REPORT_ID,
        ReportField.APP_VERSION_NAME,
        ReportField.ANDROID_VERSION,
        ReportField.PHONE_MODEL,
        ReportField.STACK_TRACE,
        ReportField.USER_CRASH_DATE,
    )

    /**
     * Every plugin ACRA may load. ACRA loads its own collectors and startup processor through the same
     * loader as ours (ACRA 5.14 `CrashReportDataFactory`: `pluginLoader.loadEnabled(Collector)`), so a
     * collector missing here collects nothing and the report goes out empty (T4.33). Only the
     * collectors of [FIELDS] are listed; a collector collects only the fields in [FIELDS].
     */
    val PLUGINS: List<Class<out Plugin>> = listOf(
        SimpleValuesCollector::class.java, // REPORT_ID, ANDROID_VERSION, PHONE_MODEL
        PackageManagerCollector::class.java, // APP_VERSION_NAME
        StacktraceCollector::class.java, // STACK_TRACE
        TimeCollector::class.java, // USER_CRASH_DATE, also the stored report's file name
        UnapprovedStartupProcessor::class.java, // ACRA's own: a report left unapproved goes out on the next start
        CrashRedaction::class.java,
        CrashSenderFactory::class.java,
    )

    /**
     * Starts ACRA for [app]. A report no target took stays stored and goes out again on the next start
     * (REQ-DEV-057), bounded by [CrashReportFiles]. Release builds write no crash trace to logcat
     * (REQ-OPS-003; T4.6 QA note, qa-40 (c)): ACRA's own log ("ACRA caught ...", with the trace) is off,
     * and ACRA ends the process itself instead of handing the crash to Android's handler. Debug builds
     * keep both, for development. [init] is ACRA's, replaced only in tests.
     */
    fun install(
        app: Application,
        debug: Boolean = BuildConfig.DEBUG,
        init: (Application, CoreConfigurationBuilder) -> Unit = { a, c -> ACRA.init(a, c, true) },
    ) {
        ACRA.log = if (debug) AndroidLogDelegate() else HollowLog()
        init(app, config(debug))
    }

    fun config(debug: Boolean): CoreConfigurationBuilder = CoreConfigurationBuilder()
        .withBuildConfigClass(BuildConfig::class.java)
        .withReportFormat(StringFormat.JSON)
        .withReportContent(FIELDS)
        .withPluginLoader(SimplePluginLoader(*PLUGINS.toTypedArray()))
        .withSendReportsInDevMode(true)
        .withAlsoReportToAndroidFramework(debug)
}
