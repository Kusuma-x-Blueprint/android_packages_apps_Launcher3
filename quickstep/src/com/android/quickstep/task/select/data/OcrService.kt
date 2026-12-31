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

package com.android.quickstep.task.select.data

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.IBinder
import android.os.SharedMemory
import android.util.Log
import com.android.quickstep.task.select.data.tflite.TfliteTextDetector
import com.android.quickstep.task.select.data.tflite.TfliteTextRecognizer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

class OcrService : Service() {

    private val lock = Any()
    private val imageDetector = ImageRegionDetector()
    private val cancelledUpTo = AtomicInteger(0)
    @Volatile private var destroyed = false
    private var detector: TfliteTextDetector? = null
    private var recognizer: TfliteTextRecognizer? = null

    private val binder = object : IOcrService.Stub() {
        override fun analyze(
            imageMemory: SharedMemory?,
            width: Int,
            height: Int,
            requestId: Int,
        ): OcrResult? {
            if (isCancelled(requestId)) {
                imageMemory?.close()
                return null
            }
            return withMappedBitmap(imageMemory, width, height) { bitmap ->
                analyzeBitmap(bitmap, requestId)
            }
        }

        override fun cancel(requestId: Int) {
            cancelledUpTo.accumulateAndGet(requestId, ::max)
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        synchronized(lock) {
            destroyed = true
            detector?.close()
            detector = null
            recognizer?.close()
            recognizer = null
        }
        super.onDestroy()
    }

    private fun analyzeBitmap(bitmap: Bitmap, requestId: Int): OcrResult? {
        val textBoxes = withDetector { it.detect(bitmap) } ?: return null
        if (isCancelled(requestId)) return null

        val images = runCatching { imageDetector.detect(bitmap, textBoxes) }
            .onFailure { Log.w(TAG, "Image detection failed", it) }
            .getOrDefault(emptyList())
        if (isCancelled(requestId)) return null

        // Suppress text boxes embedded inside detected illustrations/photos before recognition.
        val filteredTextBoxes = if (images.isEmpty()) {
            textBoxes
        } else {
            textBoxes.filterNot { isInsideAnyImage(it, images) }
        }

        val words = if (filteredTextBoxes.isEmpty()) {
            emptyList()
        } else {
            recognizeAllLines(bitmap, filteredTextBoxes, requestId) ?: return null
        }
        if (isCancelled(requestId)) return null

        return OcrResult().apply {
            this.words = words
            this.images = images
        }
    }

    private fun isInsideAnyImage(textBox: Rect, images: List<DetectedImage>): Boolean {
        val textArea = textBox.width().toFloat() * textBox.height().toFloat()
        if (textArea <= 0f) return false
        for (image in images) {
            val bounds = image.bounds ?: continue
            val w = min(textBox.right, bounds.right) - max(textBox.left, bounds.left)
            val h = min(textBox.bottom, bounds.bottom) - max(textBox.top, bounds.top)
            if (w > 0 && h > 0 && (w.toFloat() * h.toFloat()) / textArea >= IMAGE_TEXT_SUPPRESS_RATIO) {
                return true
            }
        }
        return false
    }

    private fun recognizeAllLines(
        bitmap: Bitmap,
        textBoxes: List<Rect>,
        requestId: Int,
    ): List<RecognizedWord>? = withRecognizer { rec ->
        val allWords = ArrayList<RecognizedWord>(textBoxes.size * 3)
        for (lineId in textBoxes.indices) {
            if (isCancelled(requestId)) return@withRecognizer null
            val clamped = clampRect(textBoxes[lineId], bitmap.width, bitmap.height) ?: continue
            val crop = Bitmap.createBitmap(
                bitmap,
                clamped.left,
                clamped.top,
                clamped.width(),
                clamped.height(),
            )
            try {
                allWords.addAll(rec.recognizeWords(crop, clamped, lineId))
            } finally {
                if (crop !== bitmap) crop.recycle()
            }
        }
        allWords
    }

    private fun isCancelled(requestId: Int): Boolean =
        destroyed || requestId <= cancelledUpTo.get()

    private fun <T> withDetector(block: (TfliteTextDetector) -> T): T? = synchronized(lock) {
        if (destroyed) return null
        val det = detector ?: runCatching { TfliteTextDetector(assets) }
            .onFailure { Log.w(TAG, "Failed to load text detector model", it) }
            .getOrNull()
            ?.also { detector = it }
            ?: return null
        block(det)
    }

    private fun <T> withRecognizer(block: (TfliteTextRecognizer) -> T?): T? = synchronized(lock) {
        if (destroyed) return null
        val rec = recognizer ?: runCatching { TfliteTextRecognizer(assets) }
            .onFailure { Log.w(TAG, "Failed to load text recognizer model", it) }
            .getOrNull()
            ?.also { recognizer = it }
            ?: return null
        block(rec)
    }

    private fun <T> withMappedBitmap(
        memory: SharedMemory?,
        width: Int,
        height: Int,
        block: (Bitmap) -> T?,
    ): T? {
        if (memory == null) return null
        if (width <= 0 || height <= 0) {
            memory.close()
            return null
        }
        val mapped = try {
            memory.mapReadOnly()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to map SharedMemory", e)
            memory.close()
            return null
        }
        val bitmap = try {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
                copyPixelsFromBuffer(mapped)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to copy snapshot pixels", e)
            return null
        } finally {
            SharedMemory.unmap(mapped)
            // Binder dups the ashmem FD per call; close this copy to avoid FD leaks.
            memory.close()
        }
        return try {
            block(bitmap)
        } catch (e: Exception) {
            Log.w(TAG, "OCR inference failed", e)
            null
        } finally {
            bitmap.recycle()
        }
    }

    private fun clampRect(rect: Rect, width: Int, height: Int): Rect? {
        val left = rect.left.coerceIn(0, width - 1)
        val top = rect.top.coerceIn(0, height - 1)
        val right = rect.right.coerceIn(left + 1, width)
        val bottom = rect.bottom.coerceIn(top + 1, height)
        return if (right - left >= 2 && bottom - top >= 2) Rect(left, top, right, bottom) else null
    }

    companion object {
        private const val TAG = "OcrService"
        private const val IMAGE_TEXT_SUPPRESS_RATIO = 0.50f
    }
}
