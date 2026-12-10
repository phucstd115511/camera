package com.magiccam.domain

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/**
 * UI state for the viewfinder HUD. Driven by [CameraEngine] through StateFlow.
 */
data class CameraUiState(
    val zoomRatio: Float = 1.0f,
    val zoomMin: Float = 1.0f,
    val zoomMax: Float = 1.0f,
    val focusDistance: Float = 0.0f,        // 0 = AF, >0 = manual dioptres
    val focusMode: FocusMode = FocusMode.Auto,
    val exposureTimeNs: Long = 0,           // 0 = auto
    val sensitivityIso: Int = 100,          // 100 = auto
    val evCompensation: Float = 0.0f,       // -10..+10 in 1/3 EV steps
    val shutterText: String = "Auto",
    val isoText: String = "Auto",
    val evText: String = "0.0",
    val burstCount: Int = 3,
    val aiEnhanceEnabled: Boolean = true,
    val processingState: ProcessingState = ProcessingState.Idle,
    val processingProgress: Int = 0,
    val lastError: String? = null,
    val availableCameras: List<CameraDescriptor> = emptyList(),
    val selectedCameraId: String = "",
    val cameraReady: Boolean = false,
    val hasFlashUnit: Boolean = false,
    val captureMode: CaptureMode = CaptureMode.Photo,
    val isRecording: Boolean = false,
    val lastVideoUri: String? = null,
    val lastVideoTimestampMs: Long = 0
)

enum class CaptureMode { Photo, Video }

enum class FocusMode { Auto, Manual, Locked }

enum class ProcessingState {
    Idle,
    CapturingBurst,
    AligningAndMerging,
    EnhancingAI,
    Done,
    Error
}

data class CameraDescriptor(
    val id: String,
    val lensFacing: Int // CameraCharacteristics.LENS_FACING_FRONT/BACK
)

/**
 * Result of a capture session, handed to the review screen.
 * Stores file paths (not Bitmaps) so it survives the Intent extra boundary
 * cheaply and avoids the bitmap-in-parcel anti-pattern.
 */
@Parcelize
data class CaptureResult(
    val sourcePath: String = "",
    val mergedPath: String = "",
    val enhancedPath: String = "",
    val processingMs: Long = 0,
    val mergeMs: Long = 0,
    val mergeFallbackReason: String = "",
    val srMs: Long = 0,
    val srBackend: String = "",
    val srTiles: Int = 0,
    val framesUsed: Int = 0,
    val cameraId: String = "",
    val zoomRatio: Float = 1.0f,
    val focusDistance: Float = 0.0f,
    val exposureTimeNs: Long = 0,
    val sensitivityIso: Int = 0,
    val evCompensation: Float = 0.0f,
    val srFallbackReason: String = "",
    val timestampMs: Long = System.currentTimeMillis(),
    val mediaStoreUri: String = ""
) : Parcelable
