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
import android.util.Log
import java.io.IOException
import kotlin.math.roundToInt

internal class TfliteTextRecognizer(
    assets: AssetManager,
) : TfliteModel(assets, MODEL_ASSET) {

    private val dictionary: List<String> = loadDictionary(assets)
    private val timeSteps: Int
    private val numClasses: Int
    private val pixels = IntArray(INPUT_HEIGHT * INPUT_WIDTH)
    private val inputArray = FloatArray(INPUT_HEIGHT * INPUT_WIDTH * 3)
    private val inputBuf = DirectFloatBuffer(INPUT_HEIGHT * INPUT_WIDTH * 3)
    private val outputBuf: DirectFloatBuffer

    init {
        val outShape = interpreter.getOutputTensor(0).shape()
        timeSteps = outShape[1]
        numClasses = outShape[2]
        outputBuf = DirectFloatBuffer(timeSteps * numClasses)
    }

    fun recognize(cropBitmap: Bitmap): String {
        if (cropBitmap.width < 2 || cropBitmap.height < 2) return ""

        val drawWidth = (INPUT_HEIGHT * cropBitmap.width.toFloat() / cropBitmap.height)
            .roundToInt()
            .coerceIn(1, INPUT_WIDTH)
        val scaled = Bitmap.createScaledBitmap(cropBitmap, drawWidth, INPUT_HEIGHT, true)
        try {
            writeNormalizedInput(scaled, drawWidth)
        } finally {
            if (scaled !== cropBitmap) scaled.recycle()
        }

        outputBuf.clearForOutput()
        interpreter.run(inputBuf.byteBuffer, outputBuf.byteBuffer)
        return decodeCtc()
    }

    private fun writeNormalizedInput(scaled: Bitmap, drawWidth: Int) {
        // PP-OCRv6 rec expects NHWC BGR in [-1, 1], right-padded with -1.
        scaled.getPixels(pixels, 0, drawWidth, 0, 0, drawWidth, INPUT_HEIGHT)
        var outIdx = 0
        for (y in 0 until INPUT_HEIGHT) {
            val rowStart = y * drawWidth
            for (x in 0 until INPUT_WIDTH) {
                if (x < drawWidth) {
                    val pixel = pixels[rowStart + x]
                    inputArray[outIdx++] = (pixel and 0xFF) * INV_127_5 - 1f
                    inputArray[outIdx++] = ((pixel shr 8) and 0xFF) * INV_127_5 - 1f
                    inputArray[outIdx++] = ((pixel shr 16) and 0xFF) * INV_127_5 - 1f
                } else {
                    inputArray[outIdx++] = -1f
                    inputArray[outIdx++] = -1f
                    inputArray[outIdx++] = -1f
                }
            }
        }
        inputBuf.writeAll(inputArray)
    }

    private fun decodeCtc(): String {
        val result = StringBuilder()
        var prevIndex = BLANK_TOKEN

        for (t in 0 until timeSteps) {
            val bestIndex = argMax(offset = t * numClasses)
            if (bestIndex != BLANK_TOKEN && bestIndex != prevIndex) {
                // PP-OCRv6 classes: 0 = CTC blank, 1..dict.size = dictionary, dict.size + 1 = space.
                val dictIndex = bestIndex - 1
                when {
                    dictIndex in dictionary.indices -> result.append(dictionary[dictIndex])
                    dictIndex == dictionary.size -> result.append(' ')
                }
            }
            prevIndex = bestIndex
        }
        return result.toString().trim()
    }

    private fun argMax(offset: Int): Int {
        var bestIndex = 0
        var bestScore = Float.NEGATIVE_INFINITY
        for (c in 0 until numClasses) {
            val score = outputBuf.get(offset + c)
            if (score > bestScore) {
                bestScore = score
                bestIndex = c
            }
        }
        return bestIndex
    }

    private fun loadDictionary(assets: AssetManager): List<String> =
        try {
            assets.open(DICT_ASSET).bufferedReader(Charsets.UTF_8).use { it.readLines() }
        } catch (e: IOException) {
            Log.w(TAG, "Failed to read dictionary asset: $DICT_ASSET", e)
            emptyList()
        }

    companion object {
        private const val MODEL_ASSET = "models/ppocr_rec.tflite"

        private const val TAG = "TfliteTextRecognizer"
        private const val DICT_ASSET = "models/ppocrv6_dict.txt"
        private const val BLANK_TOKEN = 0
        private const val INPUT_HEIGHT = 48
        private const val INPUT_WIDTH = 320
        private const val INV_127_5 = 1f / 127.5f
    }
}
