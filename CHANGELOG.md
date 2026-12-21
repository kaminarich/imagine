# Changelog

All notable changes to this project are documented in this file.

## 1.2.0 — 2026-12-21

### Added
- About screen with app version, developer, GitHub links and open-source credits.
- On-device video upscaling with the same ncnn Vulkan engine used for images.
- Foreground service for video jobs with live progress, ETA and cancel.
- Automatic audio track passthrough; output saved to `Movies/Imagine`.
- Crash and exit trace export to Downloads for easier bug reports.

### Changed
- Video decoder now reads `MediaCodec` `ByteBuffer` output directly instead of `ImageReader`, reducing memory pressure and format issues.
- Video work runs as a `dataSync` foreground service, matching `compileSdk 34` requirements.
- Cloud mode now surfaces the real Replicate error message instead of a generic failure.

### Fixed
- Release native JNI arrays correctly when copying planes, preventing crashes on some devices.
- Bounds-check native video planes before access.
- Correct video duration units and clean up temporary files after failed or cancelled jobs.
- Use `MediaStore` URIs on API 26–28 when writing video output.
- Fix x4 upscale crash caused by drawing bitmaps over 100 MB into the display list.
- Fix `ApplicationExitInfo` API usage and harden service startup against foreground-service crashes.

## 1.1.0 — 2026-09-10

### Added
- App icon displayed beside the header title.
- MIT license, linked from the README.

## 1.0.0 — 2026-09-10

### Added
- Real-ESRGAN on-device upscaling via ncnn with Vulkan compute.
- Optional cloud mode backed by Replicate (Real-ESRGAN, CodeFormer, GFPGAN).
- Bundled models: `realesr-animevideov3` ×2/×3/×4, plus photo-grade `realesrgan-x4plus` and `x4plus-anime` fetched at build time.
- Before/after comparison slider.
- Scale by multiplier (2×/3×/4×) or exact target resolution.
- Save results to `Pictures/Imagine` through MediaStore.
- Skeuomorphic pastel UI.
