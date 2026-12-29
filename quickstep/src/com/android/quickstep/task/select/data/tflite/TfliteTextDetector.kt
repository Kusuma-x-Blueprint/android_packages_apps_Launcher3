/*
 * Copyright (C) 2026 Pelita
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.quickstep.task.select.data.tflite

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal class TfliteTextDetector(
    assets: AssetManager,
) : TfliteModel(assets, MODEL_ASSET) {

    private val pixels = IntArray(PLANE_SIZE)
    private val inputArray = FloatArray(PLANE_SIZE * 3)
    private val inputBuf = DirectFloatBuffer(PLANE_SIZE * 3)
    private val outputBuf = DirectFloatBuffer(PLANE_SIZE)
    private val probMap = FloatArray(PLANE_SIZE)
    private val visited = BooleanArray(PLANE_SIZE)
    private val bfsQueue = IntArray(PLANE_SIZE)

    fun detect(bitmap: Bitmap): List<Rect> {
        if (bitmap.width <= 0 || bitmap.height <= 0) return emptyList()

        val scaled = Bitmap.createScaledBitmap(bitmap, INPUT_SIZE, INPUT_SIZE, true)
        try {
            writeNormalizedInput(scaled)
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }

        outputBuf.clearForOutput()
        interpreter.run(inputBuf.byteBuffer, outputBuf.byteBuffer)
        outputBuf.readAll(probMap)

        return extractBoxes(bitmap.width, bitmap.height)
    }

    private fun writeNormalizedInput(scaled: Bitmap) {
        // PP-OCR det expects NCHW planar RGB with ImageNet normalization.
        scaled.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        writeChannel(offset = 0, shift = 16, mean = MEAN_R, invStd = INV_STD_R)
        writeChannel(offset = PLANE_SIZE, shift = 8, mean = MEAN_G, invStd = INV_STD_G)
        writeChannel(offset = PLANE_SIZE * 2, shift = 0, mean = MEAN_B, invStd = INV_STD_B)
        inputBuf.writeAll(inputArray)
    }

    private fun writeChannel(offset: Int, shift: Int, mean: Float, invStd: Float) {
        for (i in pixels.indices) {
            val value = ((pixels[i] shr shift) and 0xFF) * INV_255
            inputArray[offset + i] = (value - mean) * invStd
        }
    }

    private fun extractBoxes(srcWidth: Int, srcHeight: Int): List<Rect> {
        visited.fill(false)
        val scaleX = srcWidth.toFloat() / INPUT_SIZE
        val scaleY = srcHeight.toFloat() / INPUT_SIZE
        val boxes = ArrayList<Rect>()

        for (y in 0 until INPUT_SIZE) {
            for (x in 0 until INPUT_SIZE) {
                val start = y * INPUT_SIZE + x
                if (visited[start] || probMap[start] < PIXEL_THRESHOLD) continue
                traceComponent(start, scaleX, scaleY, srcWidth, srcHeight)?.let(boxes::add)
            }
        }

        sortReadingOrder(boxes)
        return boxes
    }

    private fun traceComponent(
        startIdx: Int,
        scaleX: Float,
        scaleY: Float,
        srcWidth: Int,
        srcHeight: Int,
    ): Rect? {
        var head = 0
        var tail = 0
        bfsQueue[tail++] = startIdx
        visited[startIdx] = true

        var minX = startIdx % INPUT_SIZE
        var maxX = minX
        var minY = startIdx / INPUT_SIZE
        var maxY = minY
        var scoreSum = 0f

        while (head < tail) {
            val idx = bfsQueue[head++]
            val x = idx % INPUT_SIZE
            val y = idx / INPUT_SIZE
            scoreSum += probMap[idx]

            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y

            if (x + 1 < INPUT_SIZE) tail = visitIfText(idx + 1, tail)
            if (x - 1 >= 0) tail = visitIfText(idx - 1, tail)
            if (y + 1 < INPUT_SIZE) tail = visitIfText(idx + INPUT_SIZE, tail)
            if (y - 1 >= 0) tail = visitIfText(idx - INPUT_SIZE, tail)
        }

        val area = tail
        val boxW = maxX - minX + 1
        val boxH = maxY - minY + 1
        if (area < MIN_COMPONENT_AREA || boxW < MIN_BOX_SIDE || boxH < MIN_BOX_SIDE) return null
        if (scoreSum / area < BOX_THRESHOLD) return null

        // DBNet predicts shrunk text kernels; unclip back to full text bounds.
        val pad = (min(boxW, boxH) * UNCLIP_RATIO).coerceIn(MIN_UNCLIP_PX, MAX_UNCLIP_PX)
        val left = max(0, ((minX - pad) * scaleX).roundToInt())
        val top = max(0, ((minY - pad) * scaleY).roundToInt())
        val right = min(srcWidth, ((maxX + 1 + pad) * scaleX).roundToInt())
        val bottom = min(srcHeight, ((maxY + 1 + pad) * scaleY).roundToInt())
        return if (right - left >= MIN_SRC_BOX_PX && bottom - top >= MIN_SRC_BOX_PX) {
            Rect(left, top, right, bottom)
        } else {
            null
        }
    }

    private fun visitIfText(idx: Int, tail: Int): Int {
        if (visited[idx] || probMap[idx] < PIXEL_THRESHOLD) return tail
        visited[idx] = true
        bfsQueue[tail] = idx
        return tail + 1
    }

    private fun sortReadingOrder(boxes: MutableList<Rect>) {
        if (boxes.size <= 1) return
        boxes.sortBy { it.centerY() }
        var lineStart = 0
        for (i in 1..boxes.size) {
            val sameLine = i < boxes.size &&
                abs(boxes[i].centerY() - boxes[lineStart].centerY()) <=
                min(boxes[i].height(), boxes[lineStart].height()) * 0.5f
            if (!sameLine) {
                if (i - lineStart > 1) boxes.subList(lineStart, i).sortBy { it.left }
                lineStart = i
            }
        }
    }

    companion object {
        private const val MODEL_ASSET = "models/ppocr_det_fp16.tflite"

        private const val INPUT_SIZE = 640
        private const val PLANE_SIZE = INPUT_SIZE * INPUT_SIZE
        private const val PIXEL_THRESHOLD = 0.30f
        private const val BOX_THRESHOLD = 0.50f
        private const val MIN_COMPONENT_AREA = 6
        private const val MIN_BOX_SIDE = 3
        private const val MIN_SRC_BOX_PX = 8
        private const val UNCLIP_RATIO = 0.35f
        private const val MIN_UNCLIP_PX = 2f
        private const val MAX_UNCLIP_PX = 24f

        private const val INV_255 = 1f / 255f
        private const val MEAN_R = 0.485f
        private const val MEAN_G = 0.456f
        private const val MEAN_B = 0.406f
        private const val INV_STD_R = 1f / 0.229f
        private const val INV_STD_G = 1f / 0.224f
        private const val INV_STD_B = 1f / 0.225f
    }
}
