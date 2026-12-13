package com.magiccam.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.view.ScaleGestureDetector
import androidx.camera.view.PreviewView
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FlashAuto
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.FlipCameraAndroid
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Nightlight
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.LifecycleOwner
import com.magiccam.camera.CameraEngine
import com.magiccam.domain.CameraUiState
import com.magiccam.domain.CaptureMode
import com.magiccam.domain.CaptureResult
import com.magiccam.domain.FocusMode
import com.magiccam.domain.ProcessingState
import com.magiccam.util.applyExifOrientation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val PureBlack = Color(0xFF000000)
private val CameraPill = Color(0xFF17181C)
private val SettingsPanel = Color(0xFF292A2F)
private val SettingsChip = Color(0xFF1D1E23)

@Composable
fun CameraViewfinderScreen(
    state: CameraUiState,
    vm: CameraViewModel,
    lastCapture: CaptureResult?,
    lifecycleOwner: LifecycleOwner,
    onCapture: () -> Unit,
    onOpenLastCapture: () -> Unit,
    onOpenLastVideo: (String) -> Unit,
    onRequestVideoAudioPermission: () -> Unit
) {
    val engine = vm.engine ?: return
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var nightModeOn by rememberSaveable { mutableStateOf(false) }
    var flashMode by rememberSaveable { mutableIntStateOf(0) } // 0 off, 1 auto, 2 on
    var timerSeconds by rememberSaveable { mutableIntStateOf(0) }
    var advancedControlsOpen by rememberSaveable { mutableStateOf(false) }
    var countdown by rememberSaveable { mutableIntStateOf(0) }
    var timerRunning by rememberSaveable { mutableStateOf(false) }
    val coroutineScope = rememberCoroutineScope()
    var focusPoint by remember { mutableStateOf<Offset?>(null) }
    var focusEventId by remember { mutableIntStateOf(0) }

    LaunchedEffect(flashMode) { vm.setFlashMode(flashMode) }
    LaunchedEffect(focusEventId) {
        if (focusEventId > 0) {
            delay(1_100)
            focusPoint = null
        }
    }
    LaunchedEffect(nightModeOn) { vm.setNightMode(nightModeOn) }

    val busy = state.processingState == ProcessingState.CapturingBurst ||
        state.processingState == ProcessingState.AligningAndMerging ||
        state.processingState == ProcessingState.EnhancingAI

    val captureAction: () -> Unit = {
        if (!busy && !timerRunning) {
            if (timerSeconds <= 0) {
                onCapture()
            } else {
                timerRunning = true
                coroutineScope.launch {
                    for (remaining in timerSeconds downTo 1) {
                        countdown = remaining
                        delay(1_000)
                    }
                    countdown = 0
                    timerRunning = false
                    onCapture()
                }
            }
        }
    }
    val shutterAction: () -> Unit = when (state.captureMode) {
        CaptureMode.Photo -> captureAction
        CaptureMode.Video -> if (state.isRecording) ({ vm.stopVideo() }) else onRequestVideoAudioPermission
    }
    val shutterEnabled = state.isRecording ||
        (state.cameraReady && !busy && !timerRunning)

    Box(modifier = Modifier.fillMaxSize().background(PureBlack)) {
        Column(Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(PureBlack)
            ) {
                AndroidView(
                    factory = { ctx ->
                        PreviewView(ctx).apply {
                            scaleType = PreviewView.ScaleType.FILL_CENTER
                            var scaledThisGesture = false
                            val scaleDetector = ScaleGestureDetector(
                                ctx,
                                object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                                    override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                                        scaledThisGesture = true
                                        return true
                                    }

                                    override fun onScale(detector: ScaleGestureDetector): Boolean {
                                        engine.zoomBy(detector.scaleFactor)
                                        return true
                                    }
                                }
                            )
                            setOnTouchListener { view, event ->
                                when (event.actionMasked) {
                                    android.view.MotionEvent.ACTION_DOWN -> scaledThisGesture = false
                                    android.view.MotionEvent.ACTION_POINTER_DOWN -> scaledThisGesture = true
                                    android.view.MotionEvent.ACTION_UP -> if (!scaledThisGesture) {
                                        engine.focusAt(event.x, event.y)
                                        val width = view.width.coerceAtLeast(1)
                                        val height = view.height.coerceAtLeast(1)
                                        focusPoint = Offset(
                                            (event.x / width).coerceIn(0f, 1f),
                                            (event.y / height).coerceIn(0f, 1f)
                                        )
                                        focusEventId++
                                        view.performClick()
                                    }
                                }
                                if (event.pointerCount > 1) scaledThisGesture = true
                                scaleDetector.onTouchEvent(event)
                                if (event.actionMasked == android.view.MotionEvent.ACTION_UP ||
                                    event.actionMasked == android.view.MotionEvent.ACTION_CANCEL
                                ) scaledThisGesture = false
                                true
                            }
                            engine.attachPreviewView(this, lifecycleOwner)
                        }
                    },
                    update = { view ->
                        view.scaleType = PreviewView.ScaleType.FILL_CENTER
                        view.display?.rotation?.let(engine::updateDisplayRotation)
                    },
                    onRelease = engine::detachPreviewView,
                    modifier = Modifier.fillMaxSize()
                )
                focusPoint?.let { point ->
                    Canvas(Modifier.fillMaxSize()) {
                        val center = Offset(point.x * size.width, point.y * size.height)
                        drawCircle(
                            color = Color.White.copy(alpha = 0.22f),
                            radius = 34.dp.toPx(),
                            center = center
                        )
                        drawCircle(
                            color = Color.White,
                            radius = 27.dp.toPx(),
                            center = center,
                            style = Stroke(width = 2.dp.toPx())
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .height(116.dp)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    PureBlack.copy(alpha = 0.94f),
                                    PureBlack.copy(alpha = 0f)
                                )
                            )
                        )
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(100.dp)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    PureBlack.copy(alpha = 0f),
                                    PureBlack.copy(alpha = 0.65f)
                                )
                            )
                        )
                )
                ZoomControl(
                    state = state,
                    onZoomChanged = { vm.setZoom(it) },
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp)
                )
                CameraTopBar(
                    burstCount = state.burstCount,
                    flashMode = flashMode,
                    flashAvailable = state.hasFlashUnit,
                    captureMode = state.captureMode,
                    isRecording = state.isRecording,
                    onSettings = { settingsOpen = true },
                    onFlash = { flashMode = (flashMode + 1) % 3 },
                    modifier = Modifier.align(Alignment.TopCenter)
                )
                if (countdown > 0) {
                    Surface(
                        modifier = Modifier.align(Alignment.Center),
                        shape = CircleShape,
                        color = PureBlack.copy(alpha = 0.58f)
                    ) {
                        Text(
                            countdown.toString(),
                            modifier = Modifier.padding(horizontal = 30.dp, vertical = 14.dp),
                            color = Color.White,
                            fontSize = 42.sp,
                            fontWeight = FontWeight.Light
                        )
                    }
                }
                ProcessingBanner(state)
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(PureBlack)
                    .navigationBarsPadding()
                    .padding(top = 10.dp, bottom = 12.dp)
            ) {
                CaptureControls(
                    captureEnabled = shutterEnabled,
                    isRecording = state.isRecording,
                    captureMode = state.captureMode,
                    lastCapture = lastCapture,
                    onSwitchCamera = { vm.switchCamera() },
                    canSwitchCamera = state.cameraReady && state.availableCameras.size > 1 &&
                        !busy && !state.isRecording,
                    onCapture = shutterAction,
                    lastVideoUri = state.lastVideoUri,
                    videoIsLatest = state.lastVideoUri != null &&
                        (lastCapture == null || state.lastVideoTimestampMs > lastCapture.timestampMs),
                    onOpenLastCapture = onOpenLastCapture,
                    onOpenLastVideo = onOpenLastVideo
                )
                Spacer(Modifier.height(12.dp))
                PhotoModeSelector(
                    selectedMode = state.captureMode,
                    enabled = state.cameraReady && !busy && !state.isRecording,
                    onModeSelected = { vm.setCaptureMode(it) }
                )
            }
        }

        if (settingsOpen) {
            CameraSettingsDialog(
                state = state,
                vm = vm,
                engine = engine,
                nightModeOn = nightModeOn,
                flashMode = flashMode,
                timerSeconds = timerSeconds,
                advancedControlsOpen = advancedControlsOpen,
                onNightModeChanged = { nightModeOn = it },
                onFlashModeChanged = { flashMode = it },
                onTimerChanged = { timerSeconds = it },
                onAdvancedControlsChanged = { advancedControlsOpen = it },
                onDismiss = { settingsOpen = false }
            )
        }
    }
}

@Composable
private fun CameraTopBar(
    burstCount: Int,
    flashMode: Int,
    flashAvailable: Boolean,
    captureMode: CaptureMode,
    isRecording: Boolean,
    onSettings: () -> Unit,
    onFlash: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TopCircleButton(
            icon = Icons.Filled.Settings,
            contentDescription = "Cài đặt",
            onClick = onSettings
        )
        Spacer(Modifier.weight(1f))
        Surface(shape = CircleShape, color = CameraPill) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Filled.CameraAlt,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(9.dp))
                Text(
                    when {
                        isRecording -> "● REC"
                        captureMode == CaptureMode.Video -> "Video"
                        else -> "%02d ảnh".format(burstCount)
                    },
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
        Spacer(Modifier.weight(1f))
        TopCircleButton(
            icon = flashIcon(flashMode),
            contentDescription = "Đèn flash",
            enabled = flashAvailable,
            onClick = onFlash
        )
    }
}

@Composable
private fun TopCircleButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier.size(48.dp).clickable(enabled = enabled, onClick = onClick),
        shape = CircleShape,
        color = CameraPill.copy(alpha = 0.92f),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = 0.18f))
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                icon,
                contentDescription = contentDescription,
                tint = Color.White.copy(alpha = if (enabled) 1f else 0.4f),
                modifier = Modifier.size(23.dp)
            )
        }
    }
}

@Composable
private fun ZoomControl(
    state: CameraUiState,
    onZoomChanged: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val canZoom = state.zoomMax > state.zoomMin
    val minZoom = if (canZoom) state.zoomMin else 1f
    val maxZoom = if (canZoom) state.zoomMax else 2f
    val displayedZoom = if (canZoom) state.zoomRatio.coerceIn(minZoom, maxZoom) else state.zoomRatio

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center
    ) {
        Surface(
            shape = CircleShape,
            color = CameraPill.copy(alpha = 0.92f),
            border = androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = 0.14f))
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ZoomStepButton("−", canZoom && displayedZoom > minZoom) {
                    onZoomChanged((displayedZoom - 0.5f).coerceAtLeast(minZoom))
                }
                Slider(
                    value = displayedZoom,
                    onValueChange = onZoomChanged,
                    valueRange = minZoom..maxZoom,
                    enabled = canZoom,
                    modifier = Modifier.width(142.dp),
                    colors = SliderDefaults.colors(
                        thumbColor = Color.White,
                        activeTrackColor = Color.White,
                        inactiveTrackColor = Color.White.copy(alpha = 0.28f)
                    )
                )
                Text(
                    "%.1f×".format(displayedZoom),
                    modifier = Modifier.width(42.dp),
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
                ZoomStepButton("+", canZoom && displayedZoom < maxZoom) {
                    onZoomChanged((displayedZoom + 0.5f).coerceAtMost(maxZoom))
                }
            }
        }
    }
}

@Composable
private fun ZoomStepButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    Surface(
        modifier = Modifier
            .size(30.dp)
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = if (label == "+") "Tăng zoom" else "Giảm zoom" },
        shape = CircleShape,
        color = Color.Transparent
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                label,
                color = Color.White.copy(alpha = if (enabled) 1f else 0.4f),
                fontSize = 21.sp,
                fontWeight = FontWeight.Light
            )
        }
    }
}

@Composable
private fun CaptureControls(
    captureEnabled: Boolean,
    isRecording: Boolean,
    captureMode: CaptureMode,
    lastCapture: CaptureResult?,
    lastVideoUri: String?,
    videoIsLatest: Boolean,
    onSwitchCamera: () -> Unit,
    canSwitchCamera: Boolean,
    onCapture: () -> Unit,
    onOpenLastCapture: () -> Unit,
    onOpenLastVideo: (String) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        RoundControlButton(
            icon = Icons.Filled.FlipCameraAndroid,
            description = "Đổi camera",
            enabled = canSwitchCamera,
            onClick = onSwitchCamera
        )
        ShutterButton(
            enabled = captureEnabled,
            isRecording = isRecording,
            captureMode = captureMode,
            onClick = onCapture
        )
        LastCaptureButton(
            result = lastCapture,
            lastVideoUri = lastVideoUri,
            videoIsLatest = videoIsLatest,
            onOpenLastCapture = onOpenLastCapture,
            onOpenLastVideo = onOpenLastVideo
        )
    }
}

@Composable
private fun RoundControlButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .size(52.dp)
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = description },
        shape = CircleShape,
        color = PureBlack.copy(alpha = 0.25f),
        border = androidx.compose.foundation.BorderStroke(
            1.5.dp,
            Color.White.copy(alpha = if (enabled) 0.9f else 0.35f)
        )
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                icon,
                contentDescription = null,
                tint = Color.White.copy(alpha = if (enabled) 1f else 0.4f),
                modifier = Modifier.size(25.dp)
            )
        }
    }
}

@Composable
private fun ShutterButton(
    enabled: Boolean,
    isRecording: Boolean,
    captureMode: CaptureMode,
    onClick: () -> Unit
) {
    val shutterColor = Color(0xFFD8D9DE)
    val description = when {
        isRecording -> "Dừng quay video"
        captureMode == CaptureMode.Video -> "Bắt đầu quay video"
        else -> "Chụp ảnh"
    }
    Box(
        modifier = Modifier
            .size(82.dp)
            .border(4.dp, Color.White.copy(alpha = if (enabled) 1f else 0.55f), CircleShape)
            .padding(7.dp)
            .clip(CircleShape)
            .background(shutterColor.copy(alpha = if (enabled) 1f else 0.55f))
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = description }
    )
}

@Composable
private fun LastCaptureButton(
    result: CaptureResult?,
    lastVideoUri: String?,
    videoIsLatest: Boolean,
    onOpenLastCapture: () -> Unit,
    onOpenLastVideo: (String) -> Unit
) {
    val videoUri = lastVideoUri.takeIf { videoIsLatest && !it.isNullOrBlank() }
    val path = if (videoUri != null) null else result?.let { captureResult ->
        captureResult.sourcePath.takeIf { it.isNotBlank() }
            ?: captureResult.enhancedPath.takeIf { it.isNotBlank() }
    }
    val imageUri = if (videoUri == null) {
        result?.mediaStoreUri?.takeIf(String::isNotBlank)
    } else {
        null
    }
    val context = LocalContext.current.applicationContext
    val thumbnail by produceState<ImageBitmap?>(
        initialValue = null,
        key1 = Triple(path, imageUri, videoUri)
    ) {
        value = withContext(Dispatchers.IO) {
            when {
                videoUri != null -> decodeVideoThumbnail(context, videoUri)
                else -> path?.let(::decodeSmallThumbnail)
                    ?: imageUri?.let { decodeMediaStoreThumbnail(context, it) }
            }
        }
    }
    val enabled = result != null || videoUri != null

    Surface(
        modifier = Modifier
            .size(52.dp)
            .clickable(enabled = enabled) {
                if (videoUri != null) onOpenLastVideo(videoUri) else onOpenLastCapture()
            }
            .semantics {
                contentDescription = if (videoUri != null) "Video vừa quay" else "Ảnh vừa chụp"
            },
        shape = CircleShape,
        color = CameraPill,
        border = androidx.compose.foundation.BorderStroke(2.dp, Color.White.copy(alpha = 0.9f))
    ) {
        Box(contentAlignment = Alignment.Center) {
            when {
                thumbnail != null -> Image(
                    bitmap = thumbnail!!,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize().clip(CircleShape),
                    contentScale = ContentScale.Crop
                )
                videoUri != null -> Icon(
                    Icons.Filled.Videocam,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.9f),
                    modifier = Modifier.size(24.dp)
                )
                else -> Icon(
                    Icons.Filled.Image,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.8f),
                    modifier = Modifier.size(24.dp)
                )
            }
        }
    }
}

private fun decodeMediaStoreThumbnail(context: Context, uriString: String): ImageBitmap? = runCatching {
    val uri = Uri.parse(uriString)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use { input ->
        BitmapFactory.decodeStream(input, null, bounds)
    }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
    val longestSide = maxOf(bounds.outWidth, bounds.outHeight)
    var sampleSize = 1
    while (longestSide / sampleSize > 192) sampleSize *= 2
    val bitmap = context.contentResolver.openInputStream(uri)?.use { input ->
        BitmapFactory.decodeStream(
            input,
            null,
            BitmapFactory.Options().apply { inSampleSize = sampleSize }
        )
    } ?: return@runCatching null
    val orientation = context.contentResolver.openInputStream(uri)?.use { input ->
        android.media.ExifInterface(input).getAttributeInt(
            android.media.ExifInterface.TAG_ORIENTATION,
            android.media.ExifInterface.ORIENTATION_NORMAL
        )
    } ?: android.media.ExifInterface.ORIENTATION_NORMAL
    applyExifOrientation(bitmap, orientation).asImageBitmap()
}.getOrNull()

private fun decodeVideoThumbnail(context: Context, uriString: String): ImageBitmap? = runCatching {
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(context, Uri.parse(uriString))
        val frame = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            ?: return@runCatching null
        val longestSide = maxOf(frame.width, frame.height)
        val scale = minOf(1f, 192f / longestSide)
        if (scale == 1f) {
            frame.asImageBitmap()
        } else {
            val thumbnail = Bitmap.createScaledBitmap(
                frame,
                (frame.width * scale).toInt().coerceAtLeast(1),
                (frame.height * scale).toInt().coerceAtLeast(1),
                true
            )
            if (thumbnail !== frame) frame.recycle()
            thumbnail.asImageBitmap()
        }
    } finally {
        retriever.release()
    }
}.getOrNull()

private fun decodeSmallThumbnail(path: String): ImageBitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth > 0 && bounds.outHeight > 0) {
        val longestSide = maxOf(bounds.outWidth, bounds.outHeight)
        var sampleSize = 1
        while (longestSide / sampleSize > 192) sampleSize *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val bitmap = BitmapFactory.decodeFile(path, options) ?: return@runCatching null
        val orientation = runCatching {
            android.media.ExifInterface(path).getAttributeInt(
                android.media.ExifInterface.TAG_ORIENTATION,
                android.media.ExifInterface.ORIENTATION_NORMAL
            )
        }.getOrDefault(android.media.ExifInterface.ORIENTATION_NORMAL)
        applyExifOrientation(bitmap, orientation).asImageBitmap()
    } else {
        null
    }
}.getOrNull()

@Composable
private fun PhotoModeSelector(
    selectedMode: CaptureMode,
    enabled: Boolean,
    onModeSelected: (CaptureMode) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        ModeLabel("Chân dung", selected = false)
        Spacer(Modifier.width(18.dp))
        ModeLabel(
            "Ảnh",
            selected = selectedMode == CaptureMode.Photo,
            enabled = enabled,
            onClick = { onModeSelected(CaptureMode.Photo) }
        )
        Spacer(Modifier.width(18.dp))
        ModeLabel(
            "Video",
            selected = selectedMode == CaptureMode.Video,
            icon = Icons.Filled.Videocam,
            enabled = enabled,
            onClick = { onModeSelected(CaptureMode.Video) }
        )
        Spacer(Modifier.width(18.dp))
        ModeLabel("Thêm", selected = false)
    }
}

@Composable
private fun ModeLabel(
    label: String,
    selected: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    enabled: Boolean = false,
    onClick: (() -> Unit)? = null
) {
    Surface(
        modifier = Modifier.clickable(enabled = enabled && onClick != null) { onClick?.invoke() },
        shape = CircleShape,
        color = if (selected) Color.White else Color.Transparent
    ) {
        Row(
            modifier = Modifier.padding(horizontal = if (selected) 16.dp else 0.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (icon != null) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = if (selected) Color(0xFF28292E) else Color.White.copy(alpha = 0.9f),
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(5.dp))
            }
            Text(
                label,
                color = if (selected) Color(0xFF28292E) else Color.White,
                fontSize = 16.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
            )
        }
    }
}

@Composable
private fun CameraSettingsDialog(
    state: CameraUiState,
    vm: CameraViewModel,
    engine: CameraEngine,
    nightModeOn: Boolean,
    flashMode: Int,
    timerSeconds: Int,
    advancedControlsOpen: Boolean,
    onNightModeChanged: (Boolean) -> Unit,
    onFlashModeChanged: (Int) -> Unit,
    onTimerChanged: (Int) -> Unit,
    onAdvancedControlsChanged: (Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.88f).widthIn(max = 380.dp).heightIn(max = 620.dp),
            shape = RoundedCornerShape(28.dp),
            color = SettingsPanel,
            shadowElevation = 24.dp
        ) {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()).padding(20.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss, modifier = Modifier.size(40.dp)) {
                        Icon(Icons.Filled.Close, contentDescription = "Đóng cài đặt", tint = Color.White)
                    }
                    Text(
                        "Cài đặt",
                        modifier = Modifier.weight(1f),
                        color = Color.White,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Medium,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                    Spacer(Modifier.width(40.dp))
                }
                Spacer(Modifier.height(8.dp))
                HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
                Spacer(Modifier.height(6.dp))

                SettingRow(
                    title = "Chế độ ban đêm",
                    subtitle = if (nightModeOn) "Bật" else "Tắt",
                    icon = Icons.Filled.Nightlight
                ) {
                    Switch(checked = nightModeOn, onCheckedChange = onNightModeChanged)
                }
                SettingRow(
                    title = "Đèn flash",
                    subtitle = if (state.hasFlashUnit) flashLabel(flashMode) else "Không có đèn flash",
                    icon = flashIcon(flashMode)
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        FlashOption(0, flashMode, Icons.Filled.FlashOff, "Tắt", state.hasFlashUnit) { onFlashModeChanged(0) }
                        FlashOption(1, flashMode, Icons.Filled.FlashAuto, "Tự động", state.hasFlashUnit) { onFlashModeChanged(1) }
                        FlashOption(2, flashMode, Icons.Filled.FlashOn, "Bật", state.hasFlashUnit) { onFlashModeChanged(2) }
                    }
                }
                SettingRow(
                    title = "Tăng cường AI",
                    subtitle = "Siêu phân giải sau khi chụp",
                    icon = Icons.Filled.AutoAwesome
                ) {
                    Switch(checked = state.aiEnhanceEnabled, onCheckedChange = vm::setAiEnhance)
                }
                SettingRow(
                    title = "Hẹn giờ",
                    subtitle = if (timerSeconds == 0) "Tắt" else "$timerSeconds giây",
                    icon = Icons.Filled.Timer
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TimerOption(0, timerSeconds, "Tắt", onTimerChanged)
                        TimerOption(3, timerSeconds, "3", onTimerChanged)
                        TimerOption(10, timerSeconds, "10", onTimerChanged)
                    }
                }

                HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
                TextButton(
                    onClick = { onAdvancedControlsChanged(!advancedControlsOpen) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        if (advancedControlsOpen) "Ẩn điều khiển nâng cao" else "Điều khiển nâng cao",
                        color = Color(0xFFB7C8FF)
                    )
                }
                if (advancedControlsOpen) {
                    Column(modifier = Modifier.animateContentSize()) {
                        ZoomStrip(state, engine)
                        Spacer(Modifier.height(8.dp))
                        FocusStrip(state, engine)
                        Spacer(Modifier.height(8.dp))
                        ExposureStrip(state, engine)
                        Spacer(Modifier.height(8.dp))
                        BurstStrip(state, vm)
                    }
                }
                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White)
                ) {
                    Text("Đóng")
                }
            }
        }
    }
}

@Composable
private fun SettingRow(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    action: @Composable () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = Color.White.copy(alpha = 0.82f), modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = Color.White.copy(alpha = 0.58f), fontSize = 11.sp)
        }
        Spacer(Modifier.width(8.dp))
        action()
    }
}

@Composable
private fun FlashOption(
    value: Int,
    selected: Int,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier.size(38.dp).clickable(enabled = enabled, onClick = onClick),
        shape = CircleShape,
        color = if (value == selected) Color.White else SettingsChip
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                icon,
                contentDescription = description,
                tint = (if (value == selected) Color(0xFF1E2025) else Color.White)
                    .copy(alpha = if (enabled) 1f else 0.4f),
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun TimerOption(
    value: Int,
    selected: Int,
    label: String,
    onClick: (Int) -> Unit
) {
    Surface(
        modifier = Modifier
            .height(36.dp)
            .widthIn(min = 38.dp)
            .clickable { onClick(value) },
        shape = CircleShape,
        color = if (value == selected) Color.White else SettingsChip
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 10.dp)) {
            Text(
                label,
                color = if (value == selected) Color(0xFF1E2025) else Color.White,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun ProcessingBanner(state: CameraUiState) {
    val label = if (state.isRecording) "Đang quay video…" else when (state.processingState) {
        ProcessingState.Idle -> state.lastError
        ProcessingState.CapturingBurst -> "Đang chụp…"
        ProcessingState.AligningAndMerging -> "Đang ghép ảnh…"
        ProcessingState.EnhancingAI -> "Đang tăng cường AI…"
        ProcessingState.Done -> state.lastError ?: "Hoàn tất"
        ProcessingState.Error -> state.lastError ?: "Đã xảy ra lỗi"
    } ?: return
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 40.dp, vertical = 76.dp),
        shape = RoundedCornerShape(18.dp),
        color = Color(0xDD17181C)
    ) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
            color = if (state.processingState == ProcessingState.Error || state.lastError != null)
                Color(0xFFFFA3A3) else Color.White,
            fontSize = 13.sp
        )
    }
}

@Composable
private fun ZoomStrip(state: CameraUiState, engine: CameraEngine) {
    val canZoom = state.zoomMax > state.zoomMin
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)),
        shape = RoundedCornerShape(24.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
        ) {
            Text("Zoom", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(modifier = Modifier.width(6.dp))
            Slider(
                value = state.zoomRatio.coerceIn(
                    if (canZoom) state.zoomMin else 1f,
                    if (canZoom) state.zoomMax else 2f
                ),
                onValueChange = { engine.setZoom(it) },
                valueRange = if (canZoom) state.zoomMin..state.zoomMax else 1f..2f,
                enabled = canZoom,
                modifier = Modifier.weight(1f),
                colors = SliderDefaults.colors(thumbColor = MaterialTheme.colorScheme.primary)
            )
            Text(
                "%.1f×".format(state.zoomRatio),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.width(40.dp)
            )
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
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            Text("Lấy nét", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row {
                modes.forEach { mode ->
                    FilterChip(
                        selected = state.focusMode == mode,
                        onClick = { engine.setFocusMode(mode) },
                        label = { Text(when (mode) {
                            FocusMode.Auto -> "Tự động"
                            FocusMode.Manual -> "Thủ công"
                            FocusMode.Locked -> "Khóa"
                        }) }
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                }
            }
            if (state.focusMode == FocusMode.Manual) {
                Slider(
                    value = state.focusDistance,
                    onValueChange = { engine.setManualFocus(it) },
                    valueRange = 0f..10f,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("%.2f m⁻¹".format(state.focusDistance), style = MaterialTheme.typography.labelSmall)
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
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            Text("Phơi sáng", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ExposureSlider("EV", state.evText, state.evCompensation, -10f..10f) {
                engine.setExposure(state.exposureTimeNs, state.sensitivityIso, it)
            }
            ExposureSlider("ISO", state.isoText, state.sensitivityIso.toFloat().coerceIn(100f, 25600f), 100f..25600f) {
                engine.setExposure(state.exposureTimeNs, it.toInt(), state.evCompensation)
            }
            ExposureSlider(
                "Shutter",
                state.shutterText,
                (state.exposureTimeNs.coerceIn(0L, 1_000_000_000L).toFloat() / 1e9f).coerceIn(0f, 1f),
                0f..1f
            ) {
                engine.setExposure((it * 1e9).toLong(), state.sensitivityIso, state.evCompensation)
            }
        }
    }
}

@Composable
private fun ExposureSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(48.dp))
        Slider(value = value, onValueChange = onChange, valueRange = range, modifier = Modifier.weight(1f))
        Text(valueText, style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(52.dp))
    }
}

@Composable
private fun BurstStrip(state: CameraUiState, vm: CameraViewModel) {
    Column {
        Text("Số khung hình", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row {
            listOf(1, 3, 5, 8).forEach { count ->
                FilterChip(
                    selected = state.burstCount == count,
                    onClick = { vm.setBurstCount(count) },
                    label = { Text(count.toString()) },
                    modifier = Modifier.padding(end = 6.dp)
                )
            }
        }
    }
}

private fun flashIcon(mode: Int) = when (mode) {
    1 -> Icons.Filled.FlashAuto
    2 -> Icons.Filled.FlashOn
    else -> Icons.Filled.FlashOff
}

private fun flashLabel(mode: Int) = when (mode) {
    1 -> "Tự động"
    2 -> "Bật"
    else -> "Tắt"
}
