# Android port

This document scopes the Android application without changing the existing desktop workflow.

## Goal

Bring the existing physical VHS simulation engine to Android. The Android app must process imported video with the Rust engine; it must not replace the model with a stack of visual filters. Camera capture is an input source, while imported photos and videos remain supported.

## Architecture

- **Android UI:** Kotlin with a native Android UI. The UI owns media picking, camera capture, presets, condition controls, preview, export destination, and render progress/cancellation.
- **Native bridge:** a small Rust Android library exposed through JNI. Keep JNI types and Android framework dependencies out of `vhsphys-core`.
- **Processing core:** reuse `vhsphys-core` directly. Start with the NTSC/PAL engine and the 8x RF-rate build as a mobile performance option; retain 12x as the quality/reference path when device resources permit.
- **Media I/O:** Android MediaCodec / MediaExtractor / MediaMuxer for decoding and encoding. Do not make the desktop CLI or its FFmpeg subprocesses a runtime dependency of the APK.
- **Storage:** use Android's Storage Access Framework / Photo Picker URIs. Do not assume filesystem paths for user media.
- **Rendering:** run processing off the UI thread, report progress, support cancellation, and write to a temporary output before publishing the completed video.

## Milestones

1. **Core portability:** verify that `vhsphys-core` builds for Android ABIs and identify any dependencies or code paths that need platform-specific handling.
2. **JNI proof of concept:** expose a narrow API for engine/version information, preset listing, session creation, frame submission, output retrieval, and cancellation. Keep parameter serialization versioned.
3. **Android shell:** create the Kotlin app, media selection, camera capture, settings, and preview/export screens.
4. **Media pipeline:** decode frames to the engine's required active raster, stream them through the native session, and encode the returned frames and processed audio.
5. **Device tuning:** benchmark on representative low-memory Android hardware; choose safe defaults, bounded frame queues, and clear memory-error handling.
6. **Release:** add ABI builds, APK packaging, instrumentation smoke tests, and documented limitations.

## First implementation constraints

- Do not load an entire video into memory. Stream frames through bounded queues.
- Do not run VHS simulation on the Android main thread.
- Do not silently fall back to a filter approximation if native processing fails.
- Keep the desktop PySide6 application and CLI working independently.
- Vulkan/GPU compute is a later optimization, not a prerequisite for the first working APK.
- Preserve the upstream PolyForm Noncommercial 1.0.0 terms and copyright notices. Commercial distribution requires separate permission from the rights holder.

## Open engineering questions

- Minimum Android API level and supported ABIs.
- Whether audio processing is included in the first APK milestone or initially copied unchanged.
- Whether the first release targets phone capture only, or also external video input and Android TV.
- Device-specific performance targets and the default RF rate.
