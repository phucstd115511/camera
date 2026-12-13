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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Review screen: draggable Before/After divider (merged vs. AI-enhanced),
 * pinch-to-zoom for pixel peeping, per-stage timings, real Share/Save.
 *
 * Bitmaps are decoded from disk with power-of-two downsampling and reclaimed by
 * GC once Compose finishes drawing. Temp capture files are deleted on destroy; a saved
 * copy lives on in MediaStore.
 */
class ReviewActivity : ComponentActivity() {

    companion object {
        const val EXTRA_RESULT = "extra_result"
        /** Caps each decoded preview at about 16 MiB in ARGB_8888. */
        const val MAX_DECODE_EDGE = 2048
        private const val TAG = "MAGICCAM_SR"
    }

    @Volatile private var saveOperationActive = false
    private var pendingSavePermissionResult: ((Boolean) -> Unit)? = null
    private data class SaveOutcome(val success: Boolean, val reason: String? = null)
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
                    onShare = { path ->
                        val file = File(path)
                        if (path.isBlank() || !file.isFile) {
                            Toast.makeText(
                                this@ReviewActivity,
                                R.string.review_file_missing,
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            try {
                                Log.i(
                                    TAG,
                                    "review share path=${file.name} bytes=${file.length()}"
                                )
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
                            } catch (error: Throwable) {
                                Log.e(TAG, "Share failed: ${error.message ?: error.javaClass.simpleName}", error)
                                Toast.makeText(
                                    this@ReviewActivity,
                                    R.string.review_share_failed,
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    },
                    onSave = { path ->
                        if (!saved && !saving && !savePermissionPending) {
                            val file = File(path)
                            if (path.isBlank() || !file.isFile) {
                                Toast.makeText(
                                    this@ReviewActivity,
                                    R.string.review_file_missing,
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                val save: () -> Unit = {
                                    saving = true
                                    saveOperationActive = true
                                    lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                        var outcome = SaveOutcome(false, "save did not complete")
                                        try {
                                            outcome = withContext(Dispatchers.IO + NonCancellable) {
                                                val dimensions = readImageDimensions(path)
                                                Log.i(
                                                    TAG,
                                                    "review save start path=${file.name} dimensions=${dimensions?.first}x${dimensions?.second} " +
                                                        "bytes=${file.length()} target=${if (result.mediaStoreUri.isBlank()) "new-item" else "existing-item"}"
                                                )
                                                val selectedAiResult = result.enhancedPath.isNotBlank() &&
                                                    path == result.enhancedPath
                                                if (selectedAiResult || result.mediaStoreUri.isBlank()) {
                                                    // Write AI output as a new item; never truncate the
                                                    // ordinary CameraX still that is already in MediaStore.
                                                    saveToMediaStore(path)
                                                } else {
                                                    Log.i(
                                                        TAG,
                                                        "ordinary photo already saved uri=${result.mediaStoreUri}; " +
                                                            "no overwrite needed"
                                                    )
                                                    SaveOutcome(true)
                                                }
                                            }
                                        } catch (error: CancellationException) {
                                            throw error
                                        } catch (error: Throwable) {
                                            outcome = SaveOutcome(
                                                false,
                                                error.message?.takeIf(String::isNotBlank)
                                                    ?: error.javaClass.simpleName
                                            )
                                            Log.e(TAG, "Save failed: ${outcome.reason}", error)
                                        } finally {
                                            saveOperationActive = false
                                            if (isFinishing) cleanupCaptureFiles()
                                        }
                                        if (!isFinishing && !isDestroyed) {
                                            saving = false
                                            saved = outcome.success
                                            if (!outcome.success) {
                                                Toast.makeText(
                                                    this@ReviewActivity,
                                                    getString(
                                                        R.string.review_save_failed_reason,
                                                        outcome.reason ?: "unknown error"
                                                    ),
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            }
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
    private fun saveToMediaStore(path: String): SaveOutcome {
        val source = File(path)
        if (!source.isFile) return SaveOutcome(false, "selected image file is missing")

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
                Log.w(TAG, "Could not update saved photo orientation metadata", error)
            }
            val dimensions = readImageDimensions(path)
            val dimensionsLabel = dimensions?.let { "${it.first}x${it.second}" } ?: "unknown"
            Log.i(
                TAG,
                "review save completed path=${source.name} dimensions=$dimensionsLabel " +
                    "bytes=${source.length()} uri=$insertedUri"
            )
            SaveOutcome(true)
        } catch (error: Throwable) {
            val reason = error.message?.takeIf(String::isNotBlank) ?: error.javaClass.simpleName
            Log.e(TAG, "Could not save photo: $reason", error)
            uri?.let { insertedUri ->
                runCatching { contentResolver.delete(insertedUri, null, null) }
                    .onFailure { deleteError ->
                        Log.e(TAG, "Could not remove incomplete MediaStore photo", deleteError)
                    }
            }
            SaveOutcome(false, reason)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Do not remove a source file while a save is reading it. The save
        // coroutine performs this cleanup after its non-cancellable copy ends.
        if (isFinishing && !saveOperationActive) cleanupCaptureFiles()
    }

    private fun cleanupCaptureFiles() {
        runCatching {
            cacheDir.listFiles { file ->
                file.isFile && file.name.startsWith("magiccam_") &&
                    file.extension.equals("jpg", ignoreCase = true)
            }?.forEach { file ->
                if (!file.delete()) Log.w(TAG, "Could not delete temporary capture ${file.name}")
            }
        }.onFailure { error ->
            Log.w(TAG, "Could not clean up temporary capture files", error)
        }
    }
}

private const val REVIEW_TAG = "MAGICCAM_SR"

private data class PreviewDecode(
    val bitmap: Bitmap? = null,
    val loading: Boolean = true,
    val sourceWidth: Int = 0,
    val sourceHeight: Int = 0,
    val sampleSize: Int = 1,
    val displayWidth: Int = 0,
    val displayHeight: Int = 0,
    val error: String? = null
)

@Composable
private fun ReviewContent(
    result: CaptureResult,
    onBack: () -> Unit,
    onShare: (String) -> Unit,
    onSave: (String) -> Unit,
    saved: Boolean,
    saving: Boolean
) {
    var split by remember { mutableFloatStateOf(0.5f) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    val before = rememberDecode(result.sourcePath)
    val after = rememberDecode(result.enhancedPath)
    val beforeBitmap = before.bitmap
    val afterBitmap = after.bitmap
    val comparing = beforeBitmap != null && afterBitmap != null
    val shown = afterBitmap ?: beforeBitmap
    // If enhanced preview decoding fails or is still in progress, all actions
    // use the ordinary image rather than exporting an unviewable AI file.
    val selectedPath = if (afterBitmap != null && result.enhancedPath.isNotBlank()) {
        result.enhancedPath
    } else {
        result.sourcePath
    }

    // Do not call Bitmap.recycle() manually on bitmaps handed to Compose Image:
    // changing keys (e.g., when afterBitmap finishes decoding while beforeBitmap
    // is still rendered) or closing ReviewActivity while RenderThread draws the
    // previous frame would recycle a bitmap still referenced by Canvas/DisplayList.
    val shownImage = remember(shown) { shown?.asImageBitmap() }
    val beforeImage = remember(beforeBitmap) { beforeBitmap?.asImageBitmap() }

    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .clipToBounds()
    ) {
        if (shownImage == null) {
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
                    bitmap = shownImage,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = zoomLayer
                )
                if (comparing && beforeImage != null) {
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
                            bitmap = beforeImage,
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
            hasEnhanced = afterBitmap != null,
            enhancedLoading = after.loading,
            enhancedDecodeError = after.error,
            onShare = { onShare(selectedPath) },
            onSave = { onSave(selectedPath) },
            saved = saved,
            saving = saving,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }
}

/** Decode off the UI thread and free a late bitmap if this Activity leaves. */
@Composable
private fun rememberDecode(path: String): PreviewDecode {
    val decoded by produceState(
        initialValue = PreviewDecode(loading = path.isNotBlank()),
        key1 = path
    ) {
        val producerJob = currentCoroutineContext()[Job]
        var result: PreviewDecode? = null
        try {
            result = if (path.isBlank()) {
                PreviewDecode(loading = false, error = "image path is empty")
            } else {
                withContext(Dispatchers.IO + NonCancellable) { decodeCapped(path) }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            result = PreviewDecode(
                loading = false,
                error = error.message?.takeIf(String::isNotBlank)
                    ?: error.javaClass.simpleName
            )
            Log.e(REVIEW_TAG, "Review decode failed path=$path reason=${result?.error}", error)
        } finally {
            val completed = result ?: PreviewDecode(
                loading = false,
                error = "preview decode was interrupted"
            )
            if (producerJob?.isActive == true) value = completed
            else completed.bitmap?.let { if (!it.isRecycled) it.recycle() }
        }
    }
    return decoded
}

private fun decodeCapped(path: String): PreviewDecode {
    var decodedBitmap: Bitmap? = null
    var sourceWidth = 0
    var sourceHeight = 0
    var sample = 1
    try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        sourceWidth = bounds.outWidth
        sourceHeight = bounds.outHeight
        if (sourceWidth <= 0 || sourceHeight <= 0) {
            val reason = "image bounds are invalid or unreadable"
            Log.e(REVIEW_TAG, "review decode failed path=$path source=${sourceWidth}x$sourceHeight reason=$reason")
            return PreviewDecode(
                loading = false,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                error = reason
            )
        }

        val longestEdge = maxOf(sourceWidth, sourceHeight)
        while ((longestEdge.toLong() + sample.toLong() - 1L) / sample >
            ReviewActivity.MAX_DECODE_EDGE.toLong() &&
            sample <= Int.MAX_VALUE / 2
        ) {
            sample *= 2
        }
        val decoded = BitmapFactory.decodeFile(
            path,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inScaled = false
            }
        ) ?: throw IllegalStateException("BitmapFactory returned no preview bitmap")
        decodedBitmap = decoded

        if (maxOf(decoded.width, decoded.height) > ReviewActivity.MAX_DECODE_EDGE) {
            throw IllegalStateException(
                "decoded preview edge ${maxOf(decoded.width, decoded.height)} exceeds " +
                    ReviewActivity.MAX_DECODE_EDGE
            )
        }
        val orientation = android.media.ExifInterface(path).getAttributeInt(
            android.media.ExifInterface.TAG_ORIENTATION,
            android.media.ExifInterface.ORIENTATION_NORMAL
        )
        val oriented = applyExifOrientation(decoded, orientation)
        decodedBitmap = oriented
        val displayWidth = oriented.width
        val displayHeight = oriented.height
        Log.i(
            REVIEW_TAG,
            "review preview decoded path=${File(path).name} source=${sourceWidth}x$sourceHeight " +
                "sample=$sample decoded=${oriented.width}x${oriented.height} " +
                "display=${displayWidth}x${displayHeight} bytes=${oriented.byteCount} " +
                "maxEdge=${ReviewActivity.MAX_DECODE_EDGE} exifOrientation=$orientation"
        )
        return PreviewDecode(
            bitmap = oriented,
            loading = false,
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            sampleSize = sample,
            displayWidth = displayWidth,
            displayHeight = displayHeight
        )
    } catch (error: Throwable) {
        decodedBitmap?.let { if (!it.isRecycled) it.recycle() }
        val reason = error.message?.takeIf(String::isNotBlank) ?: error.javaClass.simpleName
        Log.e(
            REVIEW_TAG,
            "review decode failed path=$path source=${sourceWidth}x$sourceHeight " +
                "sample=$sample reason=$reason",
            error
        )
        return PreviewDecode(
            loading = false,
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            sampleSize = sample,
            error = reason
        )
    }
}

private fun readImageDimensions(path: String): Pair<Int, Int>? {
    if (path.isBlank()) return null
    return try {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, options)
        if (options.outWidth > 0 && options.outHeight > 0) {
            options.outWidth to options.outHeight
        } else {
            null
        }
    } catch (error: Throwable) {
        Log.w(REVIEW_TAG, "Could not read JPEG bounds path=$path", error)
        null
    }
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
    enhancedLoading: Boolean,
    enhancedDecodeError: String?,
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
                !hasEnhanced && !enhancedLoading -> stringResource(
                    R.string.review_ai_preview_failed,
                    enhancedDecodeError ?: "could not decode the enhanced preview"
                )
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
