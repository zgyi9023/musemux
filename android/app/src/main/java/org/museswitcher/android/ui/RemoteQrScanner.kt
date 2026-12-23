package org.museswitcher.android.ui

import android.annotation.SuppressLint
import android.content.Context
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
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.atomic.AtomicBoolean

/**
 * QR scanner for the musemux://pair payload: Camera2 preview + ZXing core
 * decoding. Chosen over ML Kit + CameraX to keep the APK small (ZXing core
 * is ~0.5 MB and shrinks well; no Play services dependency). Camera frames
 * are decoded on-device only and never stored or uploaded.
 *
 * Caller must hold CAMERA permission before showing this dialog.
 */
@Composable
fun RemoteQrScannerDialog(
    isEn: Boolean,
    onDismiss: () -> Unit,
    onScanned: (String) -> Unit,
) {
    val context = LocalContext.current
    var errorText by remember { mutableStateOf<String?>(null) }
    val scanner = remember {
        QrCameraScanner(
            context = context,
            onScanned = onScanned,
            onError = { errorText = it },
        )
    }
    DisposableEffect(scanner) {
        onDispose { scanner.stop() }
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
        ) {
            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).also { scanner.attach(it) }
                },
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(240.dp)
                    .border(2.dp, Color.White, RoundedCornerShape(16.dp)),
            )
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    AppLang.bi(
                        isEn,
                        "将 Mac 上的配对二维码放入框内",
                        "Point at the pairing QR code on your Mac",
                    ),
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                errorText?.let { error ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        error,
                        color = Color(0xFFFFB4AB),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Spacer(Modifier.height(14.dp))
                Button(onClick = onDismiss) {
                    Text(AppLang.bi(isEn, "取消扫码", "Cancel"))
                }
            }
        }
    }
}

private class QrCameraScanner(
    private val context: Context,
    private val onScanned: (String) -> Unit,
    private val onError: (String) -> Unit,
) {
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var sensorOrientation: Int = 90
    private var previewWidth: Int = 1280
    private var previewHeight: Int = 720
    private val delivered = AtomicBoolean(false)
    private val decoding = AtomicBoolean(false)
    @Volatile private var stopped = false

    fun attach(textureView: TextureView) {
        textureView.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            configureTransform(textureView, right - left, bottom - top)
        }
        if (textureView.isAvailable) {
            start(textureView)
        } else {
            textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(
                    surface: SurfaceTexture, width: Int, height: Int,
                ) = start(textureView)

                override fun onSurfaceTextureSizeChanged(
                    surface: SurfaceTexture, width: Int, height: Int,
                ) = Unit

                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                    stop()
                    return true
                }

                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun start(textureView: TextureView) {
        if (stopped || camera != null) return
        thread = HandlerThread("musemux-qr").apply { start() }
        handler = Handler(thread!!.looper)
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = try {
            manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull()
        } catch (e: Exception) {
            onError("无法访问相机：${e.message ?: "未知错误"}")
            return
        }
        if (cameraId == null) {
            onError("本机没有可用相机，请改用粘贴配对串")
            return
        }
        val characteristics = manager.getCameraCharacteristics(cameraId)
        sensorOrientation =
            characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val previewSize = chooseSize(characteristics)
        previewWidth = previewSize.first
        previewHeight = previewSize.second
        textureView.surfaceTexture?.setDefaultBufferSize(previewSize.first, previewSize.second)
        configureTransform(textureView, textureView.width, textureView.height)
        val reader = ImageReader.newInstance(
            previewSize.first, previewSize.second, ImageFormat.YUV_420_888, 2,
        )
        imageReader = reader
        reader.setOnImageAvailableListener({ r -> onFrame(r) }, handler)
        try {
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        camera = device
                        createSession(device, textureView, reader)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        device.close()
                        if (camera === device) camera = null
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        device.close()
                        if (camera === device) camera = null
                        if (!stopped) onError("相机打开失败（$error），请改用粘贴配对串")
                    }
                },
                handler,
            )
        } catch (e: Exception) {
            onError("无法打开相机：${e.message ?: "未知错误"}")
        }
    }

    /**
     * Center-crop the preview to the view aspect. The camera HAL already
     * rotates the buffer upright via the SurfaceTexture transform; the
     * TextureView would otherwise stretch the landscape buffer to fill a
     * portrait view.
     */
    private fun configureTransform(textureView: TextureView, viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        val matrix = Matrix()
        val centerX = viewWidth / 2f
        val centerY = viewHeight / 2f
        // Upright content aspect (portrait display of a landscape sensor).
        val contentAspect = previewHeight.toFloat() / previewWidth.toFloat()
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        if (contentAspect > viewAspect) {
            matrix.postScale(contentAspect / viewAspect, 1f, centerX, centerY)
        } else {
            matrix.postScale(1f, viewAspect / contentAspect, centerX, centerY)
        }
        textureView.setTransform(matrix)
    }

    private fun chooseSize(characteristics: CameraCharacteristics): Pair<Int, Int> {
        val map = characteristics.get(
            CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP,
        )
        val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888)
            ?.filter { it.width in 640..1920 && it.height in 480..1440 }
            ?.sortedBy { kotlin.math.abs(it.width - 1280) + kotlin.math.abs(it.height - 720) }
        val best = sizes?.firstOrNull()
        return if (best != null) best.width to best.height else 1280 to 720
    }

    private fun createSession(
        device: CameraDevice,
        textureView: TextureView,
        reader: ImageReader,
    ) {
        if (stopped) return
        val previewSurface = Surface(textureView.surfaceTexture)
        try {
            @Suppress("DEPRECATION")
            device.createCaptureSession(
                listOf(previewSurface, reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(captureSession: CameraCaptureSession) {
                        if (stopped) return
                        session = captureSession
                        val request = device.createCaptureRequest(
                            CameraDevice.TEMPLATE_PREVIEW,
                        ).apply {
                            addTarget(previewSurface)
                            addTarget(reader.surface)
                            set(
                                CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                            )
                        }.build()
                        runCatching {
                            captureSession.setRepeatingRequest(request, null, handler)
                        }
                    }

                    override fun onConfigureFailed(captureSession: CameraCaptureSession) {
                        if (!stopped) onError("相机预览配置失败，请改用粘贴配对串")
                    }
                },
                handler,
            )
        } catch (e: Exception) {
            onError("相机启动失败：${e.message ?: "未知错误"}")
        }
    }

    private fun onFrame(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return
        try {
            if (delivered.get() || !decoding.compareAndSet(false, true)) return
            val plane = image.planes[0]
            val buffer = plane.buffer
            val rowStride = plane.rowStride
            val width = image.width
            val height = image.height
            val yData = ByteArray(rowStride * height)
            buffer.get(yData, 0, minOf(yData.size, buffer.remaining()))
            val hints = mapOf(
                DecodeHintType.TRY_HARDER to true,
                DecodeHintType.POSSIBLE_FORMATS to
                    listOf(com.google.zxing.BarcodeFormat.QR_CODE),
            )
            // Sensor frames are landscape; the QR may be rotated relative
            // to the portrait screen, so try the raw frame and a 90° turn.
            val attempts = listOf(
                Triple(yData, width, height) to rowStride,
                rotate90(yData, width, height, rowStride),
            )
            for ((data, dims) in attempts) {
                val (bytes, w, h) = data
                val source = PlanarYUVLuminanceSource(
                    bytes, dims, h, 0, 0, w, h, false,
                )
                val bitmap = BinaryBitmap(HybridBinarizer(source))
                val result = runCatching {
                    QRCodeReader().decode(bitmap, hints)
                }.getOrNull()
                val text = result?.text?.trim().orEmpty()
                if (text.isNotEmpty() && delivered.compareAndSet(false, true)) {
                    onScanned(text)
                    return
                }
            }
        } catch (_: Exception) {
            // Frame decode failures are expected while aiming; keep scanning.
        } finally {
            decoding.set(false)
            runCatching { image.close() }
        }
    }

    /** Rotate a Y plane 90° clockwise; returns (bytes,w,h) to rowStride. */
    private fun rotate90(
        yData: ByteArray, width: Int, height: Int, rowStride: Int,
    ): Pair<Triple<ByteArray, Int, Int>, Int> {
        val rotated = ByteArray(width * height)
        for (y in 0 until height) {
            val rowOffset = y * rowStride
            for (x in 0 until width) {
                rotated[x * height + (height - 1 - y)] = yData[rowOffset + x]
            }
        }
        return Triple(rotated, height, width) to height
    }

    fun stop() {
        stopped = true
        runCatching { session?.close() }
        session = null
        runCatching { camera?.close() }
        camera = null
        runCatching { imageReader?.close() }
        imageReader = null
        thread?.quitSafely()
        thread = null
        handler = null
    }
}
