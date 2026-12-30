#pragma once

#include "EvmTypes.h"
#include "IirBandpassFilter.h"
#include <string>
#include <vector>
#include <vulkan/vulkan.h>

namespace mma {

/**
 * Headless portable Vulkan 1.0+ Compute Shader EVM Engine for mobile GPUs
 * (Adreno, Mali, Immortalis, Xclipse, PowerVR, etc.).
 *
 * - Runs packed I420 ingest, rotation/crop/scaling, and Stage-1 spatial denoising directly on GPU.
 * - Executes 8x8 workgroup Gaussian/Laplacian pyramids, DF2T IIR bandpass, and pyramid collapse
 *   using pre-recorded command buffers on DEVICE_LOCAL storage buffers.
 * - Packs output I420 on GPU into a HOST_CACHED readback buffer (~6.2 MB vs 66.4 MB host traffic).
 */
class VulkanEvmEngine {
public:
    VulkanEvmEngine() = default;
    ~VulkanEvmEngine();

    VulkanEvmEngine(const VulkanEvmEngine&) = delete;
    VulkanEvmEngine& operator=(const VulkanEvmEngine&) = delete;

    bool initialize(const EvmConfig& config);
    bool processFrameI420(const uint8_t* inI420, uint8_t* outI420);
    void release();

    const std::string& deviceName() const { return deviceName_; }
    bool isReady() const { return initialized_; }

private:
    struct GpuBuffer {
        VkBuffer buffer = VK_NULL_HANDLE;
        VkDeviceMemory memory = VK_NULL_HANDLE;
        VkDeviceSize sizeBytes = 0;
        void* mapped = nullptr;
        bool isCoherent = true;
    };

    struct LevelDims {
        int width = 0;
        int height = 0;
    };

    bool createBuffer(
        VkDeviceSize sizeBytes,
        VkBufferUsageFlags usage,
        VkMemoryPropertyFlags props,
        bool preferCached,
        GpuBuffer& out
    );
    void destroyBuffer(GpuBuffer& buf);
    uint32_t findMemoryType(uint32_t typeFilter, VkMemoryPropertyFlags properties, bool* found) const;
    bool createShaderModule(const uint32_t* code, size_t sizeBytes, VkShaderModule& outModule);
    bool buildPipelines();
    bool allocatePyramidBuffersAndDescriptors();
    bool recordCommandBuffer(VkCommandBuffer cmd, bool firstFrame);

    EvmConfig config_{};
    BiquadCoefficients biquad_{};
    std::vector<float> levelAlphas_{};
    std::vector<LevelDims> levelDims_{};
    size_t inI420Bytes_ = 0;
    size_t outI420Bytes_ = 0;
    bool isFirstFrame_ = true;
    bool initialized_ = false;
    std::string deviceName_ = "Unavailable";
    VkDeviceSize nonCoherentAtomSize_ = 64;

    VkInstance instance_ = VK_NULL_HANDLE;
    VkPhysicalDevice physicalDevice_ = VK_NULL_HANDLE;
    VkDevice device_ = VK_NULL_HANDLE;
    VkQueue computeQueue_ = VK_NULL_HANDLE;
    uint32_t computeQueueFamilyIdx_ = 0;

    VkCommandPool commandPool_ = VK_NULL_HANDLE;
    VkCommandBuffer cmdFirstFrame_ = VK_NULL_HANDLE;
    VkCommandBuffer cmdSteady_ = VK_NULL_HANDLE;
    VkFence submitFence_ = VK_NULL_HANDLE;

    VkDescriptorSetLayout layout2Buf_ = VK_NULL_HANDLE; // yuv_ingest, pyr_down, yuv_pack_out
    VkDescriptorSetLayout layout3Buf_ = VK_NULL_HANDLE; // pyr_laplacian & pyr_up_add
    VkDescriptorSetLayout layout4Buf_ = VK_NULL_HANDLE; // iir_amplify

    VkPipelineLayout pipeLayoutIngest_ = VK_NULL_HANDLE;
    VkPipelineLayout pipeLayoutDown_ = VK_NULL_HANDLE;
    VkPipelineLayout pipeLayoutLap_ = VK_NULL_HANDLE;
    VkPipelineLayout pipeLayoutIir_ = VK_NULL_HANDLE;
    VkPipelineLayout pipeLayoutUpAdd_ = VK_NULL_HANDLE;
    VkPipelineLayout pipeLayoutPackOut_ = VK_NULL_HANDLE;

    VkPipeline pipeIngest_ = VK_NULL_HANDLE;
    VkPipeline pipeDown_ = VK_NULL_HANDLE;
    VkPipeline pipeLap_ = VK_NULL_HANDLE;
    VkPipeline pipeIir_ = VK_NULL_HANDLE;
    VkPipeline pipeUpAdd_ = VK_NULL_HANDLE;
    VkPipeline pipePackOut_ = VK_NULL_HANDLE;

    VkDescriptorPool descriptorPool_ = VK_NULL_HANDLE;
    VkDescriptorSet setIngest_ = VK_NULL_HANDLE;
    VkDescriptorSet setPackOut_ = VK_NULL_HANDLE;
    std::vector<VkDescriptorSet> setsDown_;
    std::vector<VkDescriptorSet> setsLap_;
    std::vector<VkDescriptorSet> setsIir_;
    std::vector<VkDescriptorSet> setsUpAdd_;

    GpuBuffer inI420Buf_{};
    GpuBuffer outI420Buf_{};
    std::vector<GpuBuffer> gaussBufs_;
    std::vector<GpuBuffer> lapBufs_;
    std::vector<GpuBuffer> state1Bufs_;
    std::vector<GpuBuffer> state2Bufs_;
    std::vector<GpuBuffer> magLapBufs_;
    std::vector<GpuBuffer> reconBufs_;
};

} // namespace mma
