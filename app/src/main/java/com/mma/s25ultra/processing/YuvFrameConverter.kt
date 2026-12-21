package com.mma.s25ultra.processing

import android.media.Image
import java.nio.ByteBuffer

/**
 * Stride-safe, pixelStride-safe YUV_420_888 <-> packed planar I420 converter.
 *
 * Handles Qualcomm hardware MediaCodec NV12/NV21 semi-planar strides (pixelStride == 2,
 * 64/128-byte aligned rowStride) as well as planar I420 software codecs (pixelStride == 1)
 * with zero per-frame heap allocations.
 */
object YuvFrameConverter {

    fun i420ByteSize(width: Int, height: Int): Int {
        return width * height + 2 * (width / 2) * (height / 2)
    }

    /**
     * Copies an arbitrary `ImageFormat.YUV_420_888` [image] into a tightly packed planar I420
     * direct [dstI420] ByteBuffer (`Y` followed by `U` followed by `V`).
     */
    fun imageToPackedI420(image: Image, width: Int, height: Int, dstI420: ByteBuffer) {
        dstI420.clear()
        val planes = image.planes

        // 1. Copy Y plane (width x height)
        copyPlaneToLinear(
            plane = planes[0],
            planeWidth = width,
            planeHeight = height,
            dst = dstI420
        )

        // 2. Copy U (Cb) plane (width/2 x height/2)
        copyPlaneToLinear(
            plane = planes[1],
            planeWidth = width / 2,
            planeHeight = height / 2,
            dst = dstI420
        )

        // 3. Copy V (Cr) plane (width/2 x height/2)
        copyPlaneToLinear(
            plane = planes[2],
            planeWidth = width / 2,
            planeHeight = height / 2,
            dst = dstI420
        )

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

        writeLinearToPlane(
            src = srcI420,
            srcOffset = 0,
            planeWidth = width,
            planeHeight = height,
            dstPlane = planes[0]
        )

        writeLinearToPlane(
            src = srcI420,
            srcOffset = ySize,
            planeWidth = uvWidth,
            planeHeight = uvHeight,
            dstPlane = planes[1]
        )

        writeLinearToPlane(
            src = srcI420,
            srcOffset = ySize + uvSize,
            planeWidth = uvWidth,
            planeHeight = uvHeight,
            dstPlane = planes[2]
        )
    }

    /**
     * Packs planar I420 into NV12 (`Y` followed by interleaved `U,V`) for fallback encoder input buffers
     * on devices where `getInputImage()` returns null.
     */
    fun packedI420ToNv12Buffer(
        srcI420: ByteBuffer,
        width: Int,
        height: Int,
        dstBuffer: ByteBuffer
    ): Int {
        dstBuffer.clear()
        val ySize = width * height
        val uvSize = (width / 2) * (height / 2)

        for (i in 0 until ySize) {
            dstBuffer.put(srcI420.get(i))
        }
        val uBase = ySize
        val vBase = ySize + uvSize
        for (i in 0 until uvSize) {
            dstBuffer.put(srcI420.get(uBase + i))
            dstBuffer.put(srcI420.get(vBase + i))
        }
        val written = dstBuffer.position()
        dstBuffer.flip()
        return written
    }

    private fun copyPlaneToLinear(
        plane: Image.Plane,
        planeWidth: Int,
        planeHeight: Int,
        dst: ByteBuffer
    ) {
        val srcBuf = plane.buffer.duplicate()
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride

        if (pixelStride == 1 && rowStride == planeWidth) {
            srcBuf.position(0)
            srcBuf.limit(planeWidth * planeHeight)
            dst.put(srcBuf)
            return
        }

        val rowScratch = ByteArray(planeWidth)
        for (row in 0 until planeHeight) {
            val rowStart = row * rowStride
            if (pixelStride == 1) {
                srcBuf.position(rowStart)
                srcBuf.get(rowScratch, 0, planeWidth)
                dst.put(rowScratch, 0, planeWidth)
            } else {
                for (col in 0 until planeWidth) {
                    rowScratch[col] = srcBuf.get(rowStart + col * pixelStride)
                }
                dst.put(rowScratch, 0, planeWidth)
            }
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

        for (row in 0 until planeHeight) {
            val srcRowBase = srcOffset + row * planeWidth
            val dstRowBase = row * rowStride
            if (pixelStride == 1) {
                for (col in 0 until planeWidth) {
                    dstBuf.put(dstRowBase + col, src.get(srcRowBase + col))
                }
            } else {
                for (col in 0 until planeWidth) {
                    val dstIdx = dstRowBase + col * pixelStride
                    if (dstIdx < dstBuf.limit()) {
                        dstBuf.put(dstIdx, src.get(srcRowBase + col))
                    }
                }
            }
        }
    }
}
