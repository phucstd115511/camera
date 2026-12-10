package com.magiccam

import android.app.Application
import com.magiccam.native.NativeBridge

/**
 * Application singleton. Loads the native library eagerly so the first
 * capture does not pay the dlopen cost on the critical path.
 */
class ZoomForgeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        try {
            NativeBridge.loadLibrary()
        } catch (e: UnsatisfiedLinkError) {
            // Native lib missing (e.g. debug build without NDK). Capture path
            // will report a clean error instead of crashing the whole app.
            android.util.Log.w("MagicCam/App", "Native library unavailable: ${e.message}")
        }
    }
}