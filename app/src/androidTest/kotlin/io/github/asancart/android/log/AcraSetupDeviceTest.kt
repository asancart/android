package io.github.asancart.android.log

import android.app.Application
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.asancart.android.BuildConfig
import org.acra.ReportField
import org.acra.builder.ReportBuilder
import org.acra.data.CrashReportDataFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Duration
import java.time.Instant

/**
 * T4.33 on a device: the release ACRA setup collects every field REQ-DEV-057 needs with Android's own
 * collectors (PackageManager, Build, ICU's time format), and the report built from it is complete
 * without any fallback.
 */
@RunWith(AndroidJUnit4::class)
class AcraSetupDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application

    @Test
    fun theReleaseSetupCollectsEveryField() {
        val error = IllegalStateException("device collect card 6037991234565678")
        val data = CrashReportDataFactory(app, AcraSetup.config(debug = false).build())
            .createCrashData(ReportBuilder().exception(error).uncaughtExceptionThread(Thread.currentThread()))
        // Only the fields asked for; ACRA adds IS_SILENT (true or false) to every report.
        assertEquals(AcraSetup.FIELDS.map { it.name }.toSet() + ReportField.IS_SILENT.name, data.toMap().keys)
        for (f in AcraSetup.FIELDS) assertTrue("$f collected", data.getString(f).isNotBlank())
        assertEquals(BuildConfig.VERSION_NAME, data.getString(ReportField.APP_VERSION_NAME))
        assertEquals(Build.VERSION.RELEASE, data.getString(ReportField.ANDROID_VERSION))
        assertEquals(Build.MODEL, data.getString(ReportField.PHONE_MODEL))

        // CrashRedaction, as ACRA runs it before storing the report.
        CrashRedaction().shouldSendReport(app, AcraSetup.config(debug = false).build(), data)
        val trace = data.getString(ReportField.STACK_TRACE)
        assertTrue(trace.startsWith("java.lang.IllegalStateException: device collect card 6037********5678"))
        assertFalse(trace.contains("6037991234565678"))

        val none = CrashDefaults("fallback", "fallback", "fallback")
        val crash = CrashUploader.crashOf({ data.getString(it) }, none, Instant.EPOCH)
        assertEquals(BuildConfig.VERSION_NAME, crash.appVersion)
        assertEquals(Build.VERSION.RELEASE, crash.androidVersion)
        assertEquals(Build.MODEL.trim(), crash.deviceModel)
        assertEquals(trace, crash.stackTrace)
        // ACRA's time parses on Android (offset written with a colon), so it isn't the fallback.
        assertTrue(data.getString(ReportField.USER_CRASH_DATE), Duration.between(crash.happenedAt, Instant.now()).abs() < Duration.ofMinutes(5))
    }
}
