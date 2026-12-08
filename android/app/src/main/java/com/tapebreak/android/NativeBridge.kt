package com.tapebreak.android

/**
 * Narrow JNI boundary. Keep Android framework types out of the Rust simulation core.
 */
internal object NativeBridge {
    val isAvailable: Boolean
    val engineInfo: String

    init {
        var loaded = false
        var info = "Native VHS engine is not installed in this build."
        try {
            System.loadLibrary("tapebreak_android")
            loaded = true
            info = nativeEngineInfo()
        } catch (_: UnsatisfiedLinkError) {
            // The UI remains usable while developing the Android shell without the NDK artifact.
        }
        isAvailable = loaded
        engineInfo = info
    }

    private external fun nativeEngineInfo(): String
}
