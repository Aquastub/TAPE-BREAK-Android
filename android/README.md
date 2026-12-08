# Android application

This directory contains the first Android application shell and JNI boundary for TAPE//BREAK.

## Current status

- Kotlin app shell with video picker and camera-app handoff.
- Rust JNI library crate linked to `vhsphys-core`.
- The UI deliberately keeps **PROCESS VHS** disabled. The streaming frame/audio pipeline is not implemented yet; loading the bridge is not the same as processing a video.

## Build the native library

Requirements: Android NDK, Rust stable, and `cargo-ndk`.

```sh
cargo install cargo-ndk
cd android/native
cargo ndk --target arm64-v8a --platform 26 \
  --out-dir ../app/src/main/jniLibs build --release
```

For additional ABIs, repeat with `armeabi-v7a` and `x86_64`.

## Build the APK

Open `android/` in Android Studio (or use Gradle 8.9+ with JDK 17):

```sh
gradle -p android assembleDebug
```

The Rust library must be built first so Gradle can package the matching `jniLibs/<abi>/libtapebreak_android.so`.

## Next

1. Verify the Rust core compiles for Android ABIs and resolve target-specific issues.
2. Add versioned JNI calls for session creation, frame input/output, and cancellation.
3. Implement bounded MediaCodec decode/encode queues; use content URIs rather than filesystem paths.
4. Add audio processing and export finalization.

## Native session API

The JNI bridge now exposes a stateful NTSC session:

- `NativeBridge.createSession()` creates a Rust `vhsphys_core::ntsc::pipeline::Session`.
- `VhsSession.process(rgb24Frames, frameCount, finish)` accepts up to 16 tightly packed RGB24 frames per call and returns zero or more processed RGB24 frames.
- The final call must set `finish = true` so the engine can flush its temporal look-ahead.
- Call `close()` when finished to release the native session.

The native API expects the engine's active NTSC raster (754x480), not arbitrary camera or source dimensions. A media decoder/resizer must convert frames to that raster before submission. This JNI layer is a processing primitive, not yet a complete file-to-file video pipeline; audio, MediaCodec integration, progress reporting, cancellation, and export are still pending.

## MediaCodec video export milestone

The app now has a file-to-file video processing path:

1. Select an input video with the Storage Access Framework.
2. Select an MP4 destination.
3. MediaExtractor reads the selected video track and MediaCodec decodes it.
4. Decoded YUV images are converted to RGB24 and resized to 754x480.
5. RGB frames are streamed one at a time through the native NTSC VHS session.
6. Returned frames are converted to flexible YUV input images and encoded as H.264 in an MP4 container.

**Current limitations:** this first export path is video-only. It does not copy or process audio, apply source rotation metadata, or offer a live preview. Codec/device compatibility varies; a device that cannot expose decoder YUV images or flexible YUV encoder input will report an export error. Processing runs on a worker thread and reports progress. The native engine and Android ARM64 build still require successful CI and on-device validation before this can be called a working release.
