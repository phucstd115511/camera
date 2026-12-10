package com.magiccam

import android.os.Bundle
import android.view.Window
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.runtime.*
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import com.magiccam.camera.CameraEngine
import com.magiccam.ui.CameraViewModel
import com.magiccam.domain.CameraUiState
import com.magiccam.domain.FocusMode
import com.magiccam.domain.ProcessingState
import com.magiccam.review.ReviewActivity
import com.magiccam.ui.theme.ZoomForgeTheme

class MainActivity : ComponentActivity() {

    // Application-scoped: the ViewModel outlives config changes, so holding an
    // Activity here would leak it. The engine only needs cacheDir/assets.
    private val engine by lazy { CameraEngine(applicationContext) }
    private var cameraPermission: androidx.activity.result.ActivityResultLauncher<String>? = null

    private fun hasCameraPermission(): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.CAMERA
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Immersive via WindowInsetsControllerCompat: android.view
        // .WindowInsetsController is an interface with no public constructor,
        // so the platform call does not compile. The compat wrapper also
        // behaves correctly on Android 15+ where edge-to-edge is enforced.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        // CAMERA is a runtime permission: without asking, cameraIdList() and
        // openCamera() throw SecurityException on every modern Android.
        cameraPermission = registerForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) engine.discoverCameras()
            else engine.reportError("Camera permission denied")
        }
        if (!hasCameraPermission()) {
            cameraPermission?.launch(android.Manifest.permission.CAMERA)
        }

        setContent {
            ZoomForgeTheme {
                val vm: CameraViewModel by viewModels { CameraViewModel.Factory(engine) }
                val state by vm.ui.collectAsState()
                val capture by vm.capture.collectAsState()

                // Open Review once per finished capture.
                LaunchedEffect(capture) {
                    val result = capture ?: return@LaunchedEffect
                    if (result.sourcePath.isBlank() && result.enhancedPath.isBlank()) {
                        vm.consumeCapture()
                        return@LaunchedEffect
                    }
                    vm.consumeCapture()
                    startActivity(
                        android.content.Intent(this@MainActivity, ReviewActivity::class.java)
                            .putExtra(ReviewActivity.EXTRA_RESULT, result)
                    )
                }

                ViewfinderContent(state = state, vm = vm, onCapture = { vm.captureBurst() })

                // The user may grant the permission from Settings and come
                // back; retry discovery on every resume until it succeeds.
                LaunchedEffect(state.availableCameras.size, state.lastError) {
                    if (state.availableCameras.isEmpty() && hasCameraPermission()) {
                        vm.discoverCameras()
                    }
                }
            }
        }
    }
}

@Composable
private fun ViewfinderContent(
    state: CameraUiState,
    vm: CameraViewModel,
    onCapture: () -> Unit
) {
    val engine = vm.engine ?: return

    Box(modifier = Modifier.fillMaxSize()) {
        AndroidView(
            factory = { ctx ->
                android.view.TextureView(ctx).apply {
                    // The surface only exists once the texture is available;
                    // TextureView.surface is not public on all API levels.
                    surfaceTextureListener = object : android.view.TextureView.SurfaceTextureListener {
                        // One Surface per SurfaceTexture. Wrapping on every
                        // callback would hand the engine a fresh window each
                        // time and leak the previous one.
                        override fun onSurfaceTextureAvailable(
                            st: android.graphics.SurfaceTexture, w: Int, h: Int
                        ) { engine.attachSurface(android.view.Surface(st)) }
                        override fun onSurfaceTextureSizeChanged(
                            st: android.graphics.SurfaceTexture, w: Int, h: Int
                        ) {}
                        override fun onSurfaceTextureDestroyed(
                            st: android.graphics.SurfaceTexture
                        ): Boolean { engine.detachSurface(); return true }
                        override fun onSurfaceTextureUpdated(st: android.graphics.SurfaceTexture) {}
                    }
                }
            },
            modifier = Modifier.fillMaxSize(),
            // The SurfaceTextureListener in factory() is the only reliable
            // hook: wrapping the texture on every recompose would leak a
            // Surface per frame.
        )

        FocusGridOverlay(state.focusDistance)

        Column(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = 16.dp, top = 48.dp, end = 16.dp)
        ) {
            ZoomStrip(state, engine)
            Spacer(modifier = Modifier.height(12.dp))
            FocusStrip(state, engine)
            Spacer(modifier = Modifier.height(12.dp))
            ExposureStrip(state, engine)
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 40.dp, start = 24.dp, end = 24.dp)
        ) {
            CaptureBar(state, onCapture)
            Spacer(modifier = Modifier.height(16.dp))
            AiToggle(state, vm)
            Spacer(modifier = Modifier.height(16.dp))
            BurstStrip(state, vm)
        }

        ProcessingBanner(state)
    }
}

@Composable
private fun FocusGridOverlay(focusDistance: Float) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        val step = 64.dp.toPx()
        val color = if (focusDistance > 0f) Color(0xFF4ADE80) else Color.White.copy(alpha = 0.18f)
        var x = 0f
        while (x <= size.width) {
            drawLine(color, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
            x += step
        }
        var y = 0f
        while (y <= size.height) {
            drawLine(color, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
            y += step
        }
        if (focusDistance > 0f) {
            drawCircle(
                color = color,
                center = Offset(size.width / 2, size.height / 2),
                radius = 40.dp.toPx(),
                style = Stroke(width = 2.dp.toPx())
            )
        }
    }
}

@Composable
private fun ZoomStrip(state: CameraUiState, engine: CameraEngine) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)),
        shape = RoundedCornerShape(24.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text("Zoom", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(modifier = Modifier.width(8.dp))
            Slider(
                value = state.zoomRatio,
                onValueChange = { engine.setZoom(it) },
                valueRange = state.zoomMin..state.zoomMax,
                modifier = Modifier.width(180.dp),
                colors = SliderDefaults.colors(thumbColor = MaterialTheme.colorScheme.primary)
            )
            Text("%.2f×".format(state.zoomRatio), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.width(48.dp))
        }
    }
}

@Composable
private fun FocusStrip(state: CameraUiState, engine: CameraEngine) {
    val modes = listOf(FocusMode.Auto, FocusMode.Manual, FocusMode.Locked)
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)),
        shape = RoundedCornerShape(24.dp)
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Text("Focus", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(modifier = Modifier.height(6.dp))
            Row {
                modes.forEach { mode ->
                    FilterChip(
                        selected = state.focusMode == mode,
                        onClick = { engine.setFocusMode(mode) },
                        label = { Text(mode.name) }
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                }
            }
            if (state.focusMode == FocusMode.Manual) {
                Spacer(modifier = Modifier.height(8.dp))
                Slider(
                    value = state.focusDistance,
                    onValueChange = { engine.setManualFocus(it) },
                    valueRange = 0f..10f,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("%.2f m⁻¹".format(state.focusDistance), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ExposureStrip(state: CameraUiState, engine: CameraEngine) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)),
        shape = RoundedCornerShape(24.dp)
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Text("Exposure", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(modifier = Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("EV", style = MaterialTheme.typography.labelSmall)
                Spacer(modifier = Modifier.width(4.dp))
                Slider(
                    value = state.evCompensation,
                    onValueChange = { ev -> engine.setExposure(state.exposureTimeNs, state.sensitivityIso, ev) },
                    valueRange = -10f..10f,
                    modifier = Modifier.weight(1f)
                )
                Text(state.evText, style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(40.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("ISO", style = MaterialTheme.typography.labelSmall)
                Spacer(modifier = Modifier.width(4.dp))
                Slider(
                    value = state.sensitivityIso.toFloat().coerceIn(100f, 25600f),
                    onValueChange = { iso -> engine.setExposure(state.exposureTimeNs, iso.toInt(), state.evCompensation) },
                    valueRange = 100f..25600f,
                    modifier = Modifier.weight(1f)
                )
                Text(state.isoText, style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(48.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Shutter", style = MaterialTheme.typography.labelSmall)
                Spacer(modifier = Modifier.width(4.dp))
                Slider(
                    value = (state.exposureTimeNs.coerceIn(0L, 1_000_000_000L).toFloat() / 1e9f).coerceIn(0f, 1f),
                    onValueChange = { t -> engine.setExposure((t * 1e9).toLong(), state.sensitivityIso, state.evCompensation) },
                    valueRange = 0f..1f,
                    modifier = Modifier.weight(1f)
                )
                Text(state.shutterText, style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(56.dp))
            }
        }
    }
}

@Composable
private fun CaptureBar(state: CameraUiState, onCapture: () -> Unit) {
    val isBusy = state.processingState != ProcessingState.Idle && state.processingState != ProcessingState.Done
    Button(
        onClick = onCapture,
        enabled = !isBusy,
        modifier = Modifier.size(84.dp),
        shape = RoundedCornerShape(50),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            disabledContainerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
        ),
        contentPadding = PaddingValues(0.dp)
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Capture", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onPrimary)
            Text(state.burstCount.toString(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onPrimary)
        }
    }
}

@Composable
private fun AiToggle(state: CameraUiState, vm: CameraViewModel) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
        FilterChip(
            selected = state.aiEnhanceEnabled,
            onClick = { vm.setAiEnhance(!state.aiEnhanceEnabled) },
            label = { Text("AI Enhance") },
            leadingIcon = {
                Icon(Icons.Filled.Star, contentDescription = null,
                    tint = if (state.aiEnhanceEnabled) MaterialTheme.colorScheme.primary
                           else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f))
            }
        )
    }
}

@Composable
private fun BurstStrip(state: CameraUiState, vm: CameraViewModel) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
        listOf(1, 3, 5, 8).forEach { n ->
            val selected = state.burstCount == n
            FilterChip(
                selected = selected,
                onClick = { vm.setBurstCount(n) },
                label = { Text(n.toString()) },
                modifier = Modifier.padding(end = 6.dp)
            )
        }
    }
}

@Composable
private fun BoxScope.ProcessingBanner(state: CameraUiState) {
    val label = when (state.processingState) {
        ProcessingState.Idle -> null
        ProcessingState.CapturingBurst -> "Capturing burst…"
        ProcessingState.AligningAndMerging -> "Aligning frames…"
        ProcessingState.EnhancingAI -> "AI enhancing…"
        ProcessingState.Done -> "Done — tap Review"
        ProcessingState.Error -> state.lastError ?: "Error"
    } ?: return
    Card(
        modifier = Modifier
            .align(Alignment.TopCenter)
            .padding(top = 16.dp),
        colors = CardDefaults.cardColors(
            containerColor = when (state.processingState) {
                ProcessingState.Error -> MaterialTheme.colorScheme.errorContainer
                ProcessingState.Done -> MaterialTheme.colorScheme.primaryContainer
                else -> MaterialTheme.colorScheme.surfaceVariant
            }
        ),
        shape = RoundedCornerShape(16.dp)
    ) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            style = MaterialTheme.typography.labelMedium,
            color = when (state.processingState) {
                ProcessingState.Error -> MaterialTheme.colorScheme.onErrorContainer
                ProcessingState.Done -> MaterialTheme.colorScheme.onPrimaryContainer
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
    }
}

