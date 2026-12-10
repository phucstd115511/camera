package com.magiccam.review

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.magiccam.R
import com.magiccam.domain.CaptureResult
import com.magiccam.ui.theme.ZoomForgeTheme
import java.io.File

/**
 * Review screen: draggable Before/After divider (merged vs. AI-enhanced),
 * pinch-to-zoom for pixel peeping, per-stage timings, real Share/Save.
 *
 * Bitmaps are decoded from disk with power-of-two downsampling and recycled
 * when the screen leaves. Temp capture files are deleted on destroy; a saved
 * copy lives on in MediaStore.
 */
class ReviewActivity : ComponentActivity() {

    companion object {
        const val EXTRA_RESULT = "extra_result"
        /** Longest decoded edge. Keeps a 4x SR result well under ~50 MB. */
        const val MAX_DECODE_EDGE = 4096
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        val result: CaptureResult? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT, CaptureResult::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT)
        }
        if (result == null) {
            finish()
            return
        }

        setContent {
            ZoomForgeTheme {
                var saved by remember { mutableStateOf(false) }
                val context = LocalContext.current
                ReviewContent(
                    result = result,
                    onBack = { finish() },
                    onShare = {
                        val path = result.enhancedPath.ifBlank { result.sourcePath }
                        if (path.isNotBlank()) {
                            runCatching {
                                val uri = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    File(path)
                                )
                                context.startActivity(
                                    Intent.createChooser(
                                        Intent(Intent.ACTION_SEND).apply {
                                            type = "image/jpeg"
                                            putExtra(Intent.EXTRA_STREAM, uri)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        },
                                        null
                                    )
                                )
                            }
                        }
                    },
                    onSave = {
                        val path = result.enhancedPath.ifBlank { result.sourcePath }
                        if (path.isNotBlank()) {
                            saveToMediaStore(path)
                            saved = true
                        }
                    },
                    saved = saved
                )
            }
        }
    }

    /** Copies the result into the public Pictures/MagicCam collection. */
    private fun saveToMediaStore(path: String) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME,
                "MagicCam_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Images.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_PICTURES}/MagicCam")
            }
        }
        runCatching {
            val uri = contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
            ) ?: return
            contentResolver.openOutputStream(uri)?.use { out ->
                File(path).inputStream().use { it.copyTo(out) }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Temp captures are ours to clean up; saved copies live in MediaStore.
        runCatching {
            cacheDir.listFiles { f -> f.name.startsWith("magiccam_") }
                ?.forEach { it.delete() }
        }
    }
}

@Composable
private fun ReviewContent(
    result: CaptureResult,
    onBack: () -> Unit,
    onShare: () -> Unit,
    onSave: () -> Unit,
    saved: Boolean
) {
    var split by remember { mutableFloatStateOf(0.5f) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    val before = rememberDecode(result.sourcePath)
    val after = rememberDecode(result.enhancedPath)
    val comparing = before != null && after != null
    val shown = after ?: before

    DisposableEffect(before, after) {
        onDispose {
            if (before !== after) before?.recycle()
            after?.recycle()
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .clipToBounds()
    ) {
        if (shown == null) {
            Text(
                stringResource(R.string.review_no_result),
                Modifier.align(Alignment.Center),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            val zoomLayer = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale; scaleY = scale
                    translationX = offset.x; translationY = offset.y
                }
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            scale = (scale * zoom).coerceIn(1f, 8f)
                            offset = if (scale <= 1f) Offset.Zero else offset + pan
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                // "After" (or the only image) fills the frame.
                Image(
                    bitmap = shown.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = zoomLayer
                )
                if (comparing) {
                    // "Before" clipped left of the divider. The clip lives on
                    // an OUTER box (screen space) while the zoom layer sits
                    // inside — clipping after the scale would move the split
                    // line with the zoom.
                    Box(
                        Modifier
                            .fillMaxSize()
                            .clipToFraction(split)
                    ) {
                        Image(
                            bitmap = before.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    scaleX = scale; scaleY = scale
                                    translationX = offset.x; translationY = offset.y
                                }
                        )
                    }
                    DividerHandle(split = split, onSplit = { split = it })
                    CornerLabel(stringResource(R.string.review_before), Alignment.TopStart)
                    CornerLabel(stringResource(R.string.review_after), Alignment.TopEnd)
                }
            }
        }

        TopBar(onBack = onBack)
        InfoPanel(
            result = result,
            hasEnhanced = after != null,
            onShare = onShare,
            onSave = onSave,
            saved = saved,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }
}

/**
 * Decodes a JPEG with power-of-two downsampling.
 * shortcut: whole-file decode, one image at a time — fine for a review screen,
 * stream tiles if the pipeline ever produces >100 MP output.
 */
@Composable
private fun rememberDecode(path: String): Bitmap? = remember(path) { decodeCapped(path) }

private fun decodeCapped(path: String): Bitmap? {
    if (path.isBlank()) return null
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >=
            ReviewActivity.MAX_DECODE_EDGE
        ) sample *= 2
        BitmapFactory.decodeFile(
            path,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        )
    }.getOrNull()
}

/** Clips drawing to the left `fraction` of the layout bounds. */
private fun Modifier.clipToFraction(fraction: Float): Modifier =
    this.drawWithContent {
        clipRect(right = size.width * fraction) { this@drawWithContent.drawContent() }
    }

@Composable
private fun BoxScope.CornerLabel(text: String, align: Alignment) {
    Text(
        text,
        modifier = Modifier
            .align(align)
            .padding(start = 16.dp, end = 16.dp, top = 96.dp)
            .background(
                MaterialTheme.colorScheme.surface.copy(alpha = 0.75f),
                RoundedCornerShape(8.dp)
            )
            .padding(horizontal = 10.dp, vertical = 4.dp),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurface
    )
}

/** Vertical divider + generous invisible drag target. */
@Composable
private fun BoxScope.DividerHandle(split: Float, onSplit: (Float) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val widthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val x = widthPx * split
        // BoxWithConstraintsScope is not a Density, so resolve dp->px from
        // LocalDensity; pointerInput has no Density of its own either.
        val halfTargetPx = with(LocalDensity.current) { 28.dp.toPx() }
        Box(
            Modifier
                .fillMaxHeight()
                .width(2.dp)
                .offset { IntOffset(x.toInt(), 0) }
                .background(MaterialTheme.colorScheme.primary)
        )
        Box(
            Modifier
                .fillMaxHeight()
                .width(56.dp)
                .offset { IntOffset((x - halfTargetPx).toInt(), 0) }
                .pointerInput(widthPx, halfTargetPx) {
                    // change.position is relative to this 56dp target, so add
                    // its left edge back to get a frame-relative fraction.
                    val leftEdge = x - halfTargetPx
                    detectDragGestures { change, _ ->
                        onSplit(((change.position.x + leftEdge) / widthPx)
                            .coerceIn(0.02f, 0.98f))
                    }
                }
        )
    }
}

@Composable
private fun TopBar(onBack: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 40.dp, start = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBack) {
            Icon(
                Icons.Default.ArrowBack,
                contentDescription = stringResource(R.string.review_retake)
            )
        }
    }
}

@Composable
private fun InfoPanel(
    result: CaptureResult,
    hasEnhanced: Boolean,
    onShare: () -> Unit,
    onSave: () -> Unit,
    saved: Boolean,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.padding(bottom = 28.dp, start = 16.dp, end = 16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f)
        ),
        shape = RoundedCornerShape(20.dp)
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    stringResource(R.string.review_frames_used, result.framesUsed),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "×%.2f".format(result.zoomRatio),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(
                    R.string.review_timings_full,
                    result.mergeMs, result.srMs, result.processingMs
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (hasEnhanced && result.srBackend.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "${result.srBackend} · ${result.srTiles} tiles",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = onShare, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Default.Share, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.review_share))
                }
                OutlinedButton(
                    onClick = onSave,
                    enabled = !saved,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        if (saved) stringResource(R.string.review_saved)
                        else stringResource(R.string.review_save)
                    )
                }
            }
        }
    }
}
