package com.magiccam

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.OrientationEventListener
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
    private lateinit var cameraPermissions: ActivityResultLauncher<Array<String>>
    private lateinit var microphonePermission: ActivityResultLauncher<String>
    private var pendingVideoStart = false
    private var orientationListener: OrientationEventListener? = null

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun hasCameraPermission(): Boolean = hasPermission(android.Manifest.permission.CAMERA)

    private fun requiredCameraPermissions(): Array<String> = buildList {
        add(android.Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT <= 28) add(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }.toTypedArray()

    private fun requestAudioAndStartVideo() {
        if (hasPermission(android.Manifest.permission.RECORD_AUDIO)) {
            cameraViewModel.startVideo()
        } else {
            pendingVideoStart = true
            microphonePermission.launch(android.Manifest.permission.RECORD_AUDIO)
        }
    }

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

        cameraPermissions = registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { grants ->
            val cameraGranted = grants[android.Manifest.permission.CAMERA] == true || hasCameraPermission()
            if (cameraGranted) {
                cameraViewModel.engine?.resume()
                cameraViewModel.discoverCameras()
                if (Build.VERSION.SDK_INT <= 28 &&
                    !hasPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                ) {
                    cameraViewModel.engine?.reportError(
                        "Storage permission is needed to save photos on this Android version"
                    )
                }
            } else {
                cameraViewModel.engine?.reportError("Camera permission denied. Allow camera access to continue.")
            }
        }
        microphonePermission = registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            val shouldStart = pendingVideoStart
            pendingVideoStart = false
            if (granted && shouldStart) cameraViewModel.startVideo()
            else if (shouldStart) {
                cameraViewModel.engine?.reportError(
                    "Microphone permission denied. Video requires audio access."
                )
            }
        }
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation != ORIENTATION_UNKNOWN) {
                    cameraViewModel.engine?.updateDeviceOrientation(orientation)
                }
            }
        }
        val missingPermissions = requiredCameraPermissions().filterNot(::hasPermission)
        if (missingPermissions.isNotEmpty()) {
            cameraPermissions.launch(missingPermissions.toTypedArray())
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
                    lifecycleOwner = this@MainActivity,
                    onCapture = { vm.captureBurst() },
                    onOpenLastCapture = { lastCapture?.let(openReview) },
                    onOpenLastVideo = { uri ->
                        try {
                            startActivity(
                                Intent(Intent.ACTION_VIEW).apply {
                                    setDataAndType(android.net.Uri.parse(uri), "video/mp4")
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                            )
                        } catch (error: Exception) {
                            cameraViewModel.engine?.reportError(
                                "Could not open the recorded video: ${error.message ?: "no video player available"}"
                            )
                        }
                    },
                    onRequestVideoAudioPermission = ::requestAudioAndStartVideo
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
        orientationListener?.let { listener ->
            if (listener.canDetectOrientation()) listener.enable()
        }
        if (hasCameraPermission()) {
            cameraViewModel.engine?.resume()
            cameraViewModel.discoverCameras()
        }
    }

    override fun onPause() {
        orientationListener?.disable()
        super.onPause()
    }

    override fun onStop() {
        // A transient permission sheet may pause but not stop this Activity.
        // Close only once the camera screen is no longer visible.
        if (cameraViewModelDelegate.isInitialized()) cameraViewModel.engine?.close()
        super.onStop()
    }
}
