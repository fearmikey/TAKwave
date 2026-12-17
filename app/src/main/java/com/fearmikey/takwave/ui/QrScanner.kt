// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.ui

import android.util.Log
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.fearmikey.takwave.core.qr.QrDecoder
import com.fearmikey.takwave.core.qr.ScanResult
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-screen camera preview that reads a team profile QR code. A takwave:// link is handed to
 * [onProfile] (the caller puts it through the same review dialog as a pasted link); any other
 * code shows an error and scanning goes on. The camera runs only while this is shown; frames
 * are decoded on the phone (ZXing, [QrDecoder]) and never stored. Needs the CAMERA permission.
 */
@Composable
internal fun QrScannerDialog(onProfile: (String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val deliver by rememberUpdatedState(onProfile)
    var error by remember { mutableStateOf<String?>(null) }
    var cameraProblem by remember { mutableStateOf<String?>(null) }
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            // A TextureView: inside a Compose dialog a SurfaceView's hole is painted over by the dialog's own background.
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    DisposableEffect(lifecycleOwner) {
        val executor = Executors.newSingleThreadExecutor()
        val done = AtomicBoolean(false)
        var lastRejected: String? = null
        val main = ContextCompat.getMainExecutor(context)
        val future = ProcessCameraProvider.getInstance(context)
        var provider: ProcessCameraProvider? = null
        future.addListener({
            try {
                val p = future.get()
                provider = p
                val selector = when {
                    p.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) -> CameraSelector.DEFAULT_BACK_CAMERA
                    p.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) -> CameraSelector.DEFAULT_FRONT_CAMERA
                    else -> {
                        cameraProblem = "No camera found on this phone. Use Paste or Load from file instead."
                        return@addListener
                    }
                }
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
                            )
                            .build(),
                    )
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(executor) { image ->
                    val text = try {
                        if (done.get()) null else decodeFrame(image)
                    } finally {
                        image.close()
                    }
                    if (text != null) {
                        when (val r = ScanResult.of(text)) {
                            is ScanResult.Profile -> if (done.compareAndSet(false, true)) main.execute { deliver(r.link) }
                            is ScanResult.NotTakwave -> if (text != lastRejected) {
                                lastRejected = text
                                main.execute {
                                    error = "This QR code is not a TAKwave team profile" +
                                        (if (r.preview.isNotEmpty()) ": \"${r.preview}\"" else ".") +
                                        " Scan the code from Share my setup on the other phone."
                                }
                            }
                        }
                    }
                }
                p.unbindAll()
                p.bindToLifecycle(lifecycleOwner, selector, preview, analysis)
            } catch (e: Exception) {
                Log.w(TAG, "camera failed", e)
                cameraProblem = "The camera could not be started (${e.message ?: e.javaClass.simpleName}). Use Paste or Load from file instead."
            }
        }, main)
        onDispose {
            done.set(true)
            provider?.unbindAll()
            executor.shutdown()
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                Row(
                    Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Scan team profile QR code", color = Color.White, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = onDismiss) { Text("Close") }
                }
                Box(Modifier.weight(1f))
                Column(Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.6f)).padding(16.dp)) {
                    val problem = cameraProblem
                    if (problem != null) {
                        Text(problem, color = WarnAmber, style = MaterialTheme.typography.bodyMedium)
                    } else {
                        Text(
                            "Point the camera at the QR code shown by Share my setup on the other phone. " +
                                "You will see what it changes before anything is applied.",
                            color = Color.White,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    error?.let { Text(it, color = WarnAmber, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp)) }
                }
            }
        }
    }
}

/** Copies the frame's Y plane and decodes it. Runs on the analysis thread. */
private fun decodeFrame(image: ImageProxy): String? {
    val plane = image.planes.firstOrNull() ?: return null
    if (plane.pixelStride != 1) return null
    val buffer = plane.buffer
    buffer.rewind()
    val data = ByteArray(buffer.remaining())
    buffer.get(data)
    return QrDecoder.decode(data, plane.rowStride, image.width, image.height)
}

private const val TAG = "TAKwave"
