package com.mma.motionamp.processing

import android.media.Image
import android.media.MediaCodecInfo
import com.mma.motionamp.nativebridge.NativeEvmBridge
import java.nio.ByteBuffer

/**
 * Stride-safe, pixelStride-safe, and cropRect-safe YUV_420_888 <-> packed planar I420 converter.
 *
 * Works across Qualcomm, Tensor, Exynos, MediaTek, and software MediaCodec implementations
 * (handling padded decoder heights like 1088 via cropRect, planar I420, semi-planar NV12/NV21,
 * and raw ByteBuffer fallbacks when getOutputImage/getInputImage returns null).
 */
object YuvFrameConverter {

    fun i420ByteSize(width: Int, height: Int): Int {
        return width * height + 2 * (width / 2) * (height / 2)
    }

    /**
     * Copies an arbitrary `ImageFormat.YUV_420_888` [image] (respecting `image.cropRect`) into a
     * tightly packed planar I420 direct [dstI420] ByteBuffer (`Y` followed by `U` followed by `V`).
     */
    fun imageToPackedI420(image: Image, width: Int, height: Int, dstI420: ByteBuffer) {
        dstI420.clear()
        val crop = image.cropRect
        val cropLeft = crop.left.coerceAtLeast(0) and 1.inv()
        val cropTop = crop.top.coerceAtLeast(0) and 1.inv()
        val copyW = minOf(width, crop.width().takeIf { it > 0 } ?: width)
        val copyH = minOf(height, crop.height().takeIf { it > 0 } ?: height)
        val planes = image.planes

        val yBuf = planes[0].buffer
        val uBuf = planes[1].buffer
        val vBuf = planes[2].buffer
        if (NativeEvmBridge.copyImagePlanesToI420(
                yBuf = yBuf, yRowStride = planes[0].rowStride, yPixelStride = planes[0].pixelStride, yLimit = yBuf.limit(),
                uBuf = uBuf, uRowStride = planes[1].rowStride, uPixelStride = planes[1].pixelStride, uLimit = uBuf.limit(),
                vBuf = vBuf, vRowStride = planes[2].rowStride, vPixelStride = planes[2].pixelStride, vLimit = vBuf.limit(),
                cropLeft = cropLeft, cropTop = cropTop,
                width = width, height = height,
                copyWidth = copyW, copyHeight = copyH,
                dstI420 = dstI420
            )
        ) {
            dstI420.position(0)
            dstI420.limit(i420ByteSize(width, height))
            return
        }

        copyPlaneCroppedToLinear(
            plane = planes[0],
            srcX = cropLeft,
            srcY = cropTop,
            planeWidth = width,
            planeHeight = height,
            copyWidth = copyW,
            copyHeight = copyH,
            dst = dstI420
        )

        val uvW = width / 2
        val uvH = height / 2
        val uvCopyW = copyW / 2
        val uvCopyH = copyH / 2

        copyPlaneCroppedToLinear(
            plane = planes[1],
            srcX = cropLeft / 2,
            srcY = cropTop / 2,
            planeWidth = uvW,
            planeHeight = uvH,
            copyWidth = uvCopyW,
            copyHeight = uvCopyH,
            dst = dstI420
        )

        copyPlaneCroppedToLinear(
            plane = planes[2],
            srcX = cropLeft / 2,
            srcY = cropTop / 2,
            planeWidth = uvW,
            planeHeight = uvH,
            copyWidth = uvCopyW,
            copyHeight = uvCopyH,
            dst = dstI420
        )

        dstI420.flip()
    }

    /**
     * Fallback decoder conversion when `MediaCodec.getOutputImage()` returns null.
     * Supports planar I420 and semi-planar NV12/NV21 with arbitrary stride and sliceHeight.
     */
    fun rawYuvBufferToPackedI420(
        srcBuffer: ByteBuffer,
        width: Int,
        height: Int,
        stride: Int,
        sliceHeight: Int,
        colorFormat: Int,
        dstI420: ByteBuffer
    ) {
        dstI420.clear()
        val src = srcBuffer.duplicate()
        val effStride = stride.coerceAtLeast(width)
        val effSliceH = sliceHeight.coerceAtLeast(height)
        val limit = src.limit()

        // Y plane
        val yRow = ByteArray(width)
        for (row in 0 until height) {
            val rowStart = row * effStride
            if (rowStart >= limit) {
                yRow.fill(0)
            } else {
                val avail = minOf(width, limit - rowStart)
                src.position(rowStart)
                src.get(yRow, 0, avail)
                if (avail < width) yRow.fill(0, avail, width)
            }
            dstI420.put(yRow, 0, width)
        }

        val uvW = width / 2
        val uvH = height / 2
        val isPlanar = colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar ||
            colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420PackedPlanar

        val uOffset = effStride * effSliceH
        if (isPlanar) {
            val uvStride = effStride / 2
            val uvSliceH = effSliceH / 2
            val vOffset = uOffset + uvStride * uvSliceH
            val rowBuf = ByteArray(uvW)
            for (planeBase in intArrayOf(uOffset, vOffset)) {
                for (row in 0 until uvH) {
                    val start = planeBase + row * uvStride
                    if (start >= limit) {
                        rowBuf.fill(128.toByte())
                    } else {
                        val avail = minOf(uvW, limit - start)
                        src.position(start)
                        src.get(rowBuf, 0, avail)
                        if (avail < uvW) rowBuf.fill(128.toByte(), avail, uvW)
                    }
                    dstI420.put(rowBuf, 0, uvW)
                }
            }
        } else {
            // Semi-planar NV12 (U, V interleaved): decode both planes in a single interleaved pass
            val uRow = ByteArray(uvW)
            val vPlaneBytes = ByteArray(uvW * uvH)
            val rowPairs = ByteArray(uvW * 2)
            for (row in 0 until uvH) {
                val start = uOffset + row * effStride
                if (start in 0 until limit) {
                    val avail = minOf(uvW * 2, limit - start)
                    src.position(start)
                    src.get(rowPairs, 0, avail)
                    if (avail < uvW * 2) rowPairs.fill(128.toByte(), avail, uvW * 2)
                } else {
                    rowPairs.fill(128.toByte())
                }
                val vBase = row * uvW
                for (col in 0 until uvW) {
                    uRow[col] = rowPairs[col * 2]
                    vPlaneBytes[vBase + col] = rowPairs[col * 2 + 1]
                }
                dstI420.put(uRow, 0, uvW)
            }
            dstI420.put(vPlaneBytes, 0, vPlaneBytes.size)
        }

        dstI420.flip()
    }

    /**
     * Writes a tightly packed planar I420 [srcI420] ByteBuffer into a hardware encoder's
     * writable `YUV_420_888` [dstImage], respecting device `rowStride` and `pixelStride` (1 or 2).
     */
    fun packedI420ToImage(srcI420: ByteBuffer, width: Int, height: Int, dstImage: Image) {
        val ySize = width * height
        val uvWidth = width / 2
        val uvHeight = height / 2
        val uvSize = uvWidth * uvHeight

        val planes = dstImage.planes
        val yBuf = planes[0].buffer
        val uBuf = planes[1].buffer
        val vBuf = planes[2].buffer
        if (NativeEvmBridge.copyI420ToImagePlanes(
                srcI420 = srcI420,
                width = width, height = height,
                yBuf = yBuf, yRowStride = planes[0].rowStride, yPixelStride = planes[0].pixelStride, yLimit = yBuf.limit(),
                uBuf = uBuf, uRowStride = planes[1].rowStride, uPixelStride = planes[1].pixelStride, uLimit = uBuf.limit(),
                vBuf = vBuf, vRowStride = planes[2].rowStride, vPixelStride = planes[2].pixelStride, vLimit = vBuf.limit()
            )
        ) {
            return
        }

        writeLinearToPlane(srcI420, 0, width, height, planes[0])
        writeLinearToPlane(srcI420, ySize, uvWidth, uvHeight, planes[1])
        writeLinearToPlane(srcI420, ySize + uvSize, uvWidth, uvHeight, planes[2])
    }

    /**
     * Writes packed I420 into a raw encoder input ByteBuffer respecting negotiated colorFormat,
     * stride, and sliceHeight when `MediaCodec.getInputImage()` returns null.
     */
    fun packedI420ToEncoderBuffer(
        srcI420: ByteBuffer,
        width: Int,
        height: Int,
        stride: Int,
        sliceHeight: Int,
        colorFormat: Int,
        dstBuffer: ByteBuffer
    ): Int {
        dstBuffer.clear()
        val effStride = stride.coerceAtLeast(width)
        val effSliceH = sliceHeight.coerceAtLeast(height)
        val limit = dstBuffer.capacity()

        val ySize = width * height
        val uvW = width / 2
        val uvH = height / 2
        val uvSize = uvW * uvH

        // Write Y plane using row slice/bulk put
        val srcDup = srcI420.duplicate()
        if (effStride == width && limit >= ySize) {
            srcDup.position(0)
            srcDup.limit(ySize)
            dstBuffer.position(0)
            dstBuffer.put(srcDup)
        } else {
            val yRow = ByteArray(width)
            for (row in 0 until height) {
                srcDup.position(row * width)
                srcDup.get(yRow, 0, width)
                val dstRow = row * effStride
                if (dstRow + width <= limit) {
                    dstBuffer.position(dstRow)
                    dstBuffer.put(yRow, 0, width)
                }
            }
        }

        val uDstBase = effStride * effSliceH
        val isPlanar = colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar ||
            colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420PackedPlanar

        val written: Int
        if (isPlanar) {
            val uvStride = effStride / 2
            val uvSliceH = effSliceH / 2
            val vDstBase = uDstBase + uvStride * uvSliceH
            for (row in 0 until uvH) {
                val srcU = ySize + row * uvW
                val srcV = ySize + uvSize + row * uvW
                val dstU = uDstBase + row * uvStride
                val dstV = vDstBase + row * uvStride
                for (col in 0 until uvW) {
                    if (dstU + col < limit) dstBuffer.put(dstU + col, srcI420.get(srcU + col))
                    if (dstV + col < limit) dstBuffer.put(dstV + col, srcI420.get(srcV + col))
                }
            }
            written = minOf(limit, vDstBase + uvH * uvStride)
        } else {
            // Semi-planar NV12 (interleaved U, V)
            for (row in 0 until uvH) {
                val srcU = ySize + row * uvW
                val srcV = ySize + uvSize + row * uvW
                val dstRow = uDstBase + row * effStride
                for (col in 0 until uvW) {
                    val idxU = dstRow + col * 2
                    val idxV = idxU + 1
                    if (idxU < limit) dstBuffer.put(idxU, srcI420.get(srcU + col))
                    if (idxV < limit) dstBuffer.put(idxV, srcI420.get(srcV + col))
                }
            }
            written = minOf(limit, uDstBase + uvH * effStride)
        }

        dstBuffer.position(0)
        dstBuffer.limit(written)
        return written
    }

    private fun copyPlaneCroppedToLinear(
        plane: Image.Plane,
        srcX: Int,
        srcY: Int,
        planeWidth: Int,
        planeHeight: Int,
        copyWidth: Int,
        copyHeight: Int,
        dst: ByteBuffer
    ) {
        val srcBuf = plane.buffer.duplicate()
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val limit = srcBuf.limit()

        if (srcX == 0 && srcY == 0 && pixelStride == 1 &&
            rowStride == planeWidth && copyWidth == planeWidth && copyHeight == planeHeight &&
            limit >= planeWidth * planeHeight
        ) {
            srcBuf.position(0)
            srcBuf.limit(planeWidth * planeHeight)
            dst.put(srcBuf)
            return
        }

        val rowScratch = ByteArray(planeWidth)
        for (row in 0 until planeHeight) {
            if (row >= copyHeight) {
                rowScratch.fill(0)
                dst.put(rowScratch, 0, planeWidth)
                continue
            }
            val rowStart = (srcY + row) * rowStride + srcX * pixelStride
            if (pixelStride == 1 && rowStart >= 0 && rowStart + copyWidth <= limit) {
                srcBuf.position(rowStart)
                srcBuf.get(rowScratch, 0, copyWidth)
            } else {
                for (col in 0 until copyWidth) {
                    val idx = rowStart + col * pixelStride
                    rowScratch[col] = if (idx in 0 until limit) srcBuf.get(idx) else 0
                }
            }
            if (copyWidth < planeWidth) {
                rowScratch.fill(0, copyWidth, planeWidth)
            }
            dst.put(rowScratch, 0, planeWidth)
        }
    }

    private fun writeLinearToPlane(
        src: ByteBuffer,
        srcOffset: Int,
        planeWidth: Int,
        planeHeight: Int,
        dstPlane: Image.Plane
    ) {
        val dstBuf = dstPlane.buffer
        val rowStride = dstPlane.rowStride
        val pixelStride = dstPlane.pixelStride
        val limit = dstBuf.limit()

        val rowScratch = if (pixelStride == 1) ByteArray(planeWidth) else null
        val srcDup = if (pixelStride == 1) src.duplicate() else src
        for (row in 0 until planeHeight) {
            val srcRowBase = srcOffset + row * planeWidth
            val dstRowBase = row * rowStride
            if (pixelStride == 1 && rowScratch != null && dstRowBase + planeWidth <= limit) {
                srcDup.position(srcRowBase)
                srcDup.get(rowScratch, 0, planeWidth)
                dstBuf.position(dstRowBase)
                dstBuf.put(rowScratch, 0, planeWidth)
            } else if (pixelStride == 1) {
                for (col in 0 until planeWidth) {
                    val dstIdx = dstRowBase + col
                    if (dstIdx < limit) dstBuf.put(dstIdx, src.get(srcRowBase + col))
                }
            } else {
                for (col in 0 until planeWidth) {
                    val dstIdx = dstRowBase + col * pixelStride
                    if (dstIdx < limit) dstBuf.put(dstIdx, src.get(srcRowBase + col))
                }
            }
        }
    }
}
