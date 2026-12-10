package com.magiccam

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.magiccam.camera.CameraEngine
import com.magiccam.domain.CaptureResult
import com.magiccam.review.ReviewActivity
import com.magiccam.ui.CameraViewModel
import com.magiccam.ui.CameraViewfinderScreen
import com.magiccam.ui.theme.ZoomForgeTheme

class MainActivity : ComponentActivity() {

    // CameraEngine receives applicationContext, so it never retains this Activity.
    private val engineDelegate = lazy { CameraEngine(applicationContext) }
    private val engine by engineDelegate
    private val cameraViewModelDelegate = viewModels<CameraViewModel> {
        CameraViewModel.Factory(engine)
    }
    private val cameraViewModel by cameraViewModelDelegate
    private lateinit var cameraPermission: ActivityResultLauncher<String>

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.CAMERA
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.navigationBarColor = android.graphics.Color.BLACK
        WindowInsetsControllerCompat(window, window.decorView).apply {
            // Keep the gesture navigation handle visible, like the reference UI.
            hide(WindowInsetsCompat.Type.statusBars())
            show(WindowInsetsCompat.Type.navigationBars())
            isAppearanceLightNavigationBars = false
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        cameraPermission = registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) cameraViewModel.discoverCameras()
            else cameraViewModel.engine?.reportError("Camera permission denied")
        }
        if (!hasCameraPermission()) {
            cameraPermission.launch(android.Manifest.permission.CAMERA)
        }

        setContent {
            ZoomForgeTheme {
                val vm = cameraViewModel
                val state by vm.ui.collectAsState()
                val capture by vm.capture.collectAsState()
                val lastCapture by vm.lastCapture.collectAsState()

                val openReview: (CaptureResult) -> Unit = { result ->
                    startActivity(
                        Intent(this@MainActivity, ReviewActivity::class.java)
                            .putExtra(ReviewActivity.EXTRA_RESULT, result)
                    )
                }

                // Open Review once per finished capture and retain its thumbnail
                // when the user returns to the viewfinder.
                LaunchedEffect(capture) {
                    val result = capture ?: return@LaunchedEffect
                    if (result.sourcePath.isBlank() && result.enhancedPath.isBlank()) {
                        vm.consumeCapture()
                        return@LaunchedEffect
                    }
                    vm.consumeCapture()
                    openReview(result)
                }

                CameraViewfinderScreen(
                    state = state,
                    vm = vm,
                    lastCapture = lastCapture,
                    onCapture = { vm.captureBurst() },
                    onOpenLastCapture = { lastCapture?.let(openReview) }
                )

                // Retry after the user returns from Settings with permission enabled.
                LaunchedEffect(state.availableCameras.size, state.lastError) {
                    if (state.availableCameras.isEmpty() && hasCameraPermission()) {
                        vm.discoverCameras()
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (hasCameraPermission()) cameraViewModel.discoverCameras()
    }

    override fun onPause() {
        // Review owns the foreground while this Activity is paused. Stop the
        // sensor and release any SR weights/GPU allocators to reduce heat/RAM.
        if (cameraViewModelDelegate.isInitialized()) cameraViewModel.engine?.close()
        super.onPause()
    }
}
