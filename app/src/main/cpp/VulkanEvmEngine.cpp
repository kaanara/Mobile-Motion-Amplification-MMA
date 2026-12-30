#include "VulkanEvmEngine.h"
#include <android/log.h>
#include <algorithm>
#include <cstring>

#define LOG_TAG "VulkanEvmEngine"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace mma {

namespace {

static const uint32_t kYuvIngestSpv[] = {
#include "yuv_ingest.spv.inc"
};

static const uint32_t kPyrDownSpv[] = {
#include "pyr_down.spv.inc"
};

static const uint32_t kPyrLaplacianSpv[] = {
#include "pyr_laplacian.spv.inc"
};

static const uint32_t kIirAmplifySpv[] = {
#include "iir_amplify.spv.inc"
};

static const uint32_t kPyrUpAddSpv[] = {
#include "pyr_up_add.spv.inc"
};

static const uint32_t kYuvPackOutSpv[] = {
#include "yuv_pack_out.spv.inc"
};

struct YuvIngestPC {
    int32_t srcW;
    int32_t srcH;
    int32_t outW;
    int32_t outH;
    int32_t rotationDegrees;
    int32_t enableCrop;
    int32_t cropLeft;
    int32_t cropTop;
    int32_t cropWidth;
    int32_t cropHeight;
    int32_t denoiseStrength;
};

struct PyrDownPC {
    int32_t srcW;
    int32_t srcH;
    int32_t dstW;
    int32_t dstH;
};

struct PyrLapPC {
    int32_t fineW;
    int32_t fineH;
    int32_t coarseW;
    int32_t coarseH;
};

struct IirAmplifyPC {
    int32_t width;
    int32_t height;
    int32_t isFirstFrame;
    float b0;
    float a1;
    float a2;
    float alphaY;
    float alphaChroma;
    float coringY;
    float coringChroma;
    float maxDelta;
};

struct PyrUpAddPC {
    int32_t fineW;
    int32_t fineH;
    int32_t coarseW;
    int32_t coarseH;
    int32_t clampFinal;
};

struct YuvPackOutPC {
    int32_t outW;
    int32_t outH;
};

inline uint32_t divUp(int total, int groupSize) {
    return static_cast<uint32_t>((total + groupSize - 1) / groupSize);
}

inline VkDeviceSize alignUp4(VkDeviceSize bytes) {
    return ((bytes + 3) / 4) * 4;
}

void cmdComputeBarrier(VkCommandBuffer cmd) {
    VkMemoryBarrier barrier{};
    barrier.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
    barrier.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
    barrier.dstAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT;
    vkCmdPipelineBarrier(
        cmd,
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        0,
        1,
        &barrier,
        0,
        nullptr,
        0,
        nullptr
    );
}

} // namespace

VulkanEvmEngine::~VulkanEvmEngine() {
    release();
}

bool VulkanEvmEngine::initialize(const EvmConfig& config) {
    release();

    if (config.srcWidth < 2 || config.srcHeight < 2 ||
        config.outWidth < 16 || config.outHeight < 16 ||
        (config.srcWidth & 1) != 0 || (config.srcHeight & 1) != 0 ||
        (config.outWidth & 7) != 0 || (config.outHeight & 1) != 0) {
        return false;
    }

    config_ = config;
    config_.pyramidLevels = std::clamp(config.pyramidLevels, 3, 5);
    config_.rotationDegrees = ((config.rotationDegrees % 360) + 360) % 360;

    const int uprightW = (config_.rotationDegrees == 90 || config_.rotationDegrees == 270)
        ? config_.srcHeight : config_.srcWidth;
    const int uprightH = (config_.rotationDegrees == 90 || config_.rotationDegrees == 270)
        ? config_.srcWidth : config_.srcHeight;
    if (config_.enableCrop && config_.cropWidth > 0 && config_.cropHeight > 0) {
        config_.cropLeft = std::clamp(config_.cropLeft & ~1, 0, std::max(0, uprightW - 2));
        config_.cropTop = std::clamp(config_.cropTop & ~1, 0, std::max(0, uprightH - 2));
        config_.cropWidth = std::clamp(config_.cropWidth & ~1, 2, uprightW - config_.cropLeft);
        config_.cropHeight = std::clamp(config_.cropHeight & ~1, 2, uprightH - config_.cropTop);
    }

    inI420Bytes_ = static_cast<size_t>(config_.srcWidth) * config_.srcHeight +
                   2 * static_cast<size_t>(config_.srcWidth / 2) * (config_.srcHeight / 2);
    outI420Bytes_ = static_cast<size_t>(config_.outWidth) * config_.outHeight +
                    2 * static_cast<size_t>(config_.outWidth / 2) * (config_.outHeight / 2);

    biquad_ = IirBandpassFilter::designButterworth2ndOrder(
        config_.lowHz,
        config_.highHz,
        config_.fps
    );
    levelAlphas_ = IirBandpassFilter::computeLevelAlphas(
        config_.outWidth,
        config_.outHeight,
        config_.pyramidLevels,
        config_.alpha,
        config_.lambdaCutoff,
        config_.denoiseStrength
    );

    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "MMA_EVM";
    appInfo.applicationVersion = VK_MAKE_VERSION(1, 2, 0);
    appInfo.pEngineName = "VulkanComputeEVM";
    appInfo.engineVersion = VK_MAKE_VERSION(1, 2, 0);
    appInfo.apiVersion = VK_API_VERSION_1_0;

    VkInstanceCreateInfo instInfo{};
    instInfo.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    instInfo.pApplicationInfo = &appInfo;

    if (vkCreateInstance(&instInfo, nullptr, &instance_) != VK_SUCCESS) {
        ALOGW("vkCreateInstance failed; falling back to OpenCV CPU");
        return false;
    }

    uint32_t devCount = 0;
    if (vkEnumeratePhysicalDevices(instance_, &devCount, nullptr) != VK_SUCCESS || devCount == 0) {
        ALOGW("No Vulkan physical devices found");
        release();
        return false;
    }
    std::vector<VkPhysicalDevice> devices(devCount);
    vkEnumeratePhysicalDevices(instance_, &devCount, devices.data());

    // Rank hardware GPUs (DISCRETE > INTEGRATED > VIRTUAL > OTHER) and skip CPU software drivers
    auto rankDeviceType = [](VkPhysicalDeviceType t) -> int {
        switch (t) {
            case VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU: return 4;
            case VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU: return 3;
            case VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU: return 2;
            case VK_PHYSICAL_DEVICE_TYPE_OTHER: return 1;
            default: return 0; // VK_PHYSICAL_DEVICE_TYPE_CPU skipped
        }
    };

    int bestRank = 0;
    VkPhysicalDeviceProperties bestProps{};
    for (VkPhysicalDevice candidate : devices) {
        VkPhysicalDeviceProperties props{};
        vkGetPhysicalDeviceProperties(candidate, &props);
        if (props.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU) continue;

        const int rank = rankDeviceType(props.deviceType);
        if (rank <= bestRank) continue;

        uint32_t qCount = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, &qCount, nullptr);
        std::vector<VkQueueFamilyProperties> qProps(qCount);
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, &qCount, qProps.data());

        for (uint32_t q = 0; q < qCount; ++q) {
            if (qProps[q].queueFlags & VK_QUEUE_COMPUTE_BIT) {
                physicalDevice_ = candidate;
                computeQueueFamilyIdx_ = q;
                deviceName_ = props.deviceName;
                bestProps = props;
                bestRank = rank;
                break;
            }
        }
    }

    if (physicalDevice_ == VK_NULL_HANDLE) {
        ALOGW("No hardware Vulkan compute GPU found (CPU software drivers skipped)");
        release();
        return false;
    }

    const VkDeviceSize level0Bytes = static_cast<VkDeviceSize>(config_.outWidth) *
                                     static_cast<VkDeviceSize>(config_.outHeight) *
                                     sizeof(float) * 4;
    if (bestProps.limits.maxComputeWorkGroupInvocations < 64 ||
        bestProps.limits.maxComputeWorkGroupSize[0] < 8 ||
        bestProps.limits.maxComputeWorkGroupSize[1] < 8 ||
        bestProps.limits.maxPushConstantsSize < std::max(sizeof(IirAmplifyPC), sizeof(YuvIngestPC)) ||
        level0Bytes > bestProps.limits.maxStorageBufferRange) {
        ALOGW("Vulkan GPU %s limits insufficient for %dx%d compute EVM; falling back to OpenCV CPU",
              deviceName_.c_str(), config_.outWidth, config_.outHeight);
        release();
        return false;
    }

    nonCoherentAtomSize_ = std::max<VkDeviceSize>(1, bestProps.limits.nonCoherentAtomSize);

    // Check DEVICE_LOCAL heap budget before allocation
    VkDeviceSize totalPyramidBytes = inI420Bytes_ + outI420Bytes_;
    {
        int lw = config_.outWidth;
        int lh = config_.outHeight;
        const int L = config_.pyramidLevels;
        for (int l = 0; l <= L; ++l) {
            const VkDeviceSize b = static_cast<VkDeviceSize>(lw) *
                                   static_cast<VkDeviceSize>(lh) *
                                   sizeof(float) * 4;
            totalPyramidBytes += (l < L) ? (b * 6) : b;
            lw = std::max(2, (lw + 1) / 2);
            lh = std::max(2, (lh + 1) / 2);
        }
    }

    VkPhysicalDeviceMemoryProperties memProps{};
    vkGetPhysicalDeviceMemoryProperties(physicalDevice_, &memProps);
    VkDeviceSize maxDeviceLocalHeap = 0;
    for (uint32_t i = 0; i < memProps.memoryHeapCount; ++i) {
        if (memProps.memoryHeaps[i].flags & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) {
            maxDeviceLocalHeap = std::max(maxDeviceLocalHeap, memProps.memoryHeaps[i].size);
        }
    }
    if (maxDeviceLocalHeap > 0 && totalPyramidBytes > (maxDeviceLocalHeap * 45) / 100) {
        ALOGW("Vulkan pyramid (%llu MB) exceeds 45%% of DEVICE_LOCAL heap (%llu MB); using OpenCV CPU",
              static_cast<unsigned long long>(totalPyramidBytes / (1024 * 1024)),
              static_cast<unsigned long long>(maxDeviceLocalHeap / (1024 * 1024)));
        release();
        return false;
    }

    const float queuePriority = 1.0f;
    VkDeviceQueueCreateInfo queueInfo{};
    queueInfo.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
    queueInfo.queueFamilyIndex = computeQueueFamilyIdx_;
    queueInfo.queueCount = 1;
    queueInfo.pQueuePriorities = &queuePriority;

    VkDeviceCreateInfo devInfo{};
    devInfo.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
    devInfo.queueCreateInfoCount = 1;
    devInfo.pQueueCreateInfos = &queueInfo;

    if (vkCreateDevice(physicalDevice_, &devInfo, nullptr, &device_) != VK_SUCCESS) {
        ALOGW("vkCreateDevice failed");
        release();
        return false;
    }
    vkGetDeviceQueue(device_, computeQueueFamilyIdx_, 0, &computeQueue_);

    VkCommandPoolCreateInfo poolInfo{};
    poolInfo.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
    poolInfo.queueFamilyIndex = computeQueueFamilyIdx_;
    if (vkCreateCommandPool(device_, &poolInfo, nullptr, &commandPool_) != VK_SUCCESS) {
        release();
        return false;
    }

    VkCommandBuffer cmdBufs[2] = {VK_NULL_HANDLE, VK_NULL_HANDLE};
    VkCommandBufferAllocateInfo cbAlloc{};
    cbAlloc.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    cbAlloc.commandPool = commandPool_;
    cbAlloc.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cbAlloc.commandBufferCount = 2;
    if (vkAllocateCommandBuffers(device_, &cbAlloc, cmdBufs) != VK_SUCCESS) {
        release();
        return false;
    }
    cmdFirstFrame_ = cmdBufs[0];
    cmdSteady_ = cmdBufs[1];

    VkFenceCreateInfo fenceInfo{};
    fenceInfo.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    if (vkCreateFence(device_, &fenceInfo, nullptr, &submitFence_) != VK_SUCCESS) {
        release();
        return false;
    }

    if (!buildPipelines() || !allocatePyramidBuffersAndDescriptors() ||
        !recordCommandBuffer(cmdFirstFrame_, true) ||
        !recordCommandBuffer(cmdSteady_, false)) {
        ALOGW("Failed building Vulkan GPU pipelines, buffers, or pre-recorded command buffers");
        release();
        return false;
    }

    isFirstFrame_ = true;
    initialized_ = true;
    ALOGI("Initialized GPU-Direct Vulkan Compute EVM on %s (%dx%d -> %dx%d, levels=%d)",
          deviceName_.c_str(), config_.srcWidth, config_.srcHeight,
          config_.outWidth, config_.outHeight, config_.pyramidLevels);
    return true;
}

bool VulkanEvmEngine::createShaderModule(const uint32_t* code, size_t sizeBytes, VkShaderModule& outModule) {
    VkShaderModuleCreateInfo info{};
    info.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
    info.codeSize = sizeBytes;
    info.pCode = code;
    return vkCreateShaderModule(device_, &info, nullptr, &outModule) == VK_SUCCESS;
}

bool VulkanEvmEngine::buildPipelines() {
    auto makeDescLayout = [&](uint32_t numBindings, VkDescriptorSetLayout& outLayout) -> bool {
        std::vector<VkDescriptorSetLayoutBinding> bindings(numBindings);
        for (uint32_t i = 0; i < numBindings; ++i) {
            bindings[i].binding = i;
            bindings[i].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
            bindings[i].descriptorCount = 1;
            bindings[i].stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
        }
        VkDescriptorSetLayoutCreateInfo info{};
        info.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
        info.bindingCount = numBindings;
        info.pBindings = bindings.data();
        return vkCreateDescriptorSetLayout(device_, &info, nullptr, &outLayout) == VK_SUCCESS;
    };

    if (!makeDescLayout(2, layout2Buf_) ||
        !makeDescLayout(3, layout3Buf_) ||
        !makeDescLayout(4, layout4Buf_)) {
        return false;
    }

    auto makePipeLayout = [&](VkDescriptorSetLayout descLayout, uint32_t pcSize, VkPipelineLayout& outLayout) -> bool {
        VkPushConstantRange pcRange{};
        pcRange.stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
        pcRange.offset = 0;
        pcRange.size = pcSize;

        VkPipelineLayoutCreateInfo info{};
        info.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
        info.setLayoutCount = 1;
        info.pSetLayouts = &descLayout;
        info.pushConstantRangeCount = 1;
        info.pPushConstantRanges = &pcRange;
        return vkCreatePipelineLayout(device_, &info, nullptr, &outLayout) == VK_SUCCESS;
    };

    if (!makePipeLayout(layout2Buf_, sizeof(YuvIngestPC), pipeLayoutIngest_) ||
        !makePipeLayout(layout2Buf_, sizeof(PyrDownPC), pipeLayoutDown_) ||
        !makePipeLayout(layout3Buf_, sizeof(PyrLapPC), pipeLayoutLap_) ||
        !makePipeLayout(layout4Buf_, sizeof(IirAmplifyPC), pipeLayoutIir_) ||
        !makePipeLayout(layout3Buf_, sizeof(PyrUpAddPC), pipeLayoutUpAdd_) ||
        !makePipeLayout(layout2Buf_, sizeof(YuvPackOutPC), pipeLayoutPackOut_)) {
        return false;
    }

    auto makeComputePipe = [&](const uint32_t* spv, size_t spvBytes, VkPipelineLayout layout, VkPipeline& outPipe) -> bool {
        VkShaderModule mod = VK_NULL_HANDLE;
        if (!createShaderModule(spv, spvBytes, mod)) return false;

        VkPipelineShaderStageCreateInfo stage{};
        stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
        stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
        stage.module = mod;
        stage.pName = "main";

        VkComputePipelineCreateInfo cpInfo{};
        cpInfo.sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
        cpInfo.stage = stage;
        cpInfo.layout = layout;

        const VkResult res = vkCreateComputePipelines(device_, VK_NULL_HANDLE, 1, &cpInfo, nullptr, &outPipe);
        vkDestroyShaderModule(device_, mod, nullptr);
        return res == VK_SUCCESS;
    };

    return makeComputePipe(kYuvIngestSpv, sizeof(kYuvIngestSpv), pipeLayoutIngest_, pipeIngest_) &&
           makeComputePipe(kPyrDownSpv, sizeof(kPyrDownSpv), pipeLayoutDown_, pipeDown_) &&
           makeComputePipe(kPyrLaplacianSpv, sizeof(kPyrLaplacianSpv), pipeLayoutLap_, pipeLap_) &&
           makeComputePipe(kIirAmplifySpv, sizeof(kIirAmplifySpv), pipeLayoutIir_, pipeIir_) &&
           makeComputePipe(kPyrUpAddSpv, sizeof(kPyrUpAddSpv), pipeLayoutUpAdd_, pipeUpAdd_) &&
           makeComputePipe(kYuvPackOutSpv, sizeof(kYuvPackOutSpv), pipeLayoutPackOut_, pipePackOut_);
}

uint32_t VulkanEvmEngine::findMemoryType(
    uint32_t typeFilter,
    VkMemoryPropertyFlags properties,
    bool* found
) const {
    VkPhysicalDeviceMemoryProperties memProps{};
    vkGetPhysicalDeviceMemoryProperties(physicalDevice_, &memProps);
    for (uint32_t i = 0; i < memProps.memoryTypeCount; ++i) {
        if ((typeFilter & (1u << i)) &&
            (memProps.memoryTypes[i].propertyFlags & properties) == properties) {
            *found = true;
            return i;
        }
    }
    *found = false;
    return 0;
}

bool VulkanEvmEngine::createBuffer(
    VkDeviceSize sizeBytes,
    VkBufferUsageFlags usage,
    VkMemoryPropertyFlags props,
    bool preferCached,
    GpuBuffer& out
) {
    VkBufferCreateInfo bufInfo{};
    bufInfo.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
    bufInfo.size = sizeBytes;
    bufInfo.usage = usage;
    bufInfo.sharingMode = VK_SHARING_MODE_EXCLUSIVE;

    if (vkCreateBuffer(device_, &bufInfo, nullptr, &out.buffer) != VK_SUCCESS) {
        return false;
    }

    VkMemoryRequirements memReq{};
    vkGetBufferMemoryRequirements(device_, out.buffer, &memReq);

    bool found = false;
    uint32_t memTypeIdx = 0;
    VkPhysicalDeviceMemoryProperties memProps{};
    vkGetPhysicalDeviceMemoryProperties(physicalDevice_, &memProps);

    if (props & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) {
        if (preferCached) {
            // Readback path: prefer HOST_CACHED so CPU memcpy reads hit cache lines at full memory speed
            memTypeIdx = findMemoryType(
                memReq.memoryTypeBits,
                VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT |
                    VK_MEMORY_PROPERTY_HOST_COHERENT_BIT |
                    VK_MEMORY_PROPERTY_HOST_CACHED_BIT,
                &found
            );
            if (!found) {
                memTypeIdx = findMemoryType(
                    memReq.memoryTypeBits,
                    VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_CACHED_BIT,
                    &found
                );
            }
        }
        if (!found) {
            memTypeIdx = findMemoryType(
                memReq.memoryTypeBits,
                VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT |
                    VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT |
                    VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                &found
            );
        }
        if (!found) {
            memTypeIdx = findMemoryType(
                memReq.memoryTypeBits,
                VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                &found
            );
        }
        if (!found) {
            memTypeIdx = findMemoryType(
                memReq.memoryTypeBits,
                VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT,
                &found
            );
        }
    } else {
        memTypeIdx = findMemoryType(memReq.memoryTypeBits, props, &found);
    }

    if (!found) {
        vkDestroyBuffer(device_, out.buffer, nullptr);
        out.buffer = VK_NULL_HANDLE;
        return false;
    }

    out.isCoherent = (memProps.memoryTypes[memTypeIdx].propertyFlags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) != 0;

    VkMemoryAllocateInfo allocInfo{};
    allocInfo.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    allocInfo.allocationSize = memReq.size;
    allocInfo.memoryTypeIndex = memTypeIdx;

    if (vkAllocateMemory(device_, &allocInfo, nullptr, &out.memory) != VK_SUCCESS) {
        vkDestroyBuffer(device_, out.buffer, nullptr);
        out.buffer = VK_NULL_HANDLE;
        return false;
    }

    if (vkBindBufferMemory(device_, out.buffer, out.memory, 0) != VK_SUCCESS) {
        destroyBuffer(out);
        return false;
    }

    out.sizeBytes = sizeBytes;
    if (props & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) {
        if (vkMapMemory(device_, out.memory, 0, sizeBytes, 0, &out.mapped) != VK_SUCCESS) {
            destroyBuffer(out);
            return false;
        }
    }
    return true;
}

void VulkanEvmEngine::destroyBuffer(GpuBuffer& buf) {
    if (device_ == VK_NULL_HANDLE) return;
    if (buf.mapped != nullptr && buf.memory != VK_NULL_HANDLE) {
        vkUnmapMemory(device_, buf.memory);
        buf.mapped = nullptr;
    }
    if (buf.buffer != VK_NULL_HANDLE) {
        vkDestroyBuffer(device_, buf.buffer, nullptr);
        buf.buffer = VK_NULL_HANDLE;
    }
    if (buf.memory != VK_NULL_HANDLE) {
        vkFreeMemory(device_, buf.memory, nullptr);
        buf.memory = VK_NULL_HANDLE;
    }
    buf.sizeBytes = 0;
}

bool VulkanEvmEngine::allocatePyramidBuffersAndDescriptors() {
    const int L = config_.pyramidLevels;
    levelDims_.resize(L + 1);
    int w = config_.outWidth;
    int h = config_.outHeight;
    for (int l = 0; l <= L; ++l) {
        levelDims_[l] = {w, h};
        w = std::max(2, (w + 1) / 2);
        h = std::max(2, (h + 1) / 2);
    }

    constexpr VkBufferUsageFlags kStorageUsage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
    constexpr VkMemoryPropertyFlags kHostVisible = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT;
    constexpr VkMemoryPropertyFlags kDeviceLocal = VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;

    if (!createBuffer(alignUp4(inI420Bytes_), kStorageUsage, kHostVisible, false, inI420Buf_) ||
        !createBuffer(alignUp4(outI420Bytes_), kStorageUsage, kHostVisible, true, outI420Buf_)) {
        return false;
    }

    gaussBufs_.resize(L + 1);
    lapBufs_.resize(L);
    state1Bufs_.resize(L);
    state2Bufs_.resize(L);
    magLapBufs_.resize(L);
    reconBufs_.resize(L);

    for (int l = 0; l <= L; ++l) {
        const VkDeviceSize bytes = static_cast<VkDeviceSize>(levelDims_[l].width) *
                                   static_cast<VkDeviceSize>(levelDims_[l].height) *
                                   sizeof(float) * 4;
        if (!createBuffer(bytes, kStorageUsage, kDeviceLocal, false, gaussBufs_[l])) return false;

        if (l < L) {
            if (!createBuffer(bytes, kStorageUsage, kDeviceLocal, false, lapBufs_[l])) return false;
            if (levelAlphas_[l] > 0.0f) {
                if (!createBuffer(bytes, kStorageUsage, kDeviceLocal, false, state1Bufs_[l])) return false;
                if (!createBuffer(bytes, kStorageUsage, kDeviceLocal, false, state2Bufs_[l])) return false;
                if (!createBuffer(bytes, kStorageUsage, kDeviceLocal, false, magLapBufs_[l])) return false;
            }
            if (!createBuffer(bytes, kStorageUsage, kDeviceLocal, false, reconBufs_[l])) return false;
        }
    }

    // 4 sets per level (L*12 descriptors) + Ingest (2) + PackOut (2)
    VkDescriptorPoolSize poolSize{};
    poolSize.type = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    poolSize.descriptorCount = static_cast<uint32_t>(L * 12 + 4);

    VkDescriptorPoolCreateInfo poolInfo{};
    poolInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
    poolInfo.maxSets = static_cast<uint32_t>(L * 4 + 2);
    poolInfo.poolSizeCount = 1;
    poolInfo.pPoolSizes = &poolSize;
    if (vkCreateDescriptorPool(device_, &poolInfo, nullptr, &descriptorPool_) != VK_SUCCESS) {
        return false;
    }

    auto allocSingleSet = [&](VkDescriptorSetLayout layout, VkDescriptorSet& outSet) -> bool {
        VkDescriptorSetAllocateInfo ai{};
        ai.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
        ai.descriptorPool = descriptorPool_;
        ai.descriptorSetCount = 1;
        ai.pSetLayouts = &layout;
        return vkAllocateDescriptorSets(device_, &ai, &outSet) == VK_SUCCESS;
    };

    auto allocSets = [&](VkDescriptorSetLayout layout, std::vector<VkDescriptorSet>& outSets) -> bool {
        outSets.resize(L);
        std::vector<VkDescriptorSetLayout> layouts(L, layout);
        VkDescriptorSetAllocateInfo ai{};
        ai.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
        ai.descriptorPool = descriptorPool_;
        ai.descriptorSetCount = static_cast<uint32_t>(L);
        ai.pSetLayouts = layouts.data();
        return vkAllocateDescriptorSets(device_, &ai, outSets.data()) == VK_SUCCESS;
    };

    if (!allocSingleSet(layout2Buf_, setIngest_) ||
        !allocSingleSet(layout2Buf_, setPackOut_) ||
        !allocSets(layout2Buf_, setsDown_) ||
        !allocSets(layout3Buf_, setsLap_) ||
        !allocSets(layout4Buf_, setsIir_) ||
        !allocSets(layout3Buf_, setsUpAdd_)) {
        return false;
    }

    auto bindBuffers = [&](VkDescriptorSet set, const std::vector<const GpuBuffer*>& bufs) {
        std::vector<VkDescriptorBufferInfo> infos(bufs.size());
        std::vector<VkWriteDescriptorSet> writes(bufs.size());
        for (size_t i = 0; i < bufs.size(); ++i) {
            infos[i].buffer = bufs[i]->buffer;
            infos[i].offset = 0;
            infos[i].range = bufs[i]->sizeBytes;

            writes[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
            writes[i].dstSet = set;
            writes[i].dstBinding = static_cast<uint32_t>(i);
            writes[i].descriptorCount = 1;
            writes[i].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
            writes[i].pBufferInfo = &infos[i];
        }
        vkUpdateDescriptorSets(device_, static_cast<uint32_t>(writes.size()), writes.data(), 0, nullptr);
    };

    bindBuffers(setIngest_, {&inI420Buf_, &gaussBufs_[0]});
    bindBuffers(setPackOut_, {&reconBufs_[0], &outI420Buf_});

    for (int l = 0; l < L; ++l) {
        bindBuffers(setsDown_[l], {&gaussBufs_[l], &gaussBufs_[l + 1]});
        bindBuffers(setsLap_[l], {&gaussBufs_[l], &gaussBufs_[l + 1], &lapBufs_[l]});
        if (levelAlphas_[l] > 0.0f) {
            bindBuffers(setsIir_[l], {&lapBufs_[l], &state1Bufs_[l], &state2Bufs_[l], &magLapBufs_[l]});
        }
        const GpuBuffer* coarseRecon = (l == L - 1) ? &gaussBufs_[L] : &reconBufs_[l + 1];
        const GpuBuffer* lapTerm = (levelAlphas_[l] > 0.0f) ? &magLapBufs_[l] : &lapBufs_[l];
        bindBuffers(setsUpAdd_[l], {coarseRecon, lapTerm, &reconBufs_[l]});
    }

    return true;
}

bool VulkanEvmEngine::recordCommandBuffer(VkCommandBuffer cmd, bool firstFrame) {
    VkCommandBufferBeginInfo beginInfo{};
    beginInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    if (vkBeginCommandBuffer(cmd, &beginInfo) != VK_SUCCESS) {
        return false;
    }

    VkMemoryBarrier hostToGpu{};
    hostToGpu.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
    hostToGpu.srcAccessMask = VK_ACCESS_HOST_WRITE_BIT;
    hostToGpu.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
    vkCmdPipelineBarrier(
        cmd,
        VK_PIPELINE_STAGE_HOST_BIT,
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        0, 1, &hostToGpu, 0, nullptr, 0, nullptr
    );

    // Pass 0: GPU YUV I420 Ingest + Rotation/Crop/Resize + Stage-1 Denoise -> gaussBufs_[0]
    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeIngest_);
    YuvIngestPC ingestPc{
        config_.srcWidth,
        config_.srcHeight,
        config_.outWidth,
        config_.outHeight,
        config_.rotationDegrees,
        config_.enableCrop ? 1 : 0,
        config_.cropLeft,
        config_.cropTop,
        config_.cropWidth,
        config_.cropHeight,
        config_.denoiseStrength
    };
    vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayoutIngest_, 0, 1, &setIngest_, 0, nullptr);
    vkCmdPushConstants(cmd, pipeLayoutIngest_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(ingestPc), &ingestPc);
    vkCmdDispatch(cmd, divUp(config_.outWidth, 8), divUp(config_.outHeight, 8), 1);
    cmdComputeBarrier(cmd);

    const int L = config_.pyramidLevels;

    // Pass A: Gaussian Downsampling
    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeDown_);
    for (int l = 0; l < L; ++l) {
        PyrDownPC pc{
            levelDims_[l].width,
            levelDims_[l].height,
            levelDims_[l + 1].width,
            levelDims_[l + 1].height
        };
        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayoutDown_, 0, 1, &setsDown_[l], 0, nullptr);
        vkCmdPushConstants(cmd, pipeLayoutDown_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
        vkCmdDispatch(cmd, divUp(pc.dstW, 8), divUp(pc.dstH, 8), 1);
        cmdComputeBarrier(cmd);
    }

    // Pass B: Laplacian Band Extraction
    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeLap_);
    for (int l = 0; l < L; ++l) {
        PyrLapPC pc{
            levelDims_[l].width,
            levelDims_[l].height,
            levelDims_[l + 1].width,
            levelDims_[l + 1].height
        };
        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayoutLap_, 0, 1, &setsLap_[l], 0, nullptr);
        vkCmdPushConstants(cmd, pipeLayoutLap_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
        vkCmdDispatch(cmd, divUp(pc.fineW, 8), divUp(pc.fineH, 8), 1);
    }
    cmdComputeBarrier(cmd);

    // Pass C: GPU-Resident DF2T 2nd-Order Butterworth IIR + Coring Denoise + Amplification
    const int denoiseStrength = config_.denoiseStrength;
    const float effChromaAtten = IirBandpassFilter::effectiveChromaAttenuation(
        config_.chromaAttenuation, denoiseStrength
    );
    const float maxDelta = IirBandpassFilter::computeMaxDelta(denoiseStrength);

    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeIir_);
    for (int l = 0; l < L; ++l) {
        const float alphaY = levelAlphas_[l];
        if (alphaY <= 0.0f) {
            continue;
        }
        const float coringY = IirBandpassFilter::computeCoringThresholdY(l, denoiseStrength);
        IirAmplifyPC pc{
            levelDims_[l].width,
            levelDims_[l].height,
            firstFrame ? 1 : 0,
            biquad_.b0,
            biquad_.a1,
            biquad_.a2,
            alphaY,
            alphaY * effChromaAtten,
            coringY,
            coringY * 1.35f,
            maxDelta
        };
        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayoutIir_, 0, 1, &setsIir_[l], 0, nullptr);
        vkCmdPushConstants(cmd, pipeLayoutIir_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
        vkCmdDispatch(cmd, divUp(pc.width, 8), divUp(pc.height, 8), 1);
    }
    cmdComputeBarrier(cmd);

    // Pass D: Collapse Magnified Laplacian Pyramid from L - 1 down to 0
    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeUpAdd_);
    for (int l = L - 1; l >= 0; --l) {
        PyrUpAddPC pc{
            levelDims_[l].width,
            levelDims_[l].height,
            levelDims_[l + 1].width,
            levelDims_[l + 1].height,
            (l == 0) ? 1 : 0
        };
        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayoutUpAdd_, 0, 1, &setsUpAdd_[l], 0, nullptr);
        vkCmdPushConstants(cmd, pipeLayoutUpAdd_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
        vkCmdDispatch(cmd, divUp(pc.fineW, 8), divUp(pc.fineH, 8), 1);
        cmdComputeBarrier(cmd);
    }

    // Pass E: GPU Pack reconBufs_[0] -> packed I420 uint8 outI420Buf_
    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipePackOut_);
    YuvPackOutPC packPc{config_.outWidth, config_.outHeight};
    vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayoutPackOut_, 0, 1, &setPackOut_, 0, nullptr);
    vkCmdPushConstants(cmd, pipeLayoutPackOut_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(packPc), &packPc);
    vkCmdDispatch(cmd, divUp(config_.outWidth / 4, 8), divUp(config_.outHeight, 8), 1);

    VkMemoryBarrier gpuToHost{};
    gpuToHost.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
    gpuToHost.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
    gpuToHost.dstAccessMask = VK_ACCESS_HOST_READ_BIT;
    vkCmdPipelineBarrier(
        cmd,
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        VK_PIPELINE_STAGE_HOST_BIT,
        0, 1, &gpuToHost, 0, nullptr, 0, nullptr
    );

    return vkEndCommandBuffer(cmd) == VK_SUCCESS;
}

bool VulkanEvmEngine::processFrameI420(const uint8_t* inI420, uint8_t* outI420) {
    if (!initialized_ || !inI420 || !outI420) return false;

    std::memcpy(inI420Buf_.mapped, inI420, inI420Bytes_);
    if (!inI420Buf_.isCoherent) {
        VkMappedMemoryRange flushRange{};
        flushRange.sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE;
        flushRange.memory = inI420Buf_.memory;
        flushRange.offset = 0;
        flushRange.size = VK_WHOLE_SIZE;
        vkFlushMappedMemoryRanges(device_, 1, &flushRange);
    }

    vkResetFences(device_, 1, &submitFence_);
    VkCommandBuffer activeCmd = isFirstFrame_ ? cmdFirstFrame_ : cmdSteady_;
    VkSubmitInfo submitInfo{};
    submitInfo.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    submitInfo.commandBufferCount = 1;
    submitInfo.pCommandBuffers = &activeCmd;

    if (vkQueueSubmit(computeQueue_, 1, &submitInfo, submitFence_) != VK_SUCCESS) {
        return false;
    }
    if (vkWaitForFences(device_, 1, &submitFence_, VK_TRUE, 3'000'000'000ULL) != VK_SUCCESS) {
        return false;
    }

    isFirstFrame_ = false;

    if (!outI420Buf_.isCoherent) {
        VkMappedMemoryRange invRange{};
        invRange.sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE;
        invRange.memory = outI420Buf_.memory;
        invRange.offset = 0;
        invRange.size = VK_WHOLE_SIZE;
        vkInvalidateMappedMemoryRanges(device_, 1, &invRange);
    }

    std::memcpy(outI420, outI420Buf_.mapped, outI420Bytes_);
    return true;
}

void VulkanEvmEngine::release() {
    if (device_ != VK_NULL_HANDLE) {
        vkDeviceWaitIdle(device_);

        destroyBuffer(inI420Buf_);
        destroyBuffer(outI420Buf_);
        for (auto& b : gaussBufs_) destroyBuffer(b);
        for (auto& b : lapBufs_) destroyBuffer(b);
        for (auto& b : state1Bufs_) destroyBuffer(b);
        for (auto& b : state2Bufs_) destroyBuffer(b);
        for (auto& b : magLapBufs_) destroyBuffer(b);
        for (auto& b : reconBufs_) destroyBuffer(b);
        gaussBufs_.clear();
        lapBufs_.clear();
        state1Bufs_.clear();
        state2Bufs_.clear();
        magLapBufs_.clear();
        reconBufs_.clear();

        if (descriptorPool_ != VK_NULL_HANDLE) vkDestroyDescriptorPool(device_, descriptorPool_, nullptr);
        descriptorPool_ = VK_NULL_HANDLE;
        setIngest_ = VK_NULL_HANDLE;
        setPackOut_ = VK_NULL_HANDLE;

        if (pipeIngest_ != VK_NULL_HANDLE) vkDestroyPipeline(device_, pipeIngest_, nullptr);
        if (pipeDown_ != VK_NULL_HANDLE) vkDestroyPipeline(device_, pipeDown_, nullptr);
        if (pipeLap_ != VK_NULL_HANDLE) vkDestroyPipeline(device_, pipeLap_, nullptr);
        if (pipeIir_ != VK_NULL_HANDLE) vkDestroyPipeline(device_, pipeIir_, nullptr);
        if (pipeUpAdd_ != VK_NULL_HANDLE) vkDestroyPipeline(device_, pipeUpAdd_, nullptr);
        if (pipePackOut_ != VK_NULL_HANDLE) vkDestroyPipeline(device_, pipePackOut_, nullptr);
        pipeIngest_ = pipeDown_ = pipeLap_ = pipeIir_ = pipeUpAdd_ = pipePackOut_ = VK_NULL_HANDLE;

        if (pipeLayoutIngest_ != VK_NULL_HANDLE) vkDestroyPipelineLayout(device_, pipeLayoutIngest_, nullptr);
        if (pipeLayoutDown_ != VK_NULL_HANDLE) vkDestroyPipelineLayout(device_, pipeLayoutDown_, nullptr);
        if (pipeLayoutLap_ != VK_NULL_HANDLE) vkDestroyPipelineLayout(device_, pipeLayoutLap_, nullptr);
        if (pipeLayoutIir_ != VK_NULL_HANDLE) vkDestroyPipelineLayout(device_, pipeLayoutIir_, nullptr);
        if (pipeLayoutUpAdd_ != VK_NULL_HANDLE) vkDestroyPipelineLayout(device_, pipeLayoutUpAdd_, nullptr);
        if (pipeLayoutPackOut_ != VK_NULL_HANDLE) vkDestroyPipelineLayout(device_, pipeLayoutPackOut_, nullptr);
        pipeLayoutIngest_ = pipeLayoutDown_ = pipeLayoutLap_ = pipeLayoutIir_ = pipeLayoutUpAdd_ = pipeLayoutPackOut_ = VK_NULL_HANDLE;

        if (layout2Buf_ != VK_NULL_HANDLE) vkDestroyDescriptorSetLayout(device_, layout2Buf_, nullptr);
        if (layout3Buf_ != VK_NULL_HANDLE) vkDestroyDescriptorSetLayout(device_, layout3Buf_, nullptr);
        if (layout4Buf_ != VK_NULL_HANDLE) vkDestroyDescriptorSetLayout(device_, layout4Buf_, nullptr);
        layout2Buf_ = layout3Buf_ = layout4Buf_ = VK_NULL_HANDLE;

        if (submitFence_ != VK_NULL_HANDLE) vkDestroyFence(device_, submitFence_, nullptr);
        submitFence_ = VK_NULL_HANDLE;

        if (commandPool_ != VK_NULL_HANDLE) vkDestroyCommandPool(device_, commandPool_, nullptr);
        commandPool_ = VK_NULL_HANDLE;
        cmdFirstFrame_ = VK_NULL_HANDLE;
        cmdSteady_ = VK_NULL_HANDLE;

        vkDestroyDevice(device_, nullptr);
        device_ = VK_NULL_HANDLE;
    }

    if (instance_ != VK_NULL_HANDLE) {
        vkDestroyInstance(instance_, nullptr);
        instance_ = VK_NULL_HANDLE;
    }
    physicalDevice_ = VK_NULL_HANDLE;
    computeQueue_ = VK_NULL_HANDLE;
    initialized_ = false;
}

} // namespace mma
