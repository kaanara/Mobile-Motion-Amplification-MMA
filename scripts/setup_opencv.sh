#!/usr/bin/env bash
set -euo pipefail

# Repeatable setup script for OpenCV 4.10.0 Android SDK
# Configures sdk/opencv and updates local.properties with opencv.dir

OPENCV_VERSION="${OPENCV_VERSION:-4.10.0}"
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK_ROOT="${REPO_ROOT}/sdk"
OPENCV_DEST="${SDK_ROOT}/opencv"
ZIP_PATH="${SDK_ROOT}/opencv-${OPENCV_VERSION}-android-sdk.zip"
DOWNLOAD_URL="https://github.com/opencv/opencv/releases/download/${OPENCV_VERSION}/opencv-${OPENCV_VERSION}-android-sdk.zip"

mkdir -p "${SDK_ROOT}"

if [[ -f "${OPENCV_DEST}/sdk/native/jni/OpenCVConfig.cmake" ]]; then
    echo "[setup_opencv] OpenCV ${OPENCV_VERSION} Android SDK already present at ${OPENCV_DEST}"
else
    echo "[setup_opencv] Downloading OpenCV ${OPENCV_VERSION} Android SDK..."
    curl -fL --retry 3 --retry-delay 2 -o "${ZIP_PATH}" "${DOWNLOAD_URL}"

    echo "[setup_opencv] Extracting OpenCV ${OPENCV_VERSION} Android SDK..."
    rm -rf "${OPENCV_DEST}" "${SDK_ROOT}/OpenCV-android-sdk"
    unzip -q "${ZIP_PATH}" -d "${SDK_ROOT}"
    mv "${SDK_ROOT}/OpenCV-android-sdk" "${OPENCV_DEST}"
    rm -f "${ZIP_PATH}"
fi

if [[ ! -f "${OPENCV_DEST}/sdk/native/jni/OpenCVConfig.cmake" ]]; then
    echo "[setup_opencv] ERROR: OpenCVConfig.cmake not found after extraction!" >&2
    exit 1
fi

LOCAL_PROPS="${REPO_ROOT}/local.properties"
TOUCHED_PROPS=false
if [[ ! -f "${LOCAL_PROPS}" ]]; then
    touch "${LOCAL_PROPS}"
    TOUCHED_PROPS=true
fi

if [[ -n "${ANDROID_HOME:-}" ]] && ! grep -q "^sdk.dir=" "${LOCAL_PROPS}"; then
    echo "sdk.dir=${ANDROID_HOME}" >> "${LOCAL_PROPS}"
fi

if grep -q "^opencv.dir=" "${LOCAL_PROPS}"; then
    sed -i.bak "s|^opencv.dir=.*|opencv.dir=${OPENCV_DEST}|" "${LOCAL_PROPS}"
    rm -f "${LOCAL_PROPS}.bak"
else
    echo "opencv.dir=${OPENCV_DEST}" >> "${LOCAL_PROPS}"
fi

echo "[setup_opencv] OpenCV Android SDK configured successfully:"
echo "  OpenCVConfig.cmake : ${OPENCV_DEST}/sdk/native/jni/OpenCVConfig.cmake"
echo "  local.properties   : opencv.dir=${OPENCV_DEST}"
