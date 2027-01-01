package io.github.asancart.android.ui.profile

import android.Manifest
import android.content.pm.PackageManager
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import io.github.asancart.android.AsancartApp
import io.github.asancart.android.LocalAppContainer
import io.github.asancart.android.R
import io.github.asancart.android.TestApp
import io.github.asancart.android.core.deviceapi.DeviceApi
import io.github.asancart.android.core.deviceapi.PairRequest
import io.github.asancart.android.core.deviceapi.StubDeviceApi
import io.github.asancart.android.ui.theme.AsancartTheme
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.math.roundToInt

/** T4.21: pairing by the dashboard's QR code (REQ-APP-023). The camera is a stand-in; PairingQrTest reads real pictures. */
@RunWith(RobolectricTestRunner::class)
class QrScanTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val app get() = RuntimeEnvironment.getApplication() as TestApp
    private val container get() = (app as AsancartApp).container
    private val profile get() = container.profiles.profiles.value.first()
    private val pairs = CopyOnWriteArrayList<PairRequest>()
    private var paired = 0
    private var see: ((String) -> Unit)? = null
    private var break_: (() -> Unit)? = null
    private val camera: QrCamera = { modifier, onText, onFailed ->
        see = onText
        break_ = onFailed
        Box(modifier)
    }

    private fun text(id: Int, vararg args: Any) = rule.activity.getString(id, *args)

    private fun await(id: Int, vararg args: Any) = rule.waitUntil(10_000) { shown(id, *args) }

    private fun shown(id: Int, vararg args: Any) = rule.onAllNodesWithText(text(id, *args)).fetchSemanticsNodes().isNotEmpty()

    private fun tap(id: Int) {
        await(id)
        val n = rule.onNodeWithText(text(id))
        // The button at the foot of the screen doesn't scroll.
        runCatching { n.performScrollTo() }
        n.performClick()
    }

    private fun payload(url: String = profile.target.baseUrl, v: Int = 1) = """{"v":$v,"url":"$url","code":"${StubDeviceApi.SAMPLE_PAIRING_CODE}","cards":[]}"""

    private fun open(granted: Boolean, hasCamera: Boolean = true) {
        app.api = object : DeviceApi by app.deviceApi {
            override suspend fun pair(request: PairRequest) = app.deviceApi.pair(request).also { pairs += request }
        }
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, hasCamera)
        if (granted) shadowOf(app).grantPermissions(Manifest.permission.CAMERA) else shadowOf(app).denyPermissions(Manifest.permission.CAMERA)
        rule.setContent {
            CompositionLocalProvider(LocalAppContainer provides container) {
                val all by container.profiles.profiles.collectAsState()
                AsancartTheme(dark = false) { PairRoute(all.first(), onBack = {}, onPaired = { paired++ }, camera = camera) }
            }
        }
        await(R.string.pair_title)
    }

    private fun answer(granted: Boolean) {
        rule.waitUntil(5_000) { shadowOf(rule.activity).lastRequestedPermission != null }
        val asked = shadowOf(rule.activity).lastRequestedPermission
        assertEquals(listOf(Manifest.permission.CAMERA), asked.requestedPermissions.toList())
        if (granted) shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        @Suppress("DEPRECATION")
        rule.runOnUiThread {
            rule.activity.onRequestPermissionsResult(asked.requestCode, asked.requestedPermissions, intArrayOf(if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED))
        }
    }

    @Test
    fun theScannedCodePairsAtOnceAndOnce() {
        open(granted = true)
        assertNull("the camera is closed until the user asks", see)
        tap(R.string.scan_button)
        await(R.string.scan_hint)
        rule.runOnUiThread { repeat(3) { see!!(payload()) } }
        rule.waitUntil(10_000) { paired == 1 }
        assertEquals(StubDeviceApi.SAMPLE_PAIRING_CODE, pairs.single().pairingCode)
        assertTrue(profile.paired)
        assertFalse("the camera is closed", shown(R.string.scan_hint))
    }

    @Test
    fun thePermissionIsAskedForAtTheScanOnly() {
        open(granted = false)
        rule.waitForIdle()
        assertNull(shadowOf(rule.activity).lastRequestedPermission)
        tap(R.string.scan_button)
        answer(granted = true)
        await(R.string.scan_hint)
    }

    @Test
    fun withoutThePermissionTheCodeCanBeTyped() {
        open(granted = false)
        tap(R.string.scan_button)
        answer(granted = false)
        await(R.string.scan_denied)
        // Robolectric's activity gives no rationale, as after "don't ask again".
        await(R.string.scan_locked_body)
        assertTrue(shown(R.string.perm_open_settings))
        val field = rule.onNodeWithContentDescription(text(R.string.pair_code))
        field.performScrollTo().performTextClearance()
        field.performTextInput(StubDeviceApi.SAMPLE_PAIRING_CODE)
        tap(R.string.pair_button)
        rule.waitUntil(10_000) { paired == 1 }
    }

    @Test
    fun anotherQrCodeIsNamedAndTheCameraGoesOn() {
        open(granted = true)
        tap(R.string.scan_button)
        await(R.string.scan_hint)
        rule.runOnUiThread { see!!("https://asancart.org") }
        await(R.string.scan_not_pairing)
        rule.runOnUiThread { see!!(payload(url = "https://pay.example.com")) }
        await(R.string.scan_other_service, "\u2066pay.example.com\u2069", "\u2066${profile.target.host}\u2069")
        rule.runOnUiThread { see!!(payload(v = 2)) }
        await(R.string.scan_newer)
        assertTrue(pairs.isEmpty())
        rule.runOnUiThread { see!!(payload()) }
        rule.waitUntil(10_000) { paired == 1 }
        assertEquals(1, pairs.size)
    }

    /** How much of it is out of view, in pixels. */
    private fun SemanticsNodeInteraction.hidden() = fetchSemanticsNode().let { it.size.height - it.boundsInRoot.height.roundToInt() }

    private val picture get() = rule.onNodeWithContentDescription(text(R.string.scan_about))
    private val message get() = rule.onNodeWithText(text(R.string.scan_not_pairing))

    /** T4.66. 320 x 533 dp, less the bars of the system, which a test doesn't have. */
    @Test @Config(qualifiers = "fa-rIR-ldrtl-w320dp-h485dp-port-hdpi")
    fun onASmallPhoneThePictureAndThenTheMessageComeIntoView() {
        open(granted = true)
        rule.onNodeWithText(text(R.string.scan_button)).performScrollTo().performClick()
        await(R.string.scan_hint)
        rule.waitUntil(5_000) { picture.hidden() == 0 }
        rule.runOnUiThread { see!!("https://example.org") }
        await(R.string.scan_not_pairing)
        rule.waitUntil(5_000) { message.hidden() == 0 }
    }

    @Test @Config(qualifiers = "fa-rIR-ldrtl-w360dp-h640dp-port-xhdpi")
    fun whereAllOfItFitsNothingMoves() {
        open(granted = true)
        val top = { rule.onNodeWithText(text(R.string.pair_intro_platform_scan)).fetchSemanticsNode().positionInRoot }
        val before = top()
        tap(R.string.scan_button)
        await(R.string.scan_hint)
        rule.waitForIdle()
        rule.runOnUiThread { see!!("https://example.org") }
        await(R.string.scan_not_pairing)
        rule.waitForIdle()
        assertEquals(listOf(0, 0), listOf(picture.hidden(), message.hidden()))
        assertEquals(before, top())
    }

    @Test
    fun aCameraThatDoesNotOpenLeavesTheTypedCode() {
        open(granted = true)
        tap(R.string.scan_button)
        await(R.string.scan_hint)
        rule.runOnUiThread { break_!!() }
        await(R.string.scan_failed)
        assertTrue(shown(R.string.scan_button))
        assertTrue(shown(R.string.pair_button))
        tap(R.string.scan_button)
        await(R.string.scan_hint)
        tap(R.string.scan_close)
        rule.waitUntil(5_000) { !shown(R.string.scan_hint) }
    }

    @Test
    fun theSizeIsOneThatEveryCameraOffersForPreviewAndPicturesTogether() {
        fun sizes(vararg s: String) = s.map(Size::parseSize)
        val all = sizes("4000x3000", "1920x1440", "1920x1080", "1440x1080", "1280x960", "1280x720", "800x600", "640x480", "320x240")
        assertEquals(sizes("1920x1080", "1280x720", "640x480"), scanSizes(all, all, Size(1080, 2400)))
        // A small screen: 1920x1080 for both isn't promised there.
        assertEquals(sizes("1280x720", "640x480"), scanSizes(all, all, Size(720, 1280)))
        assertEquals(sizes("640x480"), scanSizes(all, all, Size(480, 800)))
        assertEquals("one that both streams have", sizes("1440x1080", "640x480"), scanSizes(all, sizes("1440x1080", "640x480", "1920x1088"), Size(1440, 3120)))
        assertEquals("the smallest rather than none", sizes("1600x1200"), scanSizes(sizes("4000x3000", "1600x1200"), all + sizes("1600x1200"), Size(720, 1280)))
        assertEquals(emptyList<Size>(), scanSizes(sizes("640x480"), sizes("320x240"), Size(720, 1280)))
    }

    /** The user goes to the phone's settings and comes back. */
    private fun away(change: () -> Unit) {
        rule.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        change()
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        rule.waitForIdle()
    }

    @Test
    fun thePermissionIsLookedAtAgainWhenTheScreenComesBack() {
        open(granted = true)
        tap(R.string.scan_button)
        await(R.string.scan_hint)
        away {}
        assertTrue(shown(R.string.scan_hint))
        away { shadowOf(app).denyPermissions(Manifest.permission.CAMERA) }
        assertFalse("no camera without the permission", shown(R.string.scan_hint))
        assertFalse("it isn't the camera's fault", shown(R.string.scan_failed))
        tap(R.string.scan_button)
        answer(granted = false)
        await(R.string.scan_denied)
        away { shadowOf(app).grantPermissions(Manifest.permission.CAMERA) }
        assertFalse(shown(R.string.scan_denied))
        tap(R.string.scan_button)
        await(R.string.scan_hint)
    }

    @Test
    fun withoutAUsableNameTheCodeWaits() {
        open(granted = true)
        val name = rule.onNodeWithContentDescription(text(R.string.pair_device_name))
        name.performScrollTo().performTextClearance()
        tap(R.string.scan_button)
        await(R.string.scan_hint)
        rule.runOnUiThread { see!!(payload()) }
        await(R.string.pair_device_name_invalid)
        assertTrue(pairs.isEmpty())
        name.performScrollTo().performTextInput("A1")
        tap(R.string.pair_button)
        rule.waitUntil(10_000) { paired == 1 }
        assertEquals(StubDeviceApi.SAMPLE_PAIRING_CODE, pairs.single().pairingCode)
    }

    @Test
    fun aPhoneWithoutACameraOffersNoScan() {
        open(granted = true, hasCamera = false)
        await(R.string.pair_intro_platform)
        assertFalse(shown(R.string.scan_button))
    }
}
