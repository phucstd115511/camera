package com.magiccam.review

import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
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
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.magiccam.R
import com.magiccam.domain.CaptureResult
import com.magiccam.ui.theme.ZoomForgeTheme
import com.magiccam.util.applyExifOrientation
import com.magiccam.util.exifRotationDegrees
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
        /** Caps each decoded image at about 36 MiB in ARGB_8888. */
        const val MAX_DECODE_EDGE = 3072
    }

    private var pendingSavePermissionResult: ((Boolean) -> Unit)? = null
    private var savePermissionPending = false
    private lateinit var requestLegacyStoragePermission: ActivityResultLauncher<String>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestLegacyStoragePermission = registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            savePermissionPending = false
            val callback = pendingSavePermissionResult
            pendingSavePermissionResult = null
            callback?.invoke(granted)
        }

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
                var saving by remember { mutableStateOf(false) }
                val context = LocalContext.current
                ReviewContent(
                    result = result,
                    onBack = { finish() },
                    onShare = {
                        val path = result.enhancedPath.ifBlank { result.sourcePath }
                        val file = File(path)
                        if (path.isBlank() || !file.isFile) {
                            Toast.makeText(
                                this@ReviewActivity,
                                R.string.review_file_missing,
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            try {
                                val uri = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    file
                                )
                                context.startActivity(
                                    Intent.createChooser(
                                        Intent(Intent.ACTION_SEND).apply {
                                            type = "image/jpeg"
                                            putExtra(Intent.EXTRA_STREAM, uri)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        },
                                        getString(R.string.review_share)
                                    )
                                )
                            } catch (error: Exception) {
                                Log.e("ZoomForge/Review", "Share failed", error)
                                Toast.makeText(
                                    this@ReviewActivity,
                                    R.string.review_share_failed,
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    },
                    onSave = {
                        if (!saved && !saving && !savePermissionPending) {
                            val path = result.enhancedPath.ifBlank { result.sourcePath }
                            if (path.isBlank() || !File(path).isFile) {
                                Toast.makeText(
                                    this@ReviewActivity,
                                    R.string.review_file_missing,
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                val save = {
                                    saving = true
                                    lifecycleScope.launch {
                                        val success = withContext(Dispatchers.IO) {
                                            if (result.mediaStoreUri.isNotBlank()) {
                                                replaceMediaStorePhoto(result.mediaStoreUri, path)
                                            } else {
                                                saveToMediaStore(path)
                                            }
                                        }
                                        saving = false
                                        saved = success
                                        if (!success) {
                                            Toast.makeText(
                                                this@ReviewActivity,
                                                R.string.review_save_failed,
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                    }
                                }
                                val needsLegacyPermission = Build.VERSION.SDK_INT < 29 &&
                                    ContextCompat.checkSelfPermission(
                                        this@ReviewActivity,
                                        android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                                    ) != PackageManager.PERMISSION_GRANTED
                                if (needsLegacyPermission) {
                                    savePermissionPending = true
                                    pendingSavePermissionResult = { granted ->
                                        if (granted) save()
                                        else Toast.makeText(
                                            this@ReviewActivity,
                                            R.string.review_save_failed,
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                    requestLegacyStoragePermission.launch(
                                        android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                                    )
                                } else {
                                    save()
                                }
                            }
                        }
                    },
                    saved = saved,
                    saving = saving
                )
            }
        }
    }

    /** Replaces the camera's existing MediaStore item with the chosen review result. */
    private fun replaceMediaStorePhoto(uriString: String, path: String): Boolean {
        val source = File(path)
        if (!source.isFile) return false
        return try {
            val uri = Uri.parse(uriString)
            val output = contentResolver.openOutputStream(uri, "wt")
                ?: throw IllegalStateException("Could not open captured photo")
            output.use { stream -> source.inputStream().use { it.copyTo(stream) } }
            if (Build.VERSION.SDK_INT >= 29) {
                contentResolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                    null,
                    null
                )
            }
            runCatching {
                contentResolver.update(
                    uri,
                    ContentValues().apply {
                        put(MediaStore.Images.Media.ORIENTATION, exifRotationDegrees(path))
                    },
                    null,
                    null
                )
            }.onFailure { error ->
                Log.w("ZoomForge/Review", "Could not update photo orientation metadata", error)
            }
            true
        } catch (error: Exception) {
            Log.e("ZoomForge/Review", "Could not update captured photo", error)
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun legacyPicturesPath(displayName: String): String {
        val directory = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            "TenApp"
        )
        if (!directory.isDirectory && !directory.mkdirs()) {
            Log.w("ZoomForge/Review", "Could not create legacy photo directory: ${directory.absolutePath}")
        }
        return File(directory, displayName).absolutePath
    }

    /** Copies the result into the public Pictures/TenApp collection. */
    private fun saveToMediaStore(path: String): Boolean {
        val source = File(path)
        if (!source.isFile) return false

        val displayName = "ZoomForge_${System.currentTimeMillis()}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Images.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_PICTURES}/TenApp")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            } else {
                put(MediaStore.Images.Media.DATA, legacyPicturesPath(displayName))
            }
        }

        var uri: Uri? = null
        return try {
            val insertedUri = contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
            ) ?: throw IllegalStateException("MediaStore insert returned no URI")
            uri = insertedUri
            val output = contentResolver.openOutputStream(insertedUri, "w")
                ?: throw IllegalStateException("Could not open MediaStore output stream")
            output.use { stream -> source.inputStream().use { it.copyTo(stream) } }
            if (Build.VERSION.SDK_INT >= 29) {
                val publish = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                if (contentResolver.update(insertedUri, publish, null, null) <= 0) {
                    throw IllegalStateException("Could not publish saved photo")
                }
            }
            runCatching {
                contentResolver.update(
                    insertedUri,
                    ContentValues().apply {
                        put(MediaStore.Images.Media.ORIENTATION, exifRotationDegrees(path))
                    },
                    null,
                    null
                )
            }.onFailure { error ->
                Log.w("ZoomForge/Review", "Could not update saved photo orientation metadata", error)
            }
            true
        } catch (error: Exception) {
            Log.e("ZoomForge/Review", "Save failed", error)
            uri?.let { insertedUri ->
                runCatching { contentResolver.delete(insertedUri, null, null) }
            }
            false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Retain the capture files across a configuration change; remove them
        // when this review screen is actually dismissed.
        if (isFinishing) {
            runCatching {
                cacheDir.listFiles { file ->
                    file.isFile && file.name.startsWith("magiccam_") &&
                        file.extension.equals("jpg", ignoreCase = true)
                }?.forEach { it.delete() }
            }
        }
    }
}

@Composable
private fun ReviewContent(
    result: CaptureResult,
    onBack: () -> Unit,
    onShare: () -> Unit,
    onSave: () -> Unit,
    saved: Boolean,
    saving: Boolean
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
            saving = saving,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }
}

/** Decode each JPEG off the main thread and cap the longest bitmap edge. */
@Composable
private fun rememberDecode(path: String): Bitmap? {
    val decoded by produceState<Bitmap?>(initialValue = null, key1 = path) {
        value = withContext(Dispatchers.IO) { decodeCapped(path) }
    }
    return decoded
}

private fun decodeCapped(path: String): Bitmap? {
    if (path.isBlank()) return null
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null

        val longestEdge = maxOf(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (longestEdge / sample > ReviewActivity.MAX_DECODE_EDGE &&
            sample <= Int.MAX_VALUE / 2
        ) {
            sample *= 2
        }
        val decoded = BitmapFactory.decodeFile(
            path,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        ) ?: return@runCatching null
        val orientation = runCatching {
            android.media.ExifInterface(path).getAttributeInt(
                android.media.ExifInterface.TAG_ORIENTATION,
                android.media.ExifInterface.ORIENTATION_NORMAL
            )
        }.getOrDefault(android.media.ExifInterface.ORIENTATION_NORMAL)
        applyExifOrientation(decoded, orientation)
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
        val latestX = rememberUpdatedState(x)
        val latestOnSplit = rememberUpdatedState(onSplit)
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
                    // Read the latest split without restarting the gesture
                    // detector on every drag update.
                    detectDragGestures { change, _ ->
                        val leftEdge = latestX.value - halfTargetPx
                        latestOnSplit.value(
                            ((change.position.x + leftEdge) / widthPx)
                                .coerceIn(0.02f, 0.98f)
                        )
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
    saving: Boolean,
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
            val aiFallbackMessage = when {
                result.srFallbackReason.isNotBlank() -> stringResource(
                    R.string.review_ai_fallback,
                    result.srFallbackReason
                )
                result.enhancedPath.isBlank() -> stringResource(R.string.review_ai_not_applied)
                else -> null
            }
            aiFallbackMessage?.let { message ->
                Spacer(Modifier.height(8.dp))
                Text(
                    message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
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
                    enabled = !saved && !saving,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        when {
                            saved -> stringResource(R.string.review_saved)
                            saving -> stringResource(R.string.review_saving)
                            else -> stringResource(R.string.review_save)
                        }
                    )
                }
            }
        }
    }
}
