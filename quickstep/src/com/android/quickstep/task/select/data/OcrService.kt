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
import java.nio.ByteBuffer

class OcrService : Service() {

    private val lock = Any()
    private val imageDetector = ImageRegionDetector()
    private var destroyed = false
    private var detector: TfliteTextDetector? = null
    private var recognizer: TfliteTextRecognizer? = null

    private val binder = object : IOcrService.Stub() {
        override fun detectText(imageMemory: SharedMemory?, width: Int, height: Int): List<Rect>? =
            withMappedBitmap(imageMemory, width, height, fallback = null) { bitmap ->
                withDetector { it.detect(bitmap) }
            }

        override fun detectImages(
            imageMemory: SharedMemory?,
            width: Int,
            height: Int,
            textBoxes: List<Rect>?,
        ): List<Rect> =
            withMappedBitmap(imageMemory, width, height, fallback = emptyList()) { bitmap ->
                imageDetector.detect(bitmap, textBoxes.orEmpty())
            }

        override fun recognizeRegion(
            imageMemory: SharedMemory?,
            width: Int,
            height: Int,
            cropRect: Rect?,
        ): List<RecognizedWord> =
            withMappedMemory(imageMemory, width, height, fallback = emptyList()) { buffer ->
                val clamped = cropRect?.let { clampRect(it, width, height) }
                    ?: return@withMappedMemory emptyList()
                val crop = readCropBitmap(buffer, width, clamped)
                try {
                    withRecognizer { it.recognizeWords(crop, clamped) } ?: emptyList()
                } finally {
                    crop.recycle()
                }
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

    private fun <T> withDetector(block: (TfliteTextDetector) -> T): T? = synchronized(lock) {
        if (destroyed) return null
        val det = detector ?: runCatching { TfliteTextDetector(assets) }
            .onFailure { Log.w(TAG, "Failed to load text detector model", it) }
            .getOrNull()
            ?.also { detector = it }
            ?: return null
        block(det)
    }

    private fun <T> withRecognizer(block: (TfliteTextRecognizer) -> T): T? = synchronized(lock) {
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
        fallback: T,
        block: (Bitmap) -> T,
    ): T = withMappedMemory(memory, width, height, fallback) { buffer ->
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.copyPixelsFromBuffer(buffer)
            block(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    private fun <T> withMappedMemory(
        memory: SharedMemory?,
        width: Int,
        height: Int,
        fallback: T,
        block: (ByteBuffer) -> T,
    ): T {
        if (memory == null) return fallback
        if (width <= 0 || height <= 0) {
            memory.close()
            return fallback
        }
        val mapped = try {
            memory.mapReadOnly()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to map SharedMemory", e)
            memory.close()
            return fallback
        }
        return try {
            block(mapped)
        } catch (e: Exception) {
            Log.w(TAG, "OCR inference failed", e)
            fallback
        } finally {
            SharedMemory.unmap(mapped)
            // Binder dups the ashmem FD per call; close this copy to avoid FD leaks.
            memory.close()
        }
    }

    private fun clampRect(rect: Rect, width: Int, height: Int): Rect? {
        val left = rect.left.coerceIn(0, width - 1)
        val top = rect.top.coerceIn(0, height - 1)
        val right = rect.right.coerceIn(left + 1, width)
        val bottom = rect.bottom.coerceIn(top + 1, height)
        return if (right - left >= 2 && bottom - top >= 2) Rect(left, top, right, bottom) else null
    }

    private fun readCropBitmap(mapped: ByteBuffer, fullWidth: Int, crop: Rect): Bitmap {
        val fullRowBytes = fullWidth * BYTES_PER_PIXEL
        val cropRowBytes = crop.width() * BYTES_PER_PIXEL
        val cropBuffer = ByteBuffer.allocate(cropRowBytes * crop.height())
        val row = ByteArray(cropRowBytes)

        for (y in crop.top until crop.bottom) {
            mapped.position(y * fullRowBytes + crop.left * BYTES_PER_PIXEL)
            mapped.get(row)
            cropBuffer.put(row)
        }
        cropBuffer.rewind()

        return Bitmap.createBitmap(crop.width(), crop.height(), Bitmap.Config.ARGB_8888).apply {
            copyPixelsFromBuffer(cropBuffer)
        }
    }

    companion object {
        private const val TAG = "OcrService"
        private const val BYTES_PER_PIXEL = 4
    }
}
