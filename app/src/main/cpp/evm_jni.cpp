#include <jni.h>
#include <android/log.h>
#include <vulkan/vulkan.h>
#include <algorithm>
#include <cstring>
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

void copyPlaneCroppedToLinear(
    const uint8_t* srcBase,
    int srcLimit,
    int rowStride,
    int pixelStride,
    int srcX,
    int srcY,
    int planeW,
    int planeH,
    int copyW,
    int copyH,
    uint8_t* dst
) {
    if (pixelStride == 1 && srcX == 0 && srcY == 0 &&
        rowStride == planeW && copyW == planeW && copyH == planeH &&
        srcLimit >= planeW * planeH) {
        std::memcpy(dst, srcBase, static_cast<size_t>(planeW) * static_cast<size_t>(planeH));
        return;
    }

    const int safeCopyH = std::min(copyH, planeH);
    const int safeCopyW = std::min(copyW, planeW);

    for (int row = 0; row < safeCopyH; ++row) {
        uint8_t* dstRow = dst + static_cast<size_t>(row) * static_cast<size_t>(planeW);
        const int rowStart = (srcY + row) * rowStride + srcX * pixelStride;
        if (rowStart < 0 || rowStart >= srcLimit) {
            std::memset(dstRow, 0, static_cast<size_t>(planeW));
            continue;
        }

        if (pixelStride == 1) {
            const int avail = std::min(safeCopyW, srcLimit - rowStart);
            std::memcpy(dstRow, srcBase + rowStart, static_cast<size_t>(avail));
            if (avail < planeW) {
                std::memset(dstRow + avail, 0, static_cast<size_t>(planeW - avail));
            }
        } else if (pixelStride == 2) {
            const int maxIdxW = (srcLimit - 1 - rowStart) / 2 + 1;
            const int avail = std::clamp(maxIdxW, 0, safeCopyW);
            const uint8_t* srcRow = srcBase + rowStart;
            for (int c = 0; c < avail; ++c) {
                dstRow[c] = srcRow[c * 2];
            }
            if (avail < planeW) {
                std::memset(dstRow + avail, 0, static_cast<size_t>(planeW - avail));
            }
        } else {
            for (int c = 0; c < safeCopyW; ++c) {
                const int idx = rowStart + c * pixelStride;
                dstRow[c] = (idx < srcLimit) ? srcBase[idx] : 0;
            }
            if (safeCopyW < planeW) {
                std::memset(dstRow + safeCopyW, 0, static_cast<size_t>(planeW - safeCopyW));
            }
        }
    }

    for (int row = safeCopyH; row < planeH; ++row) {
        std::memset(dst + static_cast<size_t>(row) * static_cast<size_t>(planeW), 0, static_cast<size_t>(planeW));
    }
}

void copyLinearToPlane(
    const uint8_t* src,
    int planeW,
    int planeH,
    uint8_t* dstBase,
    int dstLimit,
    int rowStride,
    int pixelStride
) {
    if (pixelStride == 1 && rowStride == planeW && dstLimit >= planeW * planeH) {
        std::memcpy(dstBase, src, static_cast<size_t>(planeW) * static_cast<size_t>(planeH));
        return;
    }

    for (int row = 0; row < planeH; ++row) {
        const uint8_t* srcRow = src + static_cast<size_t>(row) * static_cast<size_t>(planeW);
        const int dstRowBase = row * rowStride;
        if (dstRowBase >= dstLimit) break;

        if (pixelStride == 1) {
            const int avail = std::min(planeW, dstLimit - dstRowBase);
            std::memcpy(dstBase + dstRowBase, srcRow, static_cast<size_t>(avail));
        } else if (pixelStride == 2) {
            const int maxW = (dstLimit - 1 - dstRowBase) / 2 + 1;
            const int avail = std::clamp(maxW, 0, planeW);
            uint8_t* dstRow = dstBase + dstRowBase;
            for (int c = 0; c < avail; ++c) {
                dstRow[c * 2] = srcRow[c];
            }
        } else {
            for (int c = 0; c < planeW; ++c) {
                const int idx = dstRowBase + c * pixelStride;
                if (idx < dstLimit) dstBase[idx] = srcRow[c];
            }
        }
    }
}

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

JNIEXPORT jboolean JNICALL
Java_com_mma_motionamp_nativebridge_NativeEvmBridge_nativeCopyImagePlanesToI420(
    JNIEnv* env,
    jobject /* thiz */,
    jobject yBuf, jint yRowStride, jint yPixelStride, jint yLimit,
    jobject uBuf, jint uRowStride, jint uPixelStride, jint uLimit,
    jobject vBuf, jint vRowStride, jint vPixelStride, jint vLimit,
    jint cropLeft, jint cropTop,
    jint width, jint height,
    jint copyWidth, jint copyHeight,
    jobject dstI420Buf
) {
    if (!yBuf || !uBuf || !vBuf || !dstI420Buf || width <= 0 || height <= 0) {
        return JNI_FALSE;
    }
    auto* yPtr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(yBuf));
    auto* uPtr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(uBuf));
    auto* vPtr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(vBuf));
    auto* dstPtr = static_cast<uint8_t*>(env->GetDirectBufferAddress(dstI420Buf));
    if (!yPtr || !uPtr || !vPtr || !dstPtr) {
        return JNI_FALSE;
    }

    const size_t ySize = static_cast<size_t>(width) * static_cast<size_t>(height);
    const int uvW = width / 2;
    const int uvH = height / 2;
    const size_t uvSize = static_cast<size_t>(uvW) * static_cast<size_t>(uvH);
    const jlong dstCap = env->GetDirectBufferCapacity(dstI420Buf);
    if (dstCap < static_cast<jlong>(ySize + 2 * uvSize)) {
        return JNI_FALSE;
    }

    copyPlaneCroppedToLinear(
        yPtr, yLimit, yRowStride, yPixelStride,
        cropLeft, cropTop, width, height, copyWidth, copyHeight, dstPtr
    );
    copyPlaneCroppedToLinear(
        uPtr, uLimit, uRowStride, uPixelStride,
        cropLeft / 2, cropTop / 2, uvW, uvH, copyWidth / 2, copyHeight / 2, dstPtr + ySize
    );
    copyPlaneCroppedToLinear(
        vPtr, vLimit, vRowStride, vPixelStride,
        cropLeft / 2, cropTop / 2, uvW, uvH, copyWidth / 2, copyHeight / 2, dstPtr + ySize + uvSize
    );
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_mma_motionamp_nativebridge_NativeEvmBridge_nativeCopyI420ToImagePlanes(
    JNIEnv* env,
    jobject /* thiz */,
    jobject srcI420Buf,
    jint width, jint height,
    jobject yBuf, jint yRowStride, jint yPixelStride, jint yLimit,
    jobject uBuf, jint uRowStride, jint uPixelStride, jint uLimit,
    jobject vBuf, jint vRowStride, jint vPixelStride, jint vLimit
) {
    if (!srcI420Buf || !yBuf || !uBuf || !vBuf || width <= 0 || height <= 0) {
        return JNI_FALSE;
    }
    auto* srcPtr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(srcI420Buf));
    auto* yPtr = static_cast<uint8_t*>(env->GetDirectBufferAddress(yBuf));
    auto* uPtr = static_cast<uint8_t*>(env->GetDirectBufferAddress(uBuf));
    auto* vPtr = static_cast<uint8_t*>(env->GetDirectBufferAddress(vBuf));
    if (!srcPtr || !yPtr || !uPtr || !vPtr) {
        return JNI_FALSE;
    }

    const size_t ySize = static_cast<size_t>(width) * static_cast<size_t>(height);
    const int uvW = width / 2;
    const int uvH = height / 2;
    const size_t uvSize = static_cast<size_t>(uvW) * static_cast<size_t>(uvH);
    const jlong srcCap = env->GetDirectBufferCapacity(srcI420Buf);
    if (srcCap < static_cast<jlong>(ySize + 2 * uvSize)) {
        return JNI_FALSE;
    }

    copyLinearToPlane(srcPtr, width, height, yPtr, yLimit, yRowStride, yPixelStride);

    const uint8_t* srcU = srcPtr + ySize;
    const uint8_t* srcV = srcPtr + ySize + uvSize;

    // Fast path for NV12 / NV21 interleaved hardware encoder input buffers
    if (uPixelStride == 2 && vPixelStride == 2 && uRowStride == vRowStride &&
        (uPtr + 1 == vPtr || vPtr + 1 == uPtr)) {
        const bool isNv12 = (uPtr + 1 == vPtr);
        uint8_t* base = isNv12 ? uPtr : vPtr;
        const int baseLimit = isNv12 ? uLimit : vLimit;
        for (int row = 0; row < uvH; ++row) {
            const int dstRowBase = row * uRowStride;
            if (dstRowBase >= baseLimit) break;
            const int availPairs = std::clamp((baseLimit - dstRowBase) / 2, 0, uvW);
            const uint8_t* uRow = srcU + static_cast<size_t>(row) * static_cast<size_t>(uvW);
            const uint8_t* vRow = srcV + static_cast<size_t>(row) * static_cast<size_t>(uvW);
            uint8_t* dstRow = base + dstRowBase;
            if (isNv12) {
                for (int c = 0; c < availPairs; ++c) {
                    dstRow[2 * c] = uRow[c];
                    dstRow[2 * c + 1] = vRow[c];
                }
            } else {
                for (int c = 0; c < availPairs; ++c) {
                    dstRow[2 * c] = vRow[c];
                    dstRow[2 * c + 1] = uRow[c];
                }
            }
        }
    } else {
        copyLinearToPlane(srcU, uvW, uvH, uPtr, uLimit, uRowStride, uPixelStride);
        copyLinearToPlane(srcV, uvW, uvH, vPtr, vLimit, vRowStride, vPixelStride);
    }
    return JNI_TRUE;
}

} // extern "C"
