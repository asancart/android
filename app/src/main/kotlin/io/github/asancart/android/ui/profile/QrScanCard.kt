package io.github.asancart.android.ui.profile

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.asancart.android.R
import io.github.asancart.android.core.profile.ApiTarget
import io.github.asancart.android.core.profile.PairingQr
import io.github.asancart.android.ui.components.AcBanner
import io.github.asancart.android.ui.components.AcButton
import io.github.asancart.android.ui.components.ButtonKind
import io.github.asancart.android.ui.components.announced
import io.github.asancart.android.ui.components.findActivity
import io.github.asancart.android.ui.permissions.openAppInfo
import io.github.asancart.android.ui.theme.AcShapes
import io.github.asancart.android.ui.theme.AcTheme
import io.github.asancart.android.ui.theme.Tone

/** What the scan shows. */
enum class ScanState {
    CLOSED,
    OPEN,

    /** The camera permission was refused; the system asks again. */
    DENIED,

    /** Refused for good: only the phone's settings help. */
    LOCKED,

    /** The camera didn't open, or can't show and read at once. */
    FAILED,
}

/** The scan with its permission, asked for when the user taps "scan" and not before (REQ-APP-023). */
@Composable
fun QrScanRoute(target: ApiTarget, enabled: Boolean, camera: QrCamera, onCode: (String) -> Unit) {
    val context = LocalContext.current
    var state by rememberSaveable { mutableStateOf(ScanState.CLOSED) }
    fun granted() = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        state = when {
            ok -> ScanState.OPEN
            context.findActivity()?.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) == false -> ScanState.LOCKED
            else -> ScanState.DENIED
        }
    }
    // Given or taken back in the phone's settings, or an "only this time" that ran out: the scan starts over.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        state = when (state) {
            ScanState.OPEN -> if (granted()) state else ScanState.CLOSED
            ScanState.DENIED, ScanState.LOCKED -> if (granted()) ScanState.CLOSED else state
            else -> state
        }
    }
    LaunchedEffect(enabled) { if (!enabled) state = ScanState.CLOSED }
    QrScanCard(
        // The system may have made the screen again without the permission.
        state = if (state == ScanState.OPEN && !granted()) ScanState.CLOSED else state,
        target = target,
        enabled = enabled,
        camera = camera,
        onScan = { if (granted()) state = ScanState.OPEN else launcher.launch(Manifest.permission.CAMERA) },
        onClose = { state = ScanState.CLOSED },
        onSettings = { context.openAppInfo() },
        // The camera may have found out about the permission first.
        onFailed = { state = if (granted()) ScanState.FAILED else ScanState.CLOSED },
        onCode = {
            state = ScanState.CLOSED
            onCode(it)
        },
    )
}

/** Design screen 3. A QR code that isn't this Profile's pairing code is named, and the camera goes on. */
@Composable
fun QrScanCard(
    state: ScanState,
    target: ApiTarget,
    enabled: Boolean,
    camera: QrCamera,
    onScan: () -> Unit,
    onClose: () -> Unit,
    onSettings: () -> Unit,
    onFailed: () -> Unit,
    onCode: (String) -> Unit,
) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state == ScanState.OPEN) {
            Viewfinder(target, camera, onFailed, onCode)
            AcButton(stringResource(R.string.scan_close), onClose, kind = ButtonKind.TEXT)
            return@Column
        }
        when (state) {
            ScanState.DENIED -> AcBanner(R.drawable.ic_camera, stringResource(R.string.scan_denied), Modifier.announced(), body = stringResource(R.string.scan_denied_body))
            ScanState.LOCKED -> AcBanner(R.drawable.ic_camera, stringResource(R.string.scan_denied), Modifier.announced(), body = stringResource(R.string.scan_locked_body))
            ScanState.FAILED -> AcBanner(R.drawable.ic_camera, stringResource(R.string.scan_failed), Modifier.announced(), body = stringResource(R.string.scan_failed_body))
            else -> Unit
        }
        if (state == ScanState.LOCKED) AcButton(stringResource(R.string.perm_open_settings), onSettings, Modifier.fillMaxWidth(), kind = ButtonKind.TONAL)
        AcButton(stringResource(R.string.scan_button), onScan, Modifier.fillMaxWidth(), icon = R.drawable.ic_camera, enabled = enabled)
    }
}

@Composable
private fun Viewfinder(target: ApiTarget, camera: QrCamera, onFailed: () -> Unit, onCode: (String) -> Unit) {
    val c = AcTheme.colors
    var wrong by remember { mutableStateOf<PairingQr.Result?>(null) }
    var done by remember { mutableStateOf(false) }
    val about = stringResource(R.string.scan_about)
    // On a small phone the picture ends below the edge, and the message under it starts there.
    val picture = remember { BringIntoViewRequester() }
    val message = remember { BringIntoViewRequester() }
    LaunchedEffect(Unit) { picture.show() }
    LaunchedEffect(wrong) { if (wrong != null) message.show() }
    Box(
        Modifier.bringIntoViewRequester(picture).widthIn(max = 320.dp).fillMaxWidth().aspectRatio(1f).clip(AcShapes.lg).background(c.surface2).semantics { contentDescription = about },
    ) {
        camera(
            Modifier.fillMaxSize(),
            { text ->
                // The camera gives the same code again until it is closed: used once.
                if (!done) when (val read = PairingQr.parse(text, target)) {
                    is PairingQr.Code -> {
                        done = true
                        onCode(read.code)
                    }
                    else -> wrong = read
                }
            },
            onFailed,
        )
        Corners(c.primary)
    }
    val hint = when (val w = wrong) {
        is PairingQr.OtherService -> stringResource(R.string.scan_other_service, "\u2066${w.host}\u2069", "\u2066${target.host}\u2069")
        PairingQr.Newer -> stringResource(R.string.scan_newer)
        PairingQr.NotPairing -> stringResource(R.string.scan_not_pairing)
        else -> null
    }
    if (hint == null) {
        Text(stringResource(R.string.scan_hint), style = AcTheme.type.small, color = c.muted, textAlign = TextAlign.Center)
    } else {
        AcBanner(R.drawable.ic_info, stringResource(R.string.scan_wrong), Modifier.bringIntoViewRequester(message).announced(), tone = Tone.WARN, body = hint)
    }
}

/** Scrolls only as far as needed; not at all when it is in view. A new part of the screen has its place after one frame. */
private suspend fun BringIntoViewRequester.show() {
    withFrameNanos { }
    bringIntoView()
}

/** `.vf .frame`: the four corners the code goes between. */
@Composable
private fun Corners(color: Color) = Canvas(Modifier.fillMaxSize()) {
    val inset = size.width * 0.15f
    val arm = 34.dp.toPx()
    val stroke = 4.dp.toPx()
    for (x in listOf(inset to 1f, size.width - inset to -1f)) for (y in listOf(inset to 1f, size.height - inset to -1f)) {
        drawLine(color, Offset(x.first, y.first), Offset(x.first + arm * x.second, y.first), stroke, StrokeCap.Round)
        drawLine(color, Offset(x.first, y.first), Offset(x.first, y.first + arm * y.second), stroke, StrokeCap.Round)
    }
}
