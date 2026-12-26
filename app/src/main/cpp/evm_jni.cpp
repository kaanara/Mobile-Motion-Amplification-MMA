#include <jni.h>
#include <android/log.h>
#include <vulkan/vulkan.h>
#include <memory>
#include <string>
#include <vector>

#include "EvmTypes.h"
#include "FftSpectrumAnalyzer.h"
#include "OpenCvEvmEngine.h"
#include "VulkanEvmEngine.h"

#define LOG_TAG "EvmJni"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

inline const char* cpuBackendLabel() {
#if defined(__aarch64__) || defined(__ARM_NEON)
    return "OpenCV C++20 NEON";
#else
    return "OpenCV C++20 CPU";
#endif
}

struct NativeEvmSession {
    mma::EvmConfig config{};
    mma::VulkanEvmEngine vulkanEngine{};
    mma::OpenCvEvmEngine openCvEngine{};
    bool usingVulkan = false;
    bool openCvInitialized = false;
    std::string backendName = "Uninitialized";
};

int rankPhysicalDeviceType(VkPhysicalDeviceType type) {
    switch (type) {
        case VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU: return 4;
        case VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU: return 3;
        case VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU: return 2;
        case VK_PHYSICAL_DEVICE_TYPE_OTHER: return 1;
        default: return 0; // Skip VK_PHYSICAL_DEVICE_TYPE_CPU software drivers
    }
}

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_mma_motionamp_nativebridge_NativeEvmBridge_nativeProbeVulkanGpuName(
    JNIEnv* env,
    jobject /* thiz */
) {
    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "MMA_Probe";
    appInfo.apiVersion = VK_API_VERSION_1_0;

    VkInstanceCreateInfo instInfo{};
    instInfo.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    instInfo.pApplicationInfo = &appInfo;

    VkInstance instance = VK_NULL_HANDLE;
    if (vkCreateInstance(&instInfo, nullptr, &instance) != VK_SUCCESS) {
        return env->NewStringUTF("");
    }

    uint32_t count = 0;
    std::string gpuName;
    int bestRank = 0;
    if (vkEnumeratePhysicalDevices(instance, &count, nullptr) == VK_SUCCESS && count > 0) {
        std::vector<VkPhysicalDevice> devs(count);
        vkEnumeratePhysicalDevices(instance, &count, devs.data());
        for (VkPhysicalDevice d : devs) {
            VkPhysicalDeviceProperties props{};
            vkGetPhysicalDeviceProperties(d, &props);
            if (props.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU) continue;

            const int rank = rankPhysicalDeviceType(props.deviceType);
            if (rank <= bestRank) continue;

            uint32_t qCount = 0;
            vkGetPhysicalDeviceQueueFamilyProperties(d, &qCount, nullptr);
            std::vector<VkQueueFamilyProperties> qProps(qCount);
            vkGetPhysicalDeviceQueueFamilyProperties(d, &qCount, qProps.data());
            bool hasCompute = false;
            for (const auto& q : qProps) {
                if (q.queueFlags & VK_QUEUE_COMPUTE_BIT) {
                    hasCompute = true;
                    break;
                }
            }
            if (hasCompute) {
                gpuName = props.deviceName;
                bestRank = rank;
            }
        }
    }
    vkDestroyInstance(instance, nullptr);
    return env->NewStringUTF(gpuName.c_str());
}

JNIEXPORT jlong JNICALL
Java_com_mma_motionamp_nativebridge_NativeEvmBridge_nativeCreateSession(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jint srcWidth,
    jint srcHeight,
    jint rotationDegrees,
    jboolean enableCrop,
    jint cropLeft,
    jint cropTop,
    jint cropWidth,
    jint cropHeight,
    jint outWidth,
    jint outHeight,
    jfloat fps,
    jfloat lowHz,
    jfloat highHz,
    jfloat alpha,
    jint pyramidLevels,
    jfloat chromaAttenuation,
    jfloat lambdaCutoff,
    jint denoiseStrength,
    jboolean preferVulkan
) {
    auto session = std::make_unique<NativeEvmSession>();
    mma::EvmConfig& cfg = session->config;
    cfg.srcWidth = srcWidth;
    cfg.srcHeight = srcHeight;
    cfg.rotationDegrees = rotationDegrees;
    cfg.enableCrop = (enableCrop == JNI_TRUE);
    cfg.cropLeft = cropLeft;
    cfg.cropTop = cropTop;
    cfg.cropWidth = cropWidth;
    cfg.cropHeight = cropHeight;
    cfg.outWidth = outWidth;
    cfg.outHeight = outHeight;
    cfg.fps = fps;
    cfg.lowHz = lowHz;
    cfg.highHz = highHz;
    cfg.alpha = alpha;
    cfg.pyramidLevels = pyramidLevels;
    cfg.chromaAttenuation = chromaAttenuation;
    cfg.lambdaCutoff = lambdaCutoff;
    cfg.denoiseStrength = denoiseStrength;
    cfg.preferVulkan = (preferVulkan == JNI_TRUE);

    if (cfg.preferVulkan && session->vulkanEngine.initialize(cfg)) {
        session->usingVulkan = true;
        session->openCvInitialized = false;
        session->backendName = "Vulkan (" + session->vulkanEngine.deviceName() + ")";
    } else {
        if (!session->openCvEngine.initialize(cfg)) {
            ALOGE("Failed initializing OpenCvEvmEngine");
            return 0L;
        }
        session->usingVulkan = false;
        session->openCvInitialized = true;
        session->backendName = cpuBackendLabel();
    }

    ALOGI("Created EVM session: %dx%d -> %dx%d, [%.1f..%.1f Hz] @ %.1f fps, alpha=%.1f, L=%d, denoise=%d, backend=%s",
          srcWidth, srcHeight, outWidth, outHeight, lowHz, highHz, fps, alpha, pyramidLevels,
          denoiseStrength, session->backendName.c_str());

    return reinterpret_cast<jlong>(session.release());
}

JNIEXPORT jboolean JNICALL
Java_com_mma_motionamp_nativebridge_NativeEvmBridge_nativeProcessFrameI420(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jobject inDirectBuffer,
    jobject outDirectBuffer
) {
    if (handle == 0L || inDirectBuffer == nullptr || outDirectBuffer == nullptr) {
        return JNI_FALSE;
    }
    auto* session = reinterpret_cast<NativeEvmSession*>(handle);

    const auto* inPtr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(inDirectBuffer));
    auto* outPtr = static_cast<uint8_t*>(env->GetDirectBufferAddress(outDirectBuffer));
    if (!inPtr || !outPtr) {
        ALOGE("Buffers passed to nativeProcessFrameI420 must be direct ByteBuffers");
        return JNI_FALSE;
    }

    if (session->usingVulkan) {
        if (session->vulkanEngine.processFrameI420(inPtr, outPtr)) {
            return JNI_TRUE;
        }
        ALOGE("Vulkan frame dispatch failed; lazily falling back to %s", cpuBackendLabel());
        session->vulkanEngine.release();
        session->usingVulkan = false;
        if (!session->openCvInitialized) {
            if (!session->openCvEngine.initialize(session->config)) {
                ALOGE("Lazy fallback OpenCvEvmEngine initialization failed");
                return JNI_FALSE;
            }
            session->openCvInitialized = true;
        }
        session->backendName = std::string(cpuBackendLabel()) + " (Fallback)";
    }

    if (!session->openCvInitialized) {
        if (!session->openCvEngine.initialize(session->config)) {
            return JNI_FALSE;
        }
        session->openCvInitialized = true;
    }

    const bool ok = session->openCvEngine.processFrameI420(inPtr, outPtr);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_mma_motionamp_nativebridge_NativeEvmBridge_nativeIsUsingVulkan(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    if (handle == 0L) return JNI_FALSE;
    const auto* session = reinterpret_cast<const NativeEvmSession*>(handle);
    return session->usingVulkan ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_mma_motionamp_nativebridge_NativeEvmBridge_nativeGetBackendName(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle
) {
    if (handle == 0L) return env->NewStringUTF("Inactive");
    const auto* session = reinterpret_cast<const NativeEvmSession*>(handle);
    return env->NewStringUTF(session->backendName.c_str());
}

JNIEXPORT void JNICALL
Java_com_mma_motionamp_nativebridge_NativeEvmBridge_nativeReleaseSession(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    if (handle == 0L) return;
    auto* session = reinterpret_cast<NativeEvmSession*>(handle);
    session->vulkanEngine.release();
    delete session;
}

JNIEXPORT jfloatArray JNICALL
Java_com_mma_motionamp_nativebridge_NativeEvmBridge_nativeAnalyzeEnsembleFft(
    JNIEnv* env,
    jobject /* thiz */,
    jfloatArray flatTimeSeries,
    jint numFrames,
    jint numCells,
    jfloat sampleRateFps,
    jfloat minSearchHz
) {
    if (flatTimeSeries == nullptr || numFrames < 16 || numCells < 1) {
        return env->NewFloatArray(0);
    }
    const jsize len = env->GetArrayLength(flatTimeSeries);
    if (len < numFrames * numCells) {
        return env->NewFloatArray(0);
    }

    jfloat* ptr = env->GetFloatArrayElements(flatTimeSeries, nullptr);
    if (!ptr) {
        return env->NewFloatArray(0);
    }

    const mma::FftSpectrumOutput spec = mma::FftSpectrumAnalyzer::analyzeEnsemble(
        ptr,
        numFrames,
        numCells,
        sampleRateFps,
        minSearchHz
    );
    env->ReleaseFloatArrayElements(flatTimeSeries, ptr, JNI_ABORT);

    const size_t H = spec.topHarmonicHz.size();
    const size_t B = spec.frequenciesHz.size();
    if (B == 0) {
        return env->NewFloatArray(0);
    }

    std::vector<float> packed;
    packed.reserve(5 + 3 * H + 3 * B);
    packed.push_back(spec.dominantFrequencyHz);
    packed.push_back(spec.dominantMagnitudeDb);
    packed.push_back(spec.snrDb);
    packed.push_back(static_cast<float>(H));
    for (size_t i = 0; i < H; ++i) {
        packed.push_back(spec.topHarmonicHz[i]);
        packed.push_back(spec.topHarmonicDb[i]);
        packed.push_back(spec.topHarmonicNorm[i]);
    }
    packed.push_back(static_cast<float>(B));
    packed.insert(packed.end(), spec.frequenciesHz.begin(), spec.frequenciesHz.end());
    packed.insert(packed.end(), spec.magnitudesNormalized.begin(), spec.magnitudesNormalized.end());
    packed.insert(packed.end(), spec.magnitudesDb.begin(), spec.magnitudesDb.end());

    jfloatArray result = env->NewFloatArray(static_cast<jsize>(packed.size()));
    if (result != nullptr) {
        env->SetFloatArrayRegion(result, 0, static_cast<jsize>(packed.size()), packed.data());
    }
    return result;
}

JNIEXPORT jfloatArray JNICALL
Java_com_mma_motionamp_nativebridge_NativeEvmBridge_nativeAnalyzeVibrationHeatmap(
    JNIEnv* env,
    jobject /* thiz */,
    jfloatArray flatTileCellSeries,
    jint numFrames,
    jint numTiles,
    jint cellsPerTile,
    jfloat sampleRateFps,
    jfloat minSearchHz
) {
    if (flatTileCellSeries == nullptr || numFrames < 16 || numTiles < 1 || cellsPerTile < 1) {
        return env->NewFloatArray(0);
    }
    const jsize len = env->GetArrayLength(flatTileCellSeries);
    if (len < numFrames * numTiles * cellsPerTile) {
        return env->NewFloatArray(0);
    }

    jfloat* ptr = env->GetFloatArrayElements(flatTileCellSeries, nullptr);
    if (!ptr) {
        return env->NewFloatArray(0);
    }

    const std::vector<mma::HeatmapTileOutput> tiles = mma::FftSpectrumAnalyzer::analyzeHeatmapGrid(
        ptr,
        numFrames,
        numTiles,
        cellsPerTile,
        sampleRateFps,
        minSearchHz
    );
    env->ReleaseFloatArrayElements(flatTileCellSeries, ptr, JNI_ABORT);

    if (tiles.empty()) {
        return env->NewFloatArray(0);
    }

    std::vector<float> packed;
    packed.reserve(tiles.size() * 3);
    for (const auto& t : tiles) {
        packed.push_back(t.score);
        packed.push_back(t.dominantHz);
        packed.push_back(t.snrDb);
    }

    jfloatArray result = env->NewFloatArray(static_cast<jsize>(packed.size()));
    if (result != nullptr) {
        env->SetFloatArrayRegion(result, 0, static_cast<jsize>(packed.size()), packed.data());
    }
    return result;
}

} // extern "C"
