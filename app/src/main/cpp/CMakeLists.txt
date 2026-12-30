cmake_minimum_required(VERSION 3.22.1)
project("mma_evm" LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Ensure OpenCV Android SDK root OpenCVConfig.cmake resolves the active ABI across all CMake versions
if(NOT DEFINED ANDROID_NDK_ABI_NAME)
    set(ANDROID_NDK_ABI_NAME "${ANDROID_ABI}")
endif()

find_package(OpenCV REQUIRED COMPONENTS core imgproc)
message(STATUS "[MMA] Found OpenCV ${OpenCV_VERSION} for ABI=${ANDROID_ABI}: ${OpenCV_LIBS}")

# Locate glslc bundled inside Android NDK r27 shader-tools across Linux / macOS / Windows hosts
find_program(
    NDK_GLSLC_EXECUTABLE
    NAMES glslc glslc.exe
    PATHS
        "${ANDROID_NDK}/shader-tools/linux-x86_64"
        "${ANDROID_NDK}/shader-tools/darwin-x86_64"
        "${ANDROID_NDK}/shader-tools/darwin-aarch64"
        "${ANDROID_NDK}/shader-tools/windows-x86_64"
    NO_DEFAULT_PATH
)
if(NOT NDK_GLSLC_EXECUTABLE)
    find_program(NDK_GLSLC_EXECUTABLE NAMES glslc glslc.exe REQUIRED)
endif()
message(STATUS "[MMA] Using Vulkan shader compiler: ${NDK_GLSLC_EXECUTABLE}")

set(SHADER_SRC_DIR "${CMAKE_CURRENT_SOURCE_DIR}/shaders")
set(SHADER_GEN_DIR "${CMAKE_CURRENT_BINARY_DIR}/generated_shaders")
file(MAKE_DIRECTORY "${SHADER_GEN_DIR}")

set(COMPUTE_SHADERS
    yuv_ingest
    pyr_down
    pyr_laplacian
    iir_amplify
    pyr_up_add
    yuv_pack_out
)

set(GENERATED_SPV_HEADERS "")
foreach(SHADER_NAME IN LISTS COMPUTE_SHADERS)
    set(SRC_COMP "${SHADER_SRC_DIR}/${SHADER_NAME}.comp")
    set(OUT_INC  "${SHADER_GEN_DIR}/${SHADER_NAME}.spv.inc")
    add_custom_command(
        OUTPUT "${OUT_INC}"
        COMMAND "${NDK_GLSLC_EXECUTABLE}"
                -fshader-stage=compute
                --target-env=vulkan1.0
                -mfmt=num
                -O
                "${SRC_COMP}"
                -o "${OUT_INC}"
        DEPENDS "${SRC_COMP}"
        COMMENT "Compiling portable Vulkan 1.0+ compute shader ${SHADER_NAME}.comp -> SPIR-V"
        VERBATIM
    )
    list(APPEND GENERATED_SPV_HEADERS "${OUT_INC}")
endforeach()

add_custom_target(mma_vulkan_shaders DEPENDS ${GENERATED_SPV_HEADERS})

add_library(
    mma_evm
    SHARED
    I420FramePreprocessor.cpp
    OpenCvEvmEngine.cpp
    VulkanEvmEngine.cpp
    FftSpectrumAnalyzer.cpp
    evm_jni.cpp
)

add_dependencies(mma_evm mma_vulkan_shaders)

target_include_directories(
    mma_evm
    PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
    "${SHADER_GEN_DIR}"
    ${OpenCV_INCLUDE_DIRS}
)

# 16 KB ELF segment alignment for 64-bit ABIs (Android 15+ page-size compatibility)
if(ANDROID_ABI STREQUAL "arm64-v8a" OR ANDROID_ABI STREQUAL "x86_64")
    target_link_options(
        mma_evm
        PRIVATE
        "-Wl,-z,max-page-size=16384"
    )
endif()

target_link_libraries(
    mma_evm
    PRIVATE
    ${OpenCV_LIBS}
    vulkan
    android
    log
)
