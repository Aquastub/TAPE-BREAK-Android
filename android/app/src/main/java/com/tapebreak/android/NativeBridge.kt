package com.tapebreak.android

/**
 * JNI boundary for the real physical VHS engine.
 *
 * Frames are packed RGB24 at the active NTSC raster size (754x480).
 * Each call accepts at most 16 frames to keep native and managed memory bounded.
 */
internal object NativeBridge {
    const val WIDTH = 754
    const val HEIGHT = 480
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
            // The UI shell can still be opened while the native build is unavailable.
        }
        isAvailable = loaded
        engineInfo = info
    }

    fun createSession(): VhsSession {
        check(isAvailable) { "Native VHS engine is unavailable" }
        return VhsSession(nativeCreateSession())
    }

    private external fun nativeEngineInfo(): String
    private external fun nativeCreateSession(): Long
    private external fun nativeProcessFrames(
        handle: Long,
        rgb24Frames: ByteArray,
        frameCount: Int,
        finish: Boolean
    ): ByteArray
    private external fun nativeDestroySession(handle: Long)

    class VhsSession internal constructor(private var handle: Long) : AutoCloseable {
        /**
         * Submits 1..16 RGB24 frames and returns any frames the engine has completed.
         * The final call must set finish=true to flush the engine's temporal look-ahead.
         */
        fun process(rgb24Frames: ByteArray, frameCount: Int, finish: Boolean = false): ByteArray {
            check(handle != 0L) { "VHS session is closed" }
            require(frameCount in 0..16) { "Submit at most 16 frames per call" }
            return nativeProcessFrames(handle, rgb24Frames, frameCount, finish)
        }

        override fun close() {
            if (handle != 0L) {
                nativeDestroySession(handle)
                handle = 0L
            }
        }
    }
}
