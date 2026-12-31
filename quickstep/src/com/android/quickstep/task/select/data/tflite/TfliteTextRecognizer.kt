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
import android.util.Log
import com.android.quickstep.task.select.data.RecognizedWord
import java.io.IOException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal class TfliteTextRecognizer(
    assets: AssetManager,
) : TfliteModel(assets, MODEL_ASSET) {

    private val dictionary: List<String> = loadDictionary(assets)
    private val timeSteps: Int
    private val numClasses: Int
    private val stepPx: Float
    private val pixels = IntArray(INPUT_HEIGHT * INPUT_WIDTH)
    private val inputArray = FloatArray(INPUT_HEIGHT * INPUT_WIDTH * 3)
    private val inputBuf = DirectFloatBuffer(INPUT_HEIGHT * INPUT_WIDTH * 3)
    private val outputBuf: DirectFloatBuffer
    private val bestIndices: IntArray
    private val bestScores: FloatArray

    init {
        val outShape = interpreter.getOutputTensor(0).shape()
        timeSteps = outShape[1]
        numClasses = outShape[2]
        stepPx = INPUT_WIDTH.toFloat() / timeSteps
        outputBuf = DirectFloatBuffer(timeSteps * numClasses)
        bestIndices = IntArray(timeSteps)
        bestScores = FloatArray(timeSteps)
    }

    fun recognizeWords(cropBitmap: Bitmap, cropBounds: Rect, lineId: Int): List<RecognizedWord> {
        val width = cropBitmap.width
        val height = cropBitmap.height
        if (width < 2 || height < 2) return emptyList()

        val aspect = width.toFloat() / height
        val tokens = if (aspect <= MAX_CHUNK_ASPECT) {
            recognizeChunk(cropBitmap, cropBounds.left, cropBounds.right)
        } else {
            recognizeWideLine(cropBitmap, cropBounds)
        }
        return tokensToWords(tokens, cropBounds, lineId)
    }

    private fun recognizeWideLine(cropBitmap: Bitmap, cropBounds: Rect): List<CtcToken> {
        val width = cropBitmap.width
        val height = cropBitmap.height
        val chunkWidth = max((height * MAX_CHUNK_ASPECT).roundToInt(), MIN_CHUNK_WIDTH)
        val overlap = max((chunkWidth * CHUNK_OVERLAP_RATIO).roundToInt(), (height * 1.5f).roundToInt())
        val stride = max(1, chunkWidth - overlap)

        val chunkRanges = ArrayList<IntArray>()
        var x = 0
        while (x < width) {
            val end = min(width, x + chunkWidth)
            if (end - x < overlap && chunkRanges.isNotEmpty()) {
                chunkRanges.add(intArrayOf(max(0, width - chunkWidth), width))
                break
            }
            chunkRanges.add(intArrayOf(x, end))
            if (end == width) break
            x += stride
        }

        val chunkTokens = ArrayList<List<CtcToken>>(chunkRanges.size)
        for (range in chunkRanges) {
            val relLeft = range[0]
            val relRight = range[1]
            val subBitmap = Bitmap.createBitmap(cropBitmap, relLeft, 0, relRight - relLeft, height)
            try {
                chunkTokens.add(
                    recognizeChunk(subBitmap, cropBounds.left + relLeft, cropBounds.left + relRight)
                )
            } finally {
                if (subBitmap !== cropBitmap) subBitmap.recycle()
            }
        }
        return stitchChunks(chunkTokens, chunkRanges, cropBounds.left, height)
    }

    private fun recognizeChunk(chunkBitmap: Bitmap, chunkLeft: Int, chunkRight: Int): List<CtcToken> {
        if (chunkBitmap.width < 2 || chunkBitmap.height < 2) return emptyList()

        val drawWidth = (INPUT_HEIGHT * chunkBitmap.width.toFloat() / chunkBitmap.height)
            .roundToInt()
            .coerceIn(1, INPUT_WIDTH)
        val scaled = Bitmap.createScaledBitmap(chunkBitmap, drawWidth, INPUT_HEIGHT, true)
        try {
            writeNormalizedInput(scaled, drawWidth)
        } finally {
            if (scaled !== chunkBitmap) scaled.recycle()
        }

        outputBuf.clearForOutput()
        interpreter.run(inputBuf.byteBuffer, outputBuf.byteBuffer)
        return decodeCtcTokens(drawWidth, chunkLeft, chunkRight)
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

    private fun decodeCtcTokens(
        drawWidth: Int,
        chunkLeft: Int,
        chunkRight: Int,
    ): List<CtcToken> {
        for (t in 0 until timeSteps) {
            findBestClass(t)
        }

        val tokens = ArrayList<CtcToken>()
        val chunkSpan = (chunkRight - chunkLeft).toFloat()
        val drawWidthF = drawWidth.toFloat()
        var prevIndex = BLANK_TOKEN
        var t = 0
        while (t < timeSteps) {
            val bestIndex = bestIndices[t]
            if (bestIndex != BLANK_TOKEN && bestIndex != prevIndex) {
                val startT = t
                var endT = t
                var peakScore = bestScores[t]
                while (endT + 1 < timeSteps && bestIndices[endT + 1] == bestIndex) {
                    endT++
                    if (bestScores[endT] > peakScore) peakScore = bestScores[endT]
                }
                // PP-OCRv6 classes: 0 = CTC blank, 1..dict.size = dictionary, dict.size + 1 = space.
                val dictIndex = bestIndex - 1
                val tokenText = when {
                    dictIndex in dictionary.indices -> dictionary[dictIndex]
                    dictIndex == dictionary.size -> " "
                    else -> null
                }
                if (tokenText != null) {
                    val px0 = ((startT - LEFT_SHIFT_STEPS) * stepPx).coerceIn(0f, drawWidthF)
                    val px1 = ((endT + 1f + RIGHT_PAD_STEPS) * stepPx).coerceIn(px0, drawWidthF)
                    val x0 = chunkLeft + (px0 / drawWidthF) * chunkSpan
                    val x1 = chunkLeft + (px1 / drawWidthF) * chunkSpan
                    tokens.add(CtcToken(tokenText, x0, x1, peakScore))
                }
                t = endT
            }
            prevIndex = bestIndex
            t++
        }
        return tokens
    }

    private fun findBestClass(timeStep: Int) {
        val offset = timeStep * numClasses
        var bestIndex = 0
        var bestScore = Float.NEGATIVE_INFINITY
        for (c in 0 until numClasses) {
            val score = outputBuf.get(offset + c)
            if (score > bestScore) {
                bestScore = score
                bestIndex = c
            }
        }
        bestIndices[timeStep] = bestIndex
        bestScores[timeStep] = bestScore
    }

    private fun stitchChunks(
        chunkTokens: List<List<CtcToken>>,
        chunkRanges: List<IntArray>,
        baseLeft: Int,
        lineHeight: Int,
    ): List<CtcToken> {
        if (chunkTokens.isEmpty()) return emptyList()
        var merged = chunkTokens[0].toMutableList()

        for (k in 1 until chunkTokens.size) {
            val next = chunkTokens[k]
            if (next.isEmpty()) continue
            if (merged.isEmpty()) {
                merged = next.toMutableList()
                continue
            }

            val ovStart = (baseLeft + chunkRanges[k][0]).toFloat()
            val ovEnd = (baseLeft + chunkRanges[k - 1][1]).toFloat()
            val midX = 0.5f * (ovStart + ovEnd)
            val margin = lineHeight * 1.5f
            val maxXDiff = max(lineHeight * 1.5f, (ovEnd - ovStart) * 0.45f)

            val aCandidates = ArrayList<Int>()
            for (i in merged.indices) {
                if (merged[i].x1 >= ovStart - margin) aCandidates.add(i)
            }
            val bCandidates = ArrayList<Int>()
            for (j in next.indices) {
                if (next[j].x0 <= ovEnd + margin) bCandidates.add(j)
            }

            var bestScore = Float.NEGATIVE_INFINITY
            var bestA = -1
            var bestB = -1
            var bestRun = 0
            val ovSpan = max(1f, ovEnd - ovStart)

            for (ai in aCandidates) {
                for (bj in bCandidates) {
                    var run = 0
                    while (ai + run < merged.size &&
                        bj + run < next.size &&
                        merged[ai + run].text == next[bj + run].text
                    ) {
                        val axC = merged[ai + run].centerX()
                        val bxC = next[bj + run].centerX()
                        if (abs(axC - bxC) > maxXDiff) break
                        run++
                    }
                    if (run >= 2) {
                        val midTokX = merged[ai + run / 2].centerX()
                        val distPenalty = abs(midTokX - midX) / ovSpan
                        val score = run - 0.1f * distPenalty
                        if (score > bestScore) {
                            bestScore = score
                            bestA = ai
                            bestB = bj
                            bestRun = run
                        }
                    }
                }
            }

            val combined = ArrayList<CtcToken>(merged.size + next.size)
            if (bestRun >= 2) {
                var splitOff = bestRun / 2
                for (off in 0 until bestRun) {
                    if (merged[bestA + off].text == " ") {
                        splitOff = off
                        break
                    }
                }
                for (i in 0 until bestA + splitOff) combined.add(merged[i])
                for (j in bestB + splitOff until next.size) combined.add(next[j])
            } else {
                for (tok in merged) if (tok.centerX() < midX) combined.add(tok)
                for (tok in next) if (tok.centerX() >= midX) combined.add(tok)
            }
            merged = combined
        }
        return merged
    }

    private fun tokensToWords(
        tokens: List<CtcToken>,
        lineBounds: Rect,
        lineId: Int,
    ): List<RecognizedWord> {
        val candidates = ArrayList<WordCandidate>()
        val builder = StringBuilder()
        var wordLeft = Float.POSITIVE_INFINITY
        var wordRight = Float.NEGATIVE_INFINITY
        var scoreSum = 0f
        var tokenCount = 0

        fun flush() {
            if (builder.isEmpty()) return
            val left = wordLeft.roundToInt().coerceIn(lineBounds.left, lineBounds.right - MIN_WORD_PX)
            val right = wordRight.roundToInt().coerceIn(left + MIN_WORD_PX, lineBounds.right)
            candidates.add(
                WordCandidate(
                    text = builder.toString(),
                    bounds = Rect(left, lineBounds.top, right, lineBounds.bottom),
                    confidence = scoreSum / tokenCount,
                )
            )
            builder.setLength(0)
            wordLeft = Float.POSITIVE_INFINITY
            wordRight = Float.NEGATIVE_INFINITY
            scoreSum = 0f
            tokenCount = 0
        }

        for (token in tokens) {
            if (token.text == " ") {
                flush()
            } else {
                builder.append(token.text)
                if (token.x0 < wordLeft) wordLeft = token.x0
                if (token.x1 > wordRight) wordRight = token.x1
                scoreSum += token.score
                tokenCount++
            }
        }
        flush()

        // Require stricter confidence on isolated 1-char lines to reject icons guessed as glyphs.
        val isIsolatedSingleChar = candidates.size == 1 && candidates[0].text.length == 1
        val minConfidence = if (isIsolatedSingleChar) {
            MIN_SINGLE_CHAR_CONFIDENCE
        } else {
            MIN_WORD_CONFIDENCE
        }

        val words = ArrayList<RecognizedWord>(candidates.size)
        for (candidate in candidates) {
            if (candidate.confidence < minConfidence) continue
            words.add(
                RecognizedWord().apply {
                    this.text = candidate.text
                    this.bounds = candidate.bounds
                    this.lineId = lineId
                }
            )
        }

        if (words.isEmpty()) return words
        if (words.size == 1 && candidates.size == 1) {
            words[0].bounds = Rect(lineBounds)
            return words
        }

        for (i in 0 until words.size - 1) {
            val leftRect = words[i].bounds
            val rightRect = words[i + 1].bounds
            if (leftRect.right > rightRect.left - ADJACENT_GAP_PX) {
                val mid = (leftRect.right + rightRect.left) / 2
                leftRect.right = max(leftRect.left + MIN_WORD_PX, mid - 1)
                rightRect.left = min(rightRect.right - MIN_WORD_PX, mid + 1)
            }
        }
        return words
    }

    private fun loadDictionary(assets: AssetManager): List<String> =
        try {
            assets.open(DICT_ASSET).bufferedReader(Charsets.UTF_8).use { it.readLines() }
        } catch (e: IOException) {
            Log.w(TAG, "Failed to read dictionary asset: $DICT_ASSET", e)
            emptyList()
        }

    private data class CtcToken(
        val text: String,
        val x0: Float,
        val x1: Float,
        val score: Float,
    ) {
        fun centerX(): Float = 0.5f * (x0 + x1)
    }

    private data class WordCandidate(
        val text: String,
        val bounds: Rect,
        val confidence: Float,
    )

    companion object {
        private const val MODEL_ASSET = "models/ppocr_rec.tflite"

        private const val TAG = "TfliteTextRecognizer"
        private const val DICT_ASSET = "models/ppocrv6_dict.txt"
        private const val BLANK_TOKEN = 0
        private const val INPUT_HEIGHT = 48
        private const val INPUT_WIDTH = 320
        private const val INV_127_5 = 1f / 127.5f

        private const val MAX_CHUNK_ASPECT = 12f
        private const val CHUNK_OVERLAP_RATIO = 0.25f
        private const val MIN_CHUNK_WIDTH = 16
        // PP-OCRv6 CTC spikes fire near the right half of each glyph (~0.9 steps past left edge).
        private const val LEFT_SHIFT_STEPS = 0.90f
        private const val RIGHT_PAD_STEPS = 0.15f
        private const val MIN_WORD_CONFIDENCE = 0.55f
        private const val MIN_SINGLE_CHAR_CONFIDENCE = 0.88f
        private const val MIN_WORD_PX = 2
        private const val ADJACENT_GAP_PX = 2
    }
}
