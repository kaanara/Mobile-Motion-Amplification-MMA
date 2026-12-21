#pragma once

#include "EvmTypes.h"
#include "IirBandpassFilter.h"
#include "OpenCvEvmEngine.h"
#include <string>
#include <vector>
#include <vulkan/vulkan.h>

namespace mma {

/**
 * Headless Vulkan 1.3 Compute Shader EVM Engine targeting the Qualcomm Adreno 830 GPU
 * (Snapdragon 8 Elite on Samsung Galaxy S25 Ultra).
 *
 * - Uses 16x4 (64-thread) workgroups tailored to Adreno wave64 execution.
 * - Keeps Direct Form II Transposed (DF2T) 2nd-order Butterworth IIR state pyramids (s1, s2)
 *   permanently resident in DEVICE_LOCAL GPU memory across the entire video stream.
 * - Chains all pyramid downsamples, Laplacian subtractions, IIR bandpass updates, and
 *   reconstruction passes into a single VkQueueSubmit per frame.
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
    };

    struct LevelDims {
        int width = 0;
        int height = 0;
    };

    bool createBuffer(VkDeviceSize sizeBytes, VkBufferUsageFlags usage, VkMemoryPropertyFlags props, GpuBuffer& out);
    void destroyBuffer(GpuBuffer& buf);
    uint32_t findMemoryType(uint32_t typeFilter, VkMemoryPropertyFlags properties, bool* found) const;
    bool createShaderModule(const uint32_t* code, size_t sizeBytes, VkShaderModule& outModule);
    bool buildPipelines();
    bool allocatePyramidBuffersAndDescriptors();

    EvmConfig config_{};
    BiquadCoefficients biquad_{};
    std::vector<float> levelAlphas_{};
    std::vector<LevelDims> levelDims_{};
    bool isFirstFrame_ = true;
    bool initialized_ = false;
    std::string deviceName_ = "Unavailable";

    // Reuses OpenCvEvmEngine's fast rotation/crop/resize pre-step & UV half-plane scratch
    OpenCvEvmEngine cpuPreproc_{};
    cv::Mat fullU8_, fullV8_;
    cv::Mat outY8_, outUFull8_, outVFull8_, outUHalf8_, outVHalf8_;

    VkInstance instance_ = VK_NULL_HANDLE;
    VkPhysicalDevice physicalDevice_ = VK_NULL_HANDLE;
    VkDevice device_ = VK_NULL_HANDLE;
    VkQueue computeQueue_ = VK_NULL_HANDLE;
    uint32_t computeQueueFamilyIdx_ = 0;

    VkCommandPool commandPool_ = VK_NULL_HANDLE;
    VkCommandBuffer commandBuffer_ = VK_NULL_HANDLE;
    VkFence submitFence_ = VK_NULL_HANDLE;

    VkDescriptorSetLayout layout2Buf_ = VK_NULL_HANDLE; // pyr_down
    VkDescriptorSetLayout layout3Buf_ = VK_NULL_HANDLE; // pyr_laplacian & pyr_up_add
    VkDescriptorSetLayout layout4Buf_ = VK_NULL_HANDLE; // iir_amplify

    VkPipelineLayout pipeLayoutDown_ = VK_NULL_HANDLE;
    VkPipelineLayout pipeLayoutLap_ = VK_NULL_HANDLE;
    VkPipelineLayout pipeLayoutIir_ = VK_NULL_HANDLE;
    VkPipelineLayout pipeLayoutUpAdd_ = VK_NULL_HANDLE;

    VkPipeline pipeDown_ = VK_NULL_HANDLE;
    VkPipeline pipeLap_ = VK_NULL_HANDLE;
    VkPipeline pipeIir_ = VK_NULL_HANDLE;
    VkPipeline pipeUpAdd_ = VK_NULL_HANDLE;

    VkDescriptorPool descriptorPool_ = VK_NULL_HANDLE;
    std::vector<VkDescriptorSet> setsDown_;
    std::vector<VkDescriptorSet> setsLap_;
    std::vector<VkDescriptorSet> setsIir_;
    std::vector<VkDescriptorSet> setsUpAdd_;

    std::vector<GpuBuffer> gaussBufs_;
    std::vector<GpuBuffer> lapBufs_;
    std::vector<GpuBuffer> state1Bufs_;
    std::vector<GpuBuffer> state2Bufs_;
    std::vector<GpuBuffer> magLapBufs_;
    std::vector<GpuBuffer> reconBufs_;
};

} // namespace mma
