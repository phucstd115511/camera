package com.magiccam.util

import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.ExifInterface

/** Returns the clockwise rotation component of an image's EXIF orientation. */
internal fun exifRotationDegrees(path: String): Int = runCatching {
    val orientation = ExifInterface(path).getAttributeInt(
        ExifInterface.TAG_ORIENTATION,
        ExifInterface.ORIENTATION_NORMAL
    )
    when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90,
        ExifInterface.ORIENTATION_TRANSPOSE -> 90
        ExifInterface.ORIENTATION_ROTATE_180 -> 180
        ExifInterface.ORIENTATION_ROTATE_270,
        ExifInterface.ORIENTATION_TRANSVERSE -> 270
        else -> 0
    }
}.getOrDefault(0)

/** Returns a bitmap with all eight EXIF orientations applied to its pixels. */
internal fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
    val width = bitmap.width.toFloat()
    val height = bitmap.height.toFloat()
    val transform = when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> floatArrayOf(
            -1f, 0f, width,
            0f, 1f, 0f,
            0f, 0f, 1f
        )
        ExifInterface.ORIENTATION_ROTATE_180 -> floatArrayOf(
            -1f, 0f, width,
            0f, -1f, height,
            0f, 0f, 1f
        )
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> floatArrayOf(
            1f, 0f, 0f,
            0f, -1f, height,
            0f, 0f, 1f
        )
        ExifInterface.ORIENTATION_TRANSPOSE -> floatArrayOf(
            0f, 1f, 0f,
            1f, 0f, 0f,
            0f, 0f, 1f
        )
        ExifInterface.ORIENTATION_ROTATE_90 -> floatArrayOf(
            0f, -1f, height,
            1f, 0f, 0f,
            0f, 0f, 1f
        )
        ExifInterface.ORIENTATION_TRANSVERSE -> floatArrayOf(
            0f, -1f, height,
            -1f, 0f, width,
            0f, 0f, 1f
        )
        ExifInterface.ORIENTATION_ROTATE_270 -> floatArrayOf(
            0f, 1f, 0f,
            -1f, 0f, width,
            0f, 0f, 1f
        )
        else -> return bitmap
    }
    return Bitmap.createBitmap(
        bitmap,
        0,
        0,
        bitmap.width,
        bitmap.height,
        Matrix().apply { setValues(transform) },
        true
    ).also { oriented ->
        if (oriented !== bitmap && !bitmap.isRecycled) bitmap.recycle()
    }
}
