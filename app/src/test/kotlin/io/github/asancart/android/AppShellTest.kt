package io.github.asancart.android

import android.Manifest
import android.content.ComponentName
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.view.View
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.asancart.android.ui.theme.ThemeChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The real activity on the JVM. The test JVM runs in English: the app must still be Persian and RTL. */
@RunWith(RobolectricTestRunner::class)
class AppShellTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private fun text(id: Int) = rule.activity.getString(id)

    /** «شروع», which opens the default Profile's setup; the back button leaves it for the tabs. */
    private fun start(leaveSetup: Boolean = true) {
        rule.onNodeWithText(text(R.string.welcome_start)).performClick()
        if (leaveSetup) rule.onNodeWithContentDescription(text(R.string.back)).performClick()
    }

    @Test
    fun firstLaunchShowsWelcomeThenSetupOfTheDefaultProfileThenHome() {
        rule.onNodeWithText(text(R.string.welcome_tagline)).assertIsDisplayed()
        start(leaveSetup = false)
        rule.onNodeWithText(text(R.string.setup_target_title)).assertIsDisplayed()
        // Not asked in the middle of setup.
        rule.onNodeWithText(text(R.string.crash_prompt_title)).assertDoesNotExist()
        (rule.activity.application as AsancartApp).container.crashReports.markAsked()
        rule.onNodeWithContentDescription(text(R.string.back)).performClick()

        // REQ-APP-021: the app never opens empty.
        rule.onNodeWithText(text(R.string.profile_default_name)).assertIsDisplayed()
        rule.onNodeWithText(text(R.string.profile_setup_unfinished)).assertIsDisplayed()
        assertTrue((rule.activity.application as AsancartApp).container.settings.firstRunDone.value)
    }

    @Test
    fun layoutIsRightToLeftInPersian() {
        val config = rule.activity.resources.configuration
        assertEquals("fa", config.locales[0].language)
        assertEquals(View.LAYOUT_DIRECTION_RTL, config.layoutDirection)
        assertTrue(rule.activity.applicationInfo.flags and ApplicationInfo.FLAG_SUPPORTS_RTL != 0)
    }

    @Test
    fun themeChoiceIsKept() {
        (rule.activity.application as AsancartApp).container.crashReports.markAsked()
        start()
        rule.onNodeWithText(text(R.string.nav_settings)).performClick()
        rule.onNodeWithText(text(R.string.theme_dark)).performClick()

        assertEquals(ThemeChoice.DARK, (rule.activity.application as AsancartApp).container.settings.theme.value)
    }

    @Test
    fun noStartupInitializerReachesPlayServices() {
        // REQ-APP-041: emoji2's initializer would ask the system font provider (Play Services on most phones).
        val provider = rule.activity.packageManager.getProviderInfo(
            ComponentName(rule.activity, "androidx.startup.InitializationProvider"),
            PackageManager.GET_META_DATA,
        )
        val initializers = provider.metaData?.keySet().orEmpty()
        // This is the real merged manifest: the other library initializers are still in it.
        assertTrue(initializers.toString(), "androidx.lifecycle.ProcessLifecycleInitializer" in initializers)
        assertFalse(initializers.toString(), "androidx.emoji2.text.EmojiCompatInitializer" in initializers)

        // And at runtime, after start-up, EmojiCompat was never configured.
        val emojiCompat = Class.forName("androidx.emoji2.text.EmojiCompat")
        assertFalse(emojiCompat.getMethod("isConfigured").invoke(null) as Boolean)
    }

    @Test
    fun crashReportsAreAskedOnceAndOffUntilYes() {
        val app = rule.activity.application as AsancartApp
        start()
        rule.onNodeWithText(text(R.string.crash_prompt_title)).assertIsDisplayed()
        rule.onNodeWithText(text(R.string.crash_prompt_no)).performClick()
        rule.onNodeWithText(text(R.string.crash_prompt_title)).assertDoesNotExist()
        assertTrue(app.container.crashReports.asked)
        assertTrue(app.container.crashReports.optedIn().isEmpty())

        // Settings → Logs turns it on for the Profile (REQ-OPS-013).
        rule.onNodeWithText(text(R.string.nav_settings)).performClick()
        rule.onNodeWithText(text(R.string.settings_logs)).performScrollTo().performClick()
        rule.onNodeWithContentDescription(rule.activity.getString(R.string.logs_crash_switch, text(R.string.profile_default_name))).performClick()
        assertEquals(setOf(app.container.profiles.profiles.value.single().id), app.container.crashReports.optedIn().keys)
    }

    @Test
    fun manifestAsksForSmsAndInternetOnly() {
        val pm = rule.activity.packageManager
        val info = pm.getPackageInfo(rule.activity.packageName, PackageManager.GET_PERMISSIONS or PackageManager.GET_RECEIVERS)
        val requested = info.requestedPermissions.orEmpty().toSet()
        // REQ-APP-010, REQ-APP-011: capture. The Device API (T4.3) needs INTERNET; never SEND_SMS (REQ-APP-031).
        assertTrue(Manifest.permission.RECEIVE_SMS in requested)
        assertTrue(Manifest.permission.READ_SMS in requested)
        assertTrue(Manifest.permission.INTERNET in requested)
        assertFalse(Manifest.permission.SEND_SMS in requested)
        // Only the system can deliver SMS_RECEIVED to the receiver.
        val receiver = info.receivers.orEmpty().single { it.name.endsWith(".capture.SmsReceiver") }
        assertEquals(Manifest.permission.BROADCAST_SMS, receiver.permission)
        assertTrue(receiver.exported)
    }
}
