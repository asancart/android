package io.github.asancart.android.ui.profile

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import io.github.asancart.android.core.profile.QrDecoder

/**
 * Shows the camera and reads QR codes from it: [onText] gets the text of every picture that has one, [onFailed] says
 * that no camera could be opened, or not one that can be read from. Both are called on the main thread. A test puts its own in place of [PhoneCamera].
 */
typealias QrCamera = @Composable (modifier: Modifier, onText: (String) -> Unit, onFailed: () -> Unit) -> Unit

/** The phone's camera, open only while the screen is in front. No picture is kept or leaves the phone. */
val PhoneCamera: QrCamera = { modifier, onText, onFailed ->
    val context = LocalContext.current
    val text by rememberUpdatedState(onText)
    val failed by rememberUpdatedState(onFailed)
    val view = remember(context) { TextureView(context) }
    LifecycleResumeEffect(view, lifecycleOwner = LocalLifecycleOwner.current) {
        val scan = QrScan(context, view, { text(it) }, { failed() })
        scan.start()
        onPauseOrDispose { scan.stop() }
    }
    AndroidView({ view }, modifier)
}

internal fun Context.hasCamera(): Boolean = packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)

/** One time that the camera is open. [start] and [stop] are called on the main thread, once each. */
private class QrScan(private val context: Context, private val view: TextureView, private val onText: (String) -> Unit, private val onFailed: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("qr-scan").apply { start() }
    private val worker = Handler(thread.looper)
    private val decoder = QrDecoder()

    // Main thread only.
    private var stopped = false

    /** The camera was asked for and hasn't answered: [thread] stays until it can be closed. */
    @Volatile
    private var asked = false

    // Worker thread only.
    private var closed = false
    private var device: CameraDevice? = null
    private var reader: ImageReader? = null
    private var shown: Surface? = null
    private var luma = ByteArray(0)

    /** What is left to try when the camera refuses a size for the two streams together. */
    private var smaller: List<Size> = emptyList()

    fun start() {
        val texture = view.surfaceTexture
        if (texture != null) open(texture)
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) = open(surface)

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = fit()

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }
    }

    fun stop() {
        stopped = true
        view.surfaceTextureListener = null
        worker.post {
            closed = true
            device?.close()
            reader?.close()
            shown?.release()
            if (!asked) thread.quitSafely()
        }
    }

    @Volatile
    private var size: Size? = null
    private var sensor = 90

    private fun open(texture: SurfaceTexture) {
        if (stopped || size != null) return
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            val all = manager.cameraIdList.map { it to manager.getCameraCharacteristics(it) }
            // The back camera; a tablet may only have one in front.
            val (id, about) = all.firstOrNull { it.second[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_BACK } ?: all.first()
            val map = checkNotNull(about[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP])
            val screen = view.display.mode.let { Size(it.physicalWidth, it.physicalHeight) }
            val sizes = scanSizes(map.getOutputSizes(SurfaceTexture::class.java).toList(), map.getOutputSizes(ImageFormat.YUV_420_888).toList(), screen)
            size = sizes.first()
            smaller = sizes.drop(1)
            sensor = about[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90
            fit()
            val focus = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE.takeIf { it in (about[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES] ?: IntArray(0)) }
            open(manager, id, texture, focus)
        } catch (e: Exception) {
            asked = false
            // CameraAccessException, a camera in use, or one whose driver answers nonsense.
            failed()
        }
    }

    @SuppressLint("MissingPermission") // The screen shows the camera only with the permission; without it this throws, and that is caught.
    private fun open(manager: CameraManager, id: String, texture: SurfaceTexture, focus: Int?) {
        asked = true
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (closed) return end(camera)
                device = camera
                asked = false
                show(camera, texture, focus)
            }

            override fun onDisconnected(camera: CameraDevice) {
                end(camera)
                failed()
            }

            override fun onError(camera: CameraDevice, error: Int) {
                end(camera)
                // Some cameras break on a size they can't do, where others refuse it.
                if (closed || error != ERROR_CAMERA_DEVICE || !shrink()) return failed()
                try {
                    open(manager, id, texture, focus)
                } catch (e: Exception) {
                    asked = false
                    failed()
                }
            }
        }, worker)
    }

    /** Asks for the preview and the pictures to read, both in [size]; in the next smaller one when that is refused. */
    private fun show(camera: CameraDevice, texture: SurfaceTexture, focus: Int?) {
        fun refused() {
            if (closed) return
            if (shrink()) show(camera, texture, focus) else failed()
        }
        try {
            val now = size!!
            reader?.close()
            shown?.release()
            texture.setDefaultBufferSize(now.width, now.height)
            val preview = Surface(texture).also { shown = it }
            val pictures = ImageReader.newInstance(now.width, now.height, ImageFormat.YUV_420_888, 2).also { reader = it }
            pictures.setOnImageAvailableListener(::read, worker)
            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(preview)
                addTarget(pictures.surface)
                if (focus != null) set(CaptureRequest.CONTROL_AF_MODE, focus)
            }.build()
            @Suppress("DEPRECATION") // Its successor needs API 28.
            camera.createCaptureSession(listOf(preview, pictures.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (closed) return
                    try {
                        session.setRepeatingRequest(request, null, worker)
                    } catch (e: Exception) {
                        refused()
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) = refused()
            }, worker)
        } catch (e: Exception) {
            refused()
        }
    }

    /** False: no smaller size is left. */
    private fun shrink(): Boolean {
        size = smaller.firstOrNull() ?: return false
        smaller = smaller.drop(1)
        main.post { if (!stopped) fit() }
        return true
    }

    private fun end(camera: CameraDevice) {
        asked = false
        camera.close()
        if (closed) thread.quitSafely()
    }

    private fun read(reader: ImageReader) {
        if (closed) return
        val text = try {
            reader.acquireLatestImage()?.use { image ->
                val y = image.planes[0]
                if (luma.size != y.buffer.remaining()) luma = ByteArray(y.buffer.remaining())
                y.buffer.get(luma)
                decoder.decode(luma, y.rowStride, image.width, image.height)
            }
        } catch (e: IllegalStateException) {
            null // The picture was taken back while the camera closes.
        }
        if (text != null) main.post { if (!stopped) onText(text) }
    }

    private fun failed() {
        main.post { if (!stopped) onFailed() }
    }

    /** Fills the view with the middle of the picture, upright: a TextureView by itself stretches it, and turns it only for an upright phone. */
    private fun fit() {
        val size = size ?: return
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        if (w <= 0 || h <= 0) return
        val turns = view.display?.rotation ?: Surface.ROTATION_0
        val (pw, ph) = if (sensor % 180 == 0) size.width to size.height else size.height to size.width
        val (sw, sh) = if (turns % 2 == 0) pw to ph else ph to pw
        val scale = maxOf(w / sw, h / sh)
        view.setTransform(Matrix().apply {
            setScale(pw * scale / w, ph * scale / h, w / 2, h / 2)
            postRotate(-90f * turns, w / 2, h / 2)
        })
    }
}

/**
 * The sizes to ask for, one after the other, for the preview and the pictures together. Every camera has to offer
 * the two at once up to the size of the screen, and 1920x1080 at most ("preview" in Android's table of guaranteed
 * streams), which is sharp enough for a code and quick to read on a slow phone; a larger one is often refused.
 */
internal fun scanSizes(preview: List<Size>, pictures: List<Size>, screen: Size): List<Size> {
    val both = preview.filter { it in pictures }.sortedByDescending { it.width * it.height }
    val long = minOf(1920, maxOf(screen.width, screen.height))
    val short = minOf(1080, minOf(screen.width, screen.height))
    fun largest(w: Int, h: Int) = both.firstOrNull { it.width <= w && it.height <= h }
    return listOfNotNull(largest(long, short), largest(minOf(long, 1280), minOf(short, 720)), largest(640, 480)).distinct().ifEmpty { both.takeLast(1) }
}
