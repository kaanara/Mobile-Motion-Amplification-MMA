#include "VulkanEvmEngine.h"
#include <android/log.h>
#include <opencv2/imgproc.hpp>
#include <algorithm>
#include <cstring>

#define LOG_TAG "VulkanEvmEngine"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace mma {

namespace {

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

inline uint32_t divUp(int total, int groupSize) {
    return static_cast<uint32_t>((total + groupSize - 1) / groupSize);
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

    config_ = config;
    config_.pyramidLevels = std::clamp(config.pyramidLevels, 3, 5);
    if (!preproc_.configure(config_)) {
        return false;
    }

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
    appInfo.applicationVersion = VK_MAKE_VERSION(1, 1, 0);
    appInfo.pEngineName = "VulkanComputeEVM";
    appInfo.engineVersion = VK_MAKE_VERSION(1, 1, 0);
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

    // Validate compute limits for 8x8 workgroups, push constants, and level-0 storage buffer size
    const VkDeviceSize level0Bytes = static_cast<VkDeviceSize>(config_.outWidth) *
                                     static_cast<VkDeviceSize>(config_.outHeight) *
                                     sizeof(float) * 4;
    if (bestProps.limits.maxComputeWorkGroupInvocations < 64 ||
        bestProps.limits.maxComputeWorkGroupSize[0] < 8 ||
        bestProps.limits.maxComputeWorkGroupSize[1] < 8 ||
        bestProps.limits.maxPushConstantsSize < sizeof(IirAmplifyPC) ||
        level0Bytes > bestProps.limits.maxStorageBufferRange) {
        ALOGW("Vulkan GPU %s limits insufficient for %dx%d compute EVM; falling back to OpenCV CPU",
              deviceName_.c_str(), config_.outWidth, config_.outHeight);
        release();
        return false;
    }

    nonCoherentAtomSize_ = std::max<VkDeviceSize>(1, bestProps.limits.nonCoherentAtomSize);

    // Verify total pyramid memory fits comfortably within 45% of largest DEVICE_LOCAL heap
    VkDeviceSize totalPyramidBytes = 0;
    {
        int lw = config_.outWidth;
        int lh = config_.outHeight;
        const int L = config_.pyramidLevels;
        for (int l = 0; l <= L; ++l) {
            const VkDeviceSize b = static_cast<VkDeviceSize>(lw) *
                                   static_cast<VkDeviceSize>(lh) *
                                   sizeof(float) * 4;
            // gaussBufs_ has L+1 levels; lap, state1, state2, magLap, recon each have L levels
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
    poolInfo.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    if (vkCreateCommandPool(device_, &poolInfo, nullptr, &commandPool_) != VK_SUCCESS) {
        release();
        return false;
    }

    VkCommandBufferAllocateInfo cbAlloc{};
    cbAlloc.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    cbAlloc.commandPool = commandPool_;
    cbAlloc.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cbAlloc.commandBufferCount = 1;
    if (vkAllocateCommandBuffers(device_, &cbAlloc, &commandBuffer_) != VK_SUCCESS) {
        release();
        return false;
    }

    VkFenceCreateInfo fenceInfo{};
    fenceInfo.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    if (vkCreateFence(device_, &fenceInfo, nullptr, &submitFence_) != VK_SUCCESS) {
        release();
        return false;
    }

    if (!buildPipelines() || !allocatePyramidBuffersAndDescriptors()) {
        ALOGW("Failed building Vulkan compute pipelines or buffers");
        release();
        return false;
    }

    isFirstFrame_ = true;
    initialized_ = true;
    ALOGI("Initialized Vulkan Compute EVM on GPU: %s (%dx%d, levels=%d)",
          deviceName_.c_str(), config_.outWidth, config_.outHeight, config_.pyramidLevels);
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

    if (!makePipeLayout(layout2Buf_, sizeof(PyrDownPC), pipeLayoutDown_) ||
        !makePipeLayout(layout3Buf_, sizeof(PyrLapPC), pipeLayoutLap_) ||
        !makePipeLayout(layout4Buf_, sizeof(IirAmplifyPC), pipeLayoutIir_) ||
        !makePipeLayout(layout3Buf_, sizeof(PyrUpAddPC), pipeLayoutUpAdd_)) {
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

    return makeComputePipe(kPyrDownSpv, sizeof(kPyrDownSpv), pipeLayoutDown_, pipeDown_) &&
           makeComputePipe(kPyrLaplacianSpv, sizeof(kPyrLaplacianSpv), pipeLayoutLap_, pipeLap_) &&
           makeComputePipe(kIirAmplifySpv, sizeof(kIirAmplifySpv), pipeLayoutIir_, pipeIir_) &&
           makeComputePipe(kPyrUpAddSpv, sizeof(kPyrUpAddSpv), pipeLayoutUpAdd_, pipeUpAdd_);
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
        // 1. Prefer unified DEVICE_LOCAL | HOST_VISIBLE | HOST_COHERENT (zero-copy mobile UMA)
        memTypeIdx = findMemoryType(
            memReq.memoryTypeBits,
            VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT |
                VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT |
                VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
            &found
        );
        // 2. Fallback: HOST_VISIBLE | HOST_COHERENT
        if (!found) {
            memTypeIdx = findMemoryType(
                memReq.memoryTypeBits,
                VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                &found
            );
        }
        // 3. Fallback: non-coherent HOST_VISIBLE (explicit flush/invalidate on submit/readback)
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

    gaussBufs_.resize(L + 1);
    lapBufs_.resize(L);
    state1Bufs_.resize(L);
    state2Bufs_.resize(L);
    magLapBufs_.resize(L);
    reconBufs_.resize(L);

    constexpr VkBufferUsageFlags kStorageUsage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
    constexpr VkMemoryPropertyFlags kHostVisible = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT;
    constexpr VkMemoryPropertyFlags kDeviceLocal = VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;

    for (int l = 0; l <= L; ++l) {
        const VkDeviceSize bytes = static_cast<VkDeviceSize>(levelDims_[l].width) *
                                   static_cast<VkDeviceSize>(levelDims_[l].height) *
                                   sizeof(float) * 4;
        const VkMemoryPropertyFlags gProps = (l == 0) ? kHostVisible : kDeviceLocal;
        if (!createBuffer(bytes, kStorageUsage, gProps, gaussBufs_[l])) return false;

        if (l < L) {
            if (!createBuffer(bytes, kStorageUsage, kDeviceLocal, lapBufs_[l])) return false;
            if (!createBuffer(bytes, kStorageUsage, kDeviceLocal, state1Bufs_[l])) return false;
            if (!createBuffer(bytes, kStorageUsage, kDeviceLocal, state2Bufs_[l])) return false;
            if (!createBuffer(bytes, kStorageUsage, kDeviceLocal, magLapBufs_[l])) return false;
            const VkMemoryPropertyFlags rProps = (l == 0) ? kHostVisible : kDeviceLocal;
            if (!createBuffer(bytes, kStorageUsage, rProps, reconBufs_[l])) return false;
        }
    }

    // 4 descriptor sets per level (Down: 2, Lap: 3, IIR: 4, UpAdd: 3 => 12 storage buffer descriptors/level)
    VkDescriptorPoolSize poolSize{};
    poolSize.type = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    poolSize.descriptorCount = static_cast<uint32_t>(L * 12);

    VkDescriptorPoolCreateInfo poolInfo{};
    poolInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
    poolInfo.maxSets = static_cast<uint32_t>(L * 4);
    poolInfo.poolSizeCount = 1;
    poolInfo.pPoolSizes = &poolSize;
    if (vkCreateDescriptorPool(device_, &poolInfo, nullptr, &descriptorPool_) != VK_SUCCESS) {
        return false;
    }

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

    if (!allocSets(layout2Buf_, setsDown_) ||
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

    for (int l = 0; l < L; ++l) {
        bindBuffers(setsDown_[l], {&gaussBufs_[l], &gaussBufs_[l + 1]});
        bindBuffers(setsLap_[l], {&gaussBufs_[l], &gaussBufs_[l + 1], &lapBufs_[l]});
        bindBuffers(setsIir_[l], {&lapBufs_[l], &state1Bufs_[l], &state2Bufs_[l], &magLapBufs_[l]});
        const GpuBuffer* coarseRecon = (l == L - 1) ? &gaussBufs_[L] : &reconBufs_[l + 1];
        bindBuffers(setsUpAdd_[l], {coarseRecon, &magLapBufs_[l], &reconBufs_[l]});
    }

    return true;
}

bool VulkanEvmEngine::processFrameI420(const uint8_t* inI420, uint8_t* outI420) {
    if (!initialized_ || !inI420 || !outI420) return false;

    const int outW = config_.outWidth;
    const int outH = config_.outHeight;

    // 1. Normalize rotation / ROI crop / target resolution & pack float4 into mapped gaussBufs_[0]
    cv::Mat y8, uHalf8, vHalf8;
    preproc_.preprocessI420ToPlanes(inI420, y8, uHalf8, vHalf8);
    cv::resize(uHalf8, fullU8_, cv::Size(outW, outH), 0, 0, cv::INTER_LINEAR);
    cv::resize(vHalf8, fullV8_, cv::Size(outW, outH), 0, 0, cv::INTER_LINEAR);

    auto* mappedIn = static_cast<float*>(gaussBufs_[0].mapped);
    constexpr float kInv255 = 1.0f / 255.0f;

    cv::parallel_for_(cv::Range(0, outH), [&](const cv::Range& range) {
        for (int r = range.start; r < range.end; ++r) {
            const uint8_t* py = y8.ptr<uint8_t>(r);
            const uint8_t* pu = fullU8_.ptr<uint8_t>(r);
            const uint8_t* pv = fullV8_.ptr<uint8_t>(r);
            float* dstRow = mappedIn + static_cast<size_t>(r) * static_cast<size_t>(outW) * 4;
            for (int c = 0; c < outW; ++c) {
                dstRow[4 * c + 0] = static_cast<float>(py[c]) * kInv255;
                dstRow[4 * c + 1] = static_cast<float>(pu[c]) * kInv255;
                dstRow[4 * c + 2] = static_cast<float>(pv[c]) * kInv255;
                dstRow[4 * c + 3] = 0.0f;
            }
        }
    });

    if (!gaussBufs_[0].isCoherent) {
        VkMappedMemoryRange flushRange{};
        flushRange.sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE;
        flushRange.memory = gaussBufs_[0].memory;
        flushRange.offset = 0;
        flushRange.size = VK_WHOLE_SIZE;
        vkFlushMappedMemoryRanges(device_, 1, &flushRange);
    }

    // 2. Record single command buffer executing all pyramid + DF2T IIR + reconstruction dispatches
    vkResetCommandBuffer(commandBuffer_, 0);
    VkCommandBufferBeginInfo beginInfo{};
    beginInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    beginInfo.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    if (vkBeginCommandBuffer(commandBuffer_, &beginInfo) != VK_SUCCESS) {
        return false;
    }

    VkMemoryBarrier hostToGpu{};
    hostToGpu.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
    hostToGpu.srcAccessMask = VK_ACCESS_HOST_WRITE_BIT;
    hostToGpu.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
    vkCmdPipelineBarrier(
        commandBuffer_,
        VK_PIPELINE_STAGE_HOST_BIT,
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        0, 1, &hostToGpu, 0, nullptr, 0, nullptr
    );

    const int L = config_.pyramidLevels;

    // Pass A: Gaussian Downsampling
    vkCmdBindPipeline(commandBuffer_, VK_PIPELINE_BIND_POINT_COMPUTE, pipeDown_);
    for (int l = 0; l < L; ++l) {
        PyrDownPC pc{
            levelDims_[l].width,
            levelDims_[l].height,
            levelDims_[l + 1].width,
            levelDims_[l + 1].height
        };
        vkCmdBindDescriptorSets(commandBuffer_, VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayoutDown_, 0, 1, &setsDown_[l], 0, nullptr);
        vkCmdPushConstants(commandBuffer_, pipeLayoutDown_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
        vkCmdDispatch(commandBuffer_, divUp(pc.dstW, 8), divUp(pc.dstH, 8), 1);
        cmdComputeBarrier(commandBuffer_);
    }

    // Pass B: Laplacian Band Extraction (can run all levels before single barrier)
    vkCmdBindPipeline(commandBuffer_, VK_PIPELINE_BIND_POINT_COMPUTE, pipeLap_);
    for (int l = 0; l < L; ++l) {
        PyrLapPC pc{
            levelDims_[l].width,
            levelDims_[l].height,
            levelDims_[l + 1].width,
            levelDims_[l + 1].height
        };
        vkCmdBindDescriptorSets(commandBuffer_, VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayoutLap_, 0, 1, &setsLap_[l], 0, nullptr);
        vkCmdPushConstants(commandBuffer_, pipeLayoutLap_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
        vkCmdDispatch(commandBuffer_, divUp(pc.fineW, 8), divUp(pc.fineH, 8), 1);
    }
    cmdComputeBarrier(commandBuffer_);

    // Pass C: GPU-Resident DF2T 2nd-Order Butterworth IIR Bandpass + Coring Denoise + Amplification
    const int denoiseStrength = config_.denoiseStrength;
    const float effChromaAtten = IirBandpassFilter::effectiveChromaAttenuation(
        config_.chromaAttenuation, denoiseStrength
    );
    const float maxDelta = IirBandpassFilter::computeMaxDelta(denoiseStrength);

    vkCmdBindPipeline(commandBuffer_, VK_PIPELINE_BIND_POINT_COMPUTE, pipeIir_);
    for (int l = 0; l < L; ++l) {
        const float alphaY = levelAlphas_[l];
        const float coringY = IirBandpassFilter::computeCoringThresholdY(l, denoiseStrength);
        IirAmplifyPC pc{
            levelDims_[l].width,
            levelDims_[l].height,
            isFirstFrame_ ? 1 : 0,
            biquad_.b0,
            biquad_.a1,
            biquad_.a2,
            alphaY,
            alphaY * effChromaAtten,
            coringY,
            coringY * 1.35f,
            maxDelta
        };
        vkCmdBindDescriptorSets(commandBuffer_, VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayoutIir_, 0, 1, &setsIir_[l], 0, nullptr);
        vkCmdPushConstants(commandBuffer_, pipeLayoutIir_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
        vkCmdDispatch(commandBuffer_, divUp(pc.width, 8), divUp(pc.height, 8), 1);
    }
    cmdComputeBarrier(commandBuffer_);

    // Pass D: Collapse Magnified Laplacian Pyramid from L - 1 down to 0
    vkCmdBindPipeline(commandBuffer_, VK_PIPELINE_BIND_POINT_COMPUTE, pipeUpAdd_);
    for (int l = L - 1; l >= 0; --l) {
        PyrUpAddPC pc{
            levelDims_[l].width,
            levelDims_[l].height,
            levelDims_[l + 1].width,
            levelDims_[l + 1].height,
            (l == 0) ? 1 : 0
        };
        vkCmdBindDescriptorSets(commandBuffer_, VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayoutUpAdd_, 0, 1, &setsUpAdd_[l], 0, nullptr);
        vkCmdPushConstants(commandBuffer_, pipeLayoutUpAdd_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
        vkCmdDispatch(commandBuffer_, divUp(pc.fineW, 8), divUp(pc.fineH, 8), 1);
        cmdComputeBarrier(commandBuffer_);
    }

    VkMemoryBarrier gpuToHost{};
    gpuToHost.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
    gpuToHost.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
    gpuToHost.dstAccessMask = VK_ACCESS_HOST_READ_BIT;
    vkCmdPipelineBarrier(
        commandBuffer_,
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        VK_PIPELINE_STAGE_HOST_BIT,
        0, 1, &gpuToHost, 0, nullptr, 0, nullptr
    );

    if (vkEndCommandBuffer(commandBuffer_) != VK_SUCCESS) {
        return false;
    }

    vkResetFences(device_, 1, &submitFence_);
    VkSubmitInfo submitInfo{};
    submitInfo.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    submitInfo.commandBufferCount = 1;
    submitInfo.pCommandBuffers = &commandBuffer_;

    if (vkQueueSubmit(computeQueue_, 1, &submitInfo, submitFence_) != VK_SUCCESS) {
        return false;
    }
    if (vkWaitForFences(device_, 1, &submitFence_, VK_TRUE, 3'000'000'000ULL) != VK_SUCCESS) {
        return false;
    }

    isFirstFrame_ = false;

    if (!reconBufs_[0].isCoherent) {
        VkMappedMemoryRange invRange{};
        invRange.sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE;
        invRange.memory = reconBufs_[0].memory;
        invRange.offset = 0;
        invRange.size = VK_WHOLE_SIZE;
        vkInvalidateMappedMemoryRanges(device_, 1, &invRange);
    }

    // 3. Read back reconstructed mapped buffer -> packed planar I420
    const auto* mappedOut = static_cast<const float*>(reconBufs_[0].mapped);
    outY8_.create(outH, outW, CV_8UC1);
    outUFull8_.create(outH, outW, CV_8UC1);
    outVFull8_.create(outH, outW, CV_8UC1);

    cv::parallel_for_(cv::Range(0, outH), [&](const cv::Range& range) {
        for (int r = range.start; r < range.end; ++r) {
            const float* srcRow = mappedOut + static_cast<size_t>(r) * static_cast<size_t>(outW) * 4;
            uint8_t* py = outY8_.ptr<uint8_t>(r);
            uint8_t* pu = outUFull8_.ptr<uint8_t>(r);
            uint8_t* pv = outVFull8_.ptr<uint8_t>(r);
            for (int c = 0; c < outW; ++c) {
                const float yf = std::clamp(srcRow[4 * c + 0], 0.0f, 1.0f);
                const float uf = std::clamp(srcRow[4 * c + 1], 0.0f, 1.0f);
                const float vf = std::clamp(srcRow[4 * c + 2], 0.0f, 1.0f);
                py[c] = static_cast<uint8_t>(yf * 255.0f + 0.5f);
                pu[c] = static_cast<uint8_t>(uf * 255.0f + 0.5f);
                pv[c] = static_cast<uint8_t>(vf * 255.0f + 0.5f);
            }
        }
    });

    cv::resize(outUFull8_, outUHalf8_, cv::Size(outW / 2, outH / 2), 0, 0, cv::INTER_AREA);
    cv::resize(outVFull8_, outVHalf8_, cv::Size(outW / 2, outH / 2), 0, 0, cv::INTER_AREA);

    const size_t outYBytes = static_cast<size_t>(outW) * static_cast<size_t>(outH);
    const size_t outUvBytes = static_cast<size_t>(outW / 2) * static_cast<size_t>(outH / 2);

    std::memcpy(outI420, outY8_.data, outYBytes);
    std::memcpy(outI420 + outYBytes, outUHalf8_.data, outUvBytes);
    std::memcpy(outI420 + outYBytes + outUvBytes, outVHalf8_.data, outUvBytes);
    return true;
}

void VulkanEvmEngine::release() {
    if (device_ != VK_NULL_HANDLE) {
        vkDeviceWaitIdle(device_);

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

        if (pipeDown_ != VK_NULL_HANDLE) vkDestroyPipeline(device_, pipeDown_, nullptr);
        if (pipeLap_ != VK_NULL_HANDLE) vkDestroyPipeline(device_, pipeLap_, nullptr);
        if (pipeIir_ != VK_NULL_HANDLE) vkDestroyPipeline(device_, pipeIir_, nullptr);
        if (pipeUpAdd_ != VK_NULL_HANDLE) vkDestroyPipeline(device_, pipeUpAdd_, nullptr);
        pipeDown_ = pipeLap_ = pipeIir_ = pipeUpAdd_ = VK_NULL_HANDLE;

        if (pipeLayoutDown_ != VK_NULL_HANDLE) vkDestroyPipelineLayout(device_, pipeLayoutDown_, nullptr);
        if (pipeLayoutLap_ != VK_NULL_HANDLE) vkDestroyPipelineLayout(device_, pipeLayoutLap_, nullptr);
        if (pipeLayoutIir_ != VK_NULL_HANDLE) vkDestroyPipelineLayout(device_, pipeLayoutIir_, nullptr);
        if (pipeLayoutUpAdd_ != VK_NULL_HANDLE) vkDestroyPipelineLayout(device_, pipeLayoutUpAdd_, nullptr);
        pipeLayoutDown_ = pipeLayoutLap_ = pipeLayoutIir_ = pipeLayoutUpAdd_ = VK_NULL_HANDLE;

        if (layout2Buf_ != VK_NULL_HANDLE) vkDestroyDescriptorSetLayout(device_, layout2Buf_, nullptr);
        if (layout3Buf_ != VK_NULL_HANDLE) vkDestroyDescriptorSetLayout(device_, layout3Buf_, nullptr);
        if (layout4Buf_ != VK_NULL_HANDLE) vkDestroyDescriptorSetLayout(device_, layout4Buf_, nullptr);
        layout2Buf_ = layout3Buf_ = layout4Buf_ = VK_NULL_HANDLE;

        if (submitFence_ != VK_NULL_HANDLE) vkDestroyFence(device_, submitFence_, nullptr);
        submitFence_ = VK_NULL_HANDLE;

        if (commandPool_ != VK_NULL_HANDLE) vkDestroyCommandPool(device_, commandPool_, nullptr);
        commandPool_ = VK_NULL_HANDLE;
        commandBuffer_ = VK_NULL_HANDLE;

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
