# Mobile Motion Amplification (MMA) — Samsung Galaxy S25 Ultra

Offline, on-device **Eulerian Video Magnification (EVM)** and **FFT Vibration Spectrum Analyzer** for Android, built in **Kotlin (Jetpack Compose, MVVM, Coroutines/StateFlow, Camera2, MediaCodec, WorkManager)** and **C++20 (Android NDK r27, OpenCV 4.10, and Vulkan 1.3 Compute Shaders)**.

Engineered specifically for the **Samsung Galaxy S25 Ultra** (`Snapdragon 8 Elite` Oryon CPU, `Adreno 830` GPU, `12 GB RAM`, `120 Hz` LTPO Dynamic AMOLED 2X, and `S Pen`).

---

## Key Capabilities

1. **S25 Ultra Pro Capture Mode (Camera2)**
   - Explicit physical rear lens switcher: **1x Main (200 MP, ~24 mm)**, **3x Telephoto (10 MP, ~67 mm)**, and **5x Periscope Telephoto (50 MP, ~111 mm)**.
   - High-speed vibration capture presets:
     - `1080p @ 240 fps` (Nyquist vibration analysis up to **120 Hz**)
     - `4K @ 120 fps` (high spatial detail up to **60 Hz**, targeted for 1x Main and 5x Periscope)
   - Automatic signal-preserving locks on record start: **AE Lock**, **AF Lock**, **AWB Lock**, plus **EIS Off** and **OIS Off** so camera stabilization never damps subtle structural/mechanical vibrations.
   - Configurable **3–5 second** auto-stop clip timer (default `4 s`) and Gallery video import with a **Trim RangeSlider**.

2. **S Pen Precision ROI & FFT Frequency (Hz) Analyzer**
   - Supports **S Pen stylus** (`MotionEvent.TOOL_TYPE_STYLUS`, hover reticle, floating **4x Magnified Loupe** offset above pen tip) and finger touch.
   - Two probe modes: **ROI Box** (for 4K ROI Crop & ensemble FFT) and **Crosshair** (localized 3x3 patch probe).
   - Native C++ multi-cell detrended Hann-windowed Welch FFT (`cv::dft`) with parabolic peak interpolation for sub-bin dominant frequency detection (Hz), interactive Compose spectrum chart, and one-tap **Lock Band to Peak (±15%)**.

3. **Low-RAM Streaming On-Device EVM (Vulkan Adreno 830 + OpenCV C++ NEON)**
   - Sequential `MediaExtractor` + `MediaCodec` (`YUV_420_888`) decode $\rightarrow$ JNI direct `ByteBuffer` $\rightarrow$ C++ EVM $\rightarrow$ hardware `MediaCodec` (`HEVC`/`AVC`) encode + `MediaMuxer` (never loads full video into RAM).
   - **Laplacian Pyramid (`3–5` levels) + 2nd-Order Butterworth Bandpass IIR Filter** using **Direct Form II Transposed (DF2T)** state equations (only 2 float32 state pyramids in memory; zero DC startup flash).
   - Runtime toggle for **Vulkan 1.3 Compute Shaders** (`local_size_x = 16, local_size_y = 4` wave64 workgroups with GPU-resident IIR state buffers for Adreno 830), automatically falling back to multithreaded **OpenCV C++ (`cv::parallel_for_` + ARM NEON)** if Vulkan compute is unavailable.
   - Runs inside a `WorkManager` `CoroutineWorker` promoted to a `mediaProcessing` foreground notification with live `%` progress, FPS telemetry, and instant cooperative cancellation.

4. **120 Hz Comparison Player & Engineering Exports**
   - Requests 120 Hz display refresh rate (`preferredDisplayModeId`) and synchronizes Original vs. Magnified video in **Split-Screen Wipe Slider** or **Side-by-Side** mode with `1.0x`, `0.5x`, `0.25x`, and `0.125x` slow-motion controls.
   - Exports magnified **MP4** (true capture FPS or optional 30 fps baked slow-motion) to `Movies/MotionAmplification`, plus **Spectrum CSV** and **Diagnostic Spectrum PNG** to `Downloads` / `Pictures`.

---

## Project Folder Structure

```text
Mobile-Motion-Amplification-MMA-/
├── build.gradle.kts
├── settings.gradle.kts
├── gradle.properties
├── gradle/libs.versions.toml
├── scripts/setup_opencv.sh
└── app/
    ├── build.gradle.kts
    └── src/
        ├── main/
        │   ├── AndroidManifest.xml
        │   ├── cpp/
        │   │   ├── CMakeLists.txt
        │   │   ├── EvmTypes.h
        │   │   ├── IirBandpassFilter.h
        │   │   ├── OpenCvEvmEngine.{h,cpp}
        │   │   ├── VulkanEvmEngine.{h,cpp}
        │   │   ├── FftSpectrumAnalyzer.{h,cpp}
        │   │   ├── evm_jni.cpp
        │   │   └── shaders/
        │   │       ├── pyr_down.comp
        │   │       ├── pyr_laplacian.comp
        │   │       ├── iir_amplify.comp
        │   │       └── pyr_up_add.comp
        │   └── java/com/mma/s25ultra/
        │       ├── MmaApplication.kt
        │       ├── MainActivity.kt
        │       ├── domain/model/
        │       ├── camera/
        │       ├── nativebridge/
        │       ├── processing/
        │       └── ui/
        └── test/java/com/mma/s25ultra/
```

---

## Exact Setup & Build Instructions (OpenCV Android SDK + NDK)

### Prerequisites
- **JDK 17 or 21** (`JAVA_HOME` pointing to OpenJDK 17/21, or Android Studio Ladybug / Meerkat bundled JBR)
- **Android SDK** (`compileSdk = 35`, `build-tools;35.0.0`)
- **Android NDK r27** (`ndk;27.2.12479018`) — includes `glslc` for offline Vulkan compute shader SPIR-V compilation and Android 15 16 KB page-size alignment
- **CMake 3.22.1+** (`cmake;3.22.1`)

### Option A: Automated Setup Script (Recommended — Linux / macOS / WSL)

1. Install required Android SDK/NDK components if not yet installed:
   ```bash
   sdkmanager --install "platforms;android-35" "build-tools;35.0.0" "ndk;27.2.12479018" "cmake;3.22.1"
   ```
2. Run the OpenCV 4.10.0 Android SDK provisioning script from the repository root:
   ```bash
   chmod +x scripts/setup_opencv.sh
   ./scripts/setup_opencv.sh
   ```
   This downloads `opencv-4.10.0-android-sdk.zip`, extracts it to `sdk/opencv`, verifies `sdk/opencv/sdk/native/jni/OpenCVConfig.cmake`, and writes `opencv.dir=/absolute/path/to/sdk/opencv` into `local.properties`.

3. Build the debug APK and run unit tests:
   ```bash
   ./gradlew testDebugUnitTest assembleDebug
   ```

### Option B: Manual Setup in Android Studio (Windows / macOS / Linux)

1. Download **OpenCV 4.10.0 Android SDK** (`opencv-4.10.0-android-sdk.zip`) from [OpenCV Releases](https://github.com/opencv/opencv/releases/tag/4.10.0) and extract it anywhere on disk (e.g., `C:\Android\OpenCV-android-sdk` or `~/sdk/opencv`).
2. In Android Studio, open **Tools → SDK Manager → SDK Tools** and install:
   - **NDK (Side by side) 27.2.12479018**
   - **CMake 3.22.1**
3. Create or edit `local.properties` in the project root:
   ```properties
   sdk.dir=/path/to/Android/Sdk
   opencv.dir=/path/to/OpenCV-android-sdk
   ```
   *(Alternatively, export the `OPENCV_ANDROID_SDK=/path/to/OpenCV-android-sdk` environment variable.)*
4. Click **Sync Project with Gradle Files** and **Run 'app'** onto a connected **Samsung Galaxy S25 Ultra**.
