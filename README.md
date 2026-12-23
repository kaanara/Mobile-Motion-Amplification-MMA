# Mobile Motion Amplification (Motion Amplifier)

Offline, on-device **Eulerian Video Magnification (EVM)** and **FFT Vibration Spectrum Analyzer** for **Android 10+ (API 29+)** phones, built in **Kotlin (Jetpack Compose, MVVM, Coroutines/StateFlow, Camera2, MediaCodec, WorkManager)** and **C++20 (Android NDK r27, OpenCV 4.10, and portable Vulkan 1.0+ Compute Shaders)**.

Works across suitable Android devices (Qualcomm Snapdragon, Google Tensor, Samsung Exynos, MediaTek Dimensity, and `x86_64` emulators) with automatic hardware capability profiling, dynamic camera/preset discovery, RAM-aware defaults, and seamless Vulkan GPU → OpenCV CPU fallback.

---

## Key Capabilities

1. **Dynamic Multi-OEM Camera2 Capture (`Capture` tab)**
   - Automatically enumerates and deduplicates real rear cameras (`0.5x/0.6x` ultrawide, `1x` wide, `2x/3x` telephoto, `5x` periscope) plus verified logical zoom fallbacks.
   - Probes each lens's actual supported presets (`1080p @ 240 fps`, `720p @ 240 fps`, `4K @ 120 fps`, `1080p @ 120 fps`, `4K @ 60 fps`, `1080p @ 60 fps`, `1080p @ 30 fps`, `720p @ 30 fps`) with validated preview & recording FPS ranges.
   - Locks **AE**, **AF**, and **AWB** and disables **OIS/EIS** wherever supported so stabilization never damps subtle structural vibrations.
   - Releases the camera cleanly on `ON_PAUSE` and tab changes, and handles camera-less devices via direct Gallery import.

2. **Hardware Suitability Profiling**
   - Top-bar pill (**Optimal** / **Compatible** / **Limited**) opens a full **Device Capabilities** dialog showing chipset, RAM, Vulkan GPU vs. CPU engine, peak display Hz, rear lenses, max capture FPS / Nyquist limit, and advisories.
   - Applies RAM-aware defaults automatically (`720p Fast` on `< 6 GB` RAM, `3 pyramid levels` on `< 4 GB` / low-RAM devices).

3. **Touch & Stylus Precision ROI + FFT Spectrum Analyzer (`Analyze` tab)**
   - First-class finger touch UX (draggable L-bracket corner handles, move-box drag, scroll-lock while dragging, `48dp`-offset floating **4× loupe**) plus automatic stylus hover tracking (`24dp` offset) on stylus-capable devices.
   - Native C++ multi-cell detrended Hann-windowed FFT (`cv::dft`) with parabolic sub-bin interpolation and **tappable harmonic chips (`P1`, `P2`, `P3`)** to lock the bandpass filter around any detected peak.

4. **Low-RAM Streaming EVM Engine (Portable Vulkan 1.0+ + OpenCV C++20)**
   - Sequential `MediaExtractor` → `MediaCodec` (`cropRect`/stride/colorFormat-safe) → direct `ByteBuffer` JNI → C++20 EVM → `MediaCodecList`-verified encoder (`HW HEVC` → `HW AVC` → `SW AVC`) → `MediaMuxer`.
   - Portable `8×8` Vulkan compute shaders with hardware limit & `DEVICE_LOCAL` heap budget checks (`<= 45%`), coherent + non-coherent memory support, and lazy OpenCV fallback (avoids allocating unused CPU pyramids when Vulkan is active).
   - Multi-ABI native builds: **`arm64-v8a`**, **`armeabi-v7a`**, and **`x86_64`**.
   - Cancelable `WorkManager` foreground worker supporting Android 10–13, Android 14 (`dataSync`), and Android 15+ (`mediaProcessing`).

5. **Adaptive-Refresh Comparison Player & Exports (`Compare` tab)**
   - Requests the highest native display refresh rate (`60 / 90 / 120 / 144 Hz`) and synchronizes Original vs. Magnified playback in **Split Wipe** or **Side-by-Side** mode with `1×`, `0.5×`, `0.25×`, and `1/8×` slow-motion controls.
   - Clean 2×2 export grid: **Save MP4** (native FPS or lossless 30 fps slow-motion remux when `> 35 fps`), **Share MP4**, **Spectrum CSV**, and **Spectrum PNG** (stamped with the actual device model).

---

## Project Structure

```text
Mobile-Motion-Amplification-MMA-/
├── build.gradle.kts
├── settings.gradle.kts
├── gradle/libs.versions.toml
├── scripts/setup_opencv.sh
└── app/
    ├── build.gradle.kts          # com.mma.motionamp, minSdk 29, targetSdk 35, multi-ABI
    └── src/
        ├── main/
        │   ├── AndroidManifest.xml
        │   ├── cpp/
        │   │   ├── CMakeLists.txt
        │   │   ├── I420FramePreprocessor.{h,cpp}
        │   │   ├── OpenCvEvmEngine.{h,cpp}
        │   │   ├── VulkanEvmEngine.{h,cpp}
        │   │   ├── FftSpectrumAnalyzer.{h,cpp}
        │   │   ├── evm_jni.cpp
        │   │   └── shaders/{pyr_down,pyr_laplacian,iir_amplify,pyr_up_add}.comp
        │   └── java/com/mma/motionamp/
        │       ├── MmaApplication.kt
        │       ├── MainActivity.kt
        │       ├── device/DeviceCapabilityDetector.kt
        │       ├── domain/model/
        │       ├── camera/{DeviceLensResolver,HighSpeedCamera2Controller}.kt
        │       ├── nativebridge/NativeEvmBridge.kt
        │       ├── processing/
        │       └── ui/{capture,analyze,compare,theme}/
        └── test/java/com/mma/motionamp/
```

---

## Setup & Build

### Prerequisites
- **JDK 17 or 21** *(Note: Gradle 8.10.2 does not support JDK 25; use JBR 21 or Temurin 17/21)*
- **Android SDK** (`platforms;android-35`, `build-tools;35.0.0`)
- **Android NDK r27** (`ndk;27.2.12479018`) — includes `glslc`
- **CMake 3.22.1** (`cmake;3.22.1`)
- **OpenCV 4.10.0 Android SDK** (`./scripts/setup_opencv.sh` or set `opencv.dir` in `local.properties`)

### Build & Test Commands

```zsh
export JAVA_HOME="$HOME/Library/Java/JavaVirtualMachines/jbr-21.0.13.1/Contents/Home"
export ANDROID_HOME="$HOME/Library/Android/sdk"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"

./gradlew :app:testDebugUnitTest :app:assembleDebug --console=plain
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
