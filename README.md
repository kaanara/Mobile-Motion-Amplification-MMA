# Mobile Motion Amplification (Motion Amplifier)

Offline, on-device **Eulerian Video Magnification (EVM)**, **Spatial FFT Vibration Heatmap**, and **FFT Spectrum Analyzer** for **Android 10+ (API 29+, targetSdk 36)** phones, built in **Kotlin (Jetpack Compose, MVVM, Coroutines/Channels, Camera2, MediaCodec, WorkManager, ML Kit)** and **C++20 (Android NDK r27, OpenCV 4.10, and GPU-Direct Vulkan 1.0+ Compute Shaders)**.

Works across suitable Android devices with automatic hardware capability profiling, dynamic camera/preset discovery, RAM-aware defaults, GPU-direct Vulkan compute shaders, and NEON-accelerated OpenCV CPU fallback.

---

## Prebuilt Beta APK

> **Download:** [releases/MotionAmplifier-v1.2.0-beta.2.apk](releases/MotionAmplifier-v1.2.0-beta.2.apk) (`v1.2.0-beta.2`, `versionCode 3`, `targetSdk 36`, signed multi-ABI release build for `arm64-v8a`, `armeabi-v7a`, and `x86_64`).
>
> *(Note: The R8-optimized signed release APK is tracked here because the unstripped fat debug APK exceeds GitHub's 100 MB single-file limit.)*

---

## Key Capabilities

1. **Dynamic Multi-OEM Camera2 Capture (`Capture` tab)**
   - Automatically enumerates and deduplicates real rear cameras (`0.5x/0.6x` ultrawide, `1x` wide, `2x/3x` telephoto, `5x` periscope) plus verified logical zoom fallbacks.
   - Probes each lens's supported presets (`1080p @ 240 fps`, `720p @ 240 fps`, `4K @ 120 fps`, `1080p @ 120 fps`, `4K @ 60 fps`, `1080p @ 60 fps`, `1080p @ 30 fps`, `720p @ 30 fps`) with validated preview & recording FPS ranges.
   - Locks **AE**, **AF**, and **AWB** and disables **OIS/EIS** wherever supported so stabilization never damps subtle structural vibrations.
   - Releases the camera cleanly on `ON_PAUSE` and tab changes, and supports Gallery video import on any device.

2. **Hardware Suitability Profiling & Privacy Transparency**
   - Top-bar pill (**Optimal** / **Compatible** / **Limited**) opens a **Device Capabilities** dialog showing chipset, RAM, Vulkan GPU vs. CPU engine, peak display Hz, rear lenses, max capture FPS / Nyquist limit, and RAM-aware defaults (`720p Fast` on `< 6 GB` RAM, `3 pyramid levels` on `< 4 GB`).
   - Top-bar info icon and in-app **Privacy Policy & Disclosures** dialog explain local processing, ML Kit SDK usage, non-medical disclaimers, and link to the hosted privacy policy ([docs/privacy-policy.html](docs/privacy-policy.html)).

3. **Full-Frame Precision ROI, Auto-Vibration Heatmap & Bio-ROI (`Analyze` tab)**
   - **Full-Frame Viewport:** Aspect-exact centered container fits portrait (`9:16` / tall screen), square, and landscape videos completely uncropped, with an **Expand / Compact** height toggle (`420 dp` ↔ `580 dp`) and live trimmed-start frame preview updates.
   - **Precision ROI & 4× Loupe:** Draggable L-bracket corners, move-box drag, parent scroll-lock, `48 dp` finger / `24 dp` stylus loupe clearance, and unobstructed below-frame telemetry bar.
   - **Auto-Vibration Heatmap:** Multi-core (`cv::parallel_for_`) native C++ Welch/Hann FFT spatial scan (`12×10` / `10×12` grid with cached pixel offsets) renders a toggleable thermal overlay and locks onto the strongest vibration hotspot in one tap.
   - **Contactless Pulse & Breathing Presets (Educational Only):** Uses offline **ML Kit Face Detection** (`16.1.7`) to auto-place forehead/cheek (`0.8–3.2 Hz`, green-channel rPPG) or upper-chest (`0.15–0.70 Hz`) ROIs. *(For educational visualization only — not a medical device.)*
   - **Flicker-Aware & AI Diagnostics:** Flags `50/60/100/120 Hz` lighting flicker (including aliased rates on `30/60 fps` video) with 1-tap flicker exclusion, identifies `1×/2×` harmonic pairs, and optionally runs on-device **Gemini Nano** via **ML Kit GenAI Prompt API** (`1.0.0`) where AICore is supported.

4. **High-Throughput 3-Stage Denoised EVM Engine (GPU-Direct Vulkan 1.0+ & OpenCV NEON)**
   - **3-Stage Concurrent Pipeline:** Parallel `MediaCodec` Decoder → Native EVM Engine → `MediaCodec` Encoder/`MediaMuxer` connected via 3-slot direct `ByteBuffer` channels, native C++ SIMD YUV plane copies (with single-pass NV12/NV21 interleaving), and throttled WorkManager progress IPCs.
   - **GPU-Direct Vulkan 1.0+ Shaders:** `yuv_ingest.comp`, `pyr_down.comp`, `pyr_laplacian.comp`, `iir_amplify.comp`, `pyr_up_add.comp`, and `yuv_pack_out.comp` perform rotation/crop/scaling, Stage-1 spatial denoising, pyramid transforms, DF2T IIR filtering, and I420 packing directly in `DEVICE_LOCAL` GPU buffers with `HOST_CACHED` readback and pre-recorded command buffers.
   - **3-Stage Denoiser (`Off` / `Balanced` / `Strong`):** Combines edge-preserving spatial luma pre-filtering + chroma smoothing, adaptive fine-pyramid shot-noise damping (bypassing level-0 IIR when `alphaY == 0`), and `smoothstep` temporal coring + Padé `fastTanh` soft saturation across both Vulkan and OpenCV NEON backends.

5. **Full-Frame Adaptive-Refresh Comparison Player & Exports (`Compare` tab)**
   - Full-frame synchronized Original vs. Magnified playback in **Split Wipe** or **Side-by-Side** mode (`60 / 90 / 120 / 144 Hz` display support, `1×`, `0.5×`, `0.25×`, `1/8×` slow-motion).
   - 2×2 export grid: **Save MP4** (native FPS or lossless `30 fps` slow-motion remux when `> 35 fps`), **Share MP4**, **Spectrum CSV**, and **Spectrum PNG**.

---

## Project Structure

```text
Mobile-Motion-Amplification-MMA-/
├── build.gradle.kts
├── settings.gradle.kts
├── gradle/libs.versions.toml
├── scripts/setup_opencv.sh
├── docs/{index.html,privacy-policy.html}
├── play-store-assets/ic_launcher_512.png
├── releases/MotionAmplifier-v1.2.0-beta.2.apk
└── app/
    ├── build.gradle.kts          # com.mma.motionamp, v1.2.0-beta.2, minSdk 29, targetSdk 36, R8, multi-ABI
    ├── proguard-rules.pro
    └── src/
        ├── main/
        │   ├── AndroidManifest.xml
        │   ├── cpp/
        │   │   ├── CMakeLists.txt
        │   │   ├── EvmTypes.h
        │   │   ├── I420FramePreprocessor.{h,cpp}
        │   │   ├── IirBandpassFilter.h
        │   │   ├── OpenCvEvmEngine.{h,cpp}
        │   │   ├── VulkanEvmEngine.{h,cpp}
        │   │   ├── FftSpectrumAnalyzer.{h,cpp}
        │   │   ├── evm_jni.cpp
        │   │   └── shaders/{yuv_ingest,pyr_down,pyr_laplacian,iir_amplify,pyr_up_add,yuv_pack_out}.comp
        │   └── java/com/mma/motionamp/
        │       ├── MmaApplication.kt
        │       ├── MainActivity.kt
        │       ├── ai/{BioRoiDetector,VibrationDiagnosticsEngine,VibrationHeatmapScanner}.kt
        │       ├── camera/{DeviceLensResolver,HighSpeedCamera2Controller}.kt
        │       ├── device/DeviceCapabilityDetector.kt
        │       ├── domain/model/
        │       ├── nativebridge/NativeEvmBridge.kt
        │       ├── processing/
        │       └── ui/{capture,analyze,compare,theme}/
        └── test/java/com/mma/motionamp/
```

---

## Setup & Build

### Prerequisites
- **JDK 17 or 21** *(Note: Gradle 8.10.2 does not support JDK 25; use JBR 21 or Temurin 17/21)*
- **Android SDK** (`platforms;android-36`, `build-tools;36.0.0`)
- **Android NDK r27** (`ndk;27.2.12479018`) — includes `glslc`
- **CMake 3.22.1** (`cmake;3.22.1`)
- **OpenCV 4.10.0 Android SDK** (`./scripts/setup_opencv.sh` or set `opencv.dir` in `local.properties`)

### Build & Test Commands

```zsh
export JAVA_HOME="$HOME/Library/Java/JavaVirtualMachines/jbr-21.0.13.1/Contents/Home"
export ANDROID_HOME="$HOME/Library/Android/sdk"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"

# Unit tests + Debug APK
./gradlew :app:testDebugUnitTest :app:assembleDebug --console=plain
adb install -r app/build/outputs/apk/debug/app-debug.apk

# Signed Release APK & Play Console App Bundle (requires keystore.properties or MMA_KEYSTORE_* env vars)
./gradlew :app:assembleRelease :app:bundleRelease --console=plain
```

> **Terms Notice:** On-device Gemini Nano (`com.google.mlkit:genai-prompt`) is optional and subject to the [ML Kit GenAI API Additional Terms of Service](https://developers.google.com/ml-kit/genai-terms).
