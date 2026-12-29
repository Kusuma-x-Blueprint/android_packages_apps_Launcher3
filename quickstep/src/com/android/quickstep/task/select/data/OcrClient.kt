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

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.DeadObjectException
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SharedMemory
import android.system.OsConstants
import android.util.Log
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class OcrClient(private val context: Context) {

    interface Callback {
        fun onBoxesDetected(textBoxes: List<Rect>, imageBoxes: List<Rect>)
        fun onBoxRecognized(index: Int, text: String)
        fun onError(message: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private val sessionId = AtomicInteger(0)
    private val stateLock = Any()
    private val bindLock = Any()

    @Volatile private var service: IOcrService? = null
    @Volatile private var isBound = false
    private var sharedMemory: SharedMemory? = null
    private var imageWidth = 0
    private var imageHeight = 0
    private var boxes: List<Rect> = emptyList()
    private var texts: Array<String?> = emptyArray()
    private val recognitionQueue = ArrayDeque<Int>()
    private var pendingSession: PendingSession? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = IOcrService.Stub.asInterface(binder)
            val pending = synchronized(stateLock) {
                pendingSession.also { pendingSession = null }
            }
            if (pending != null) {
                worker.execute { runSession(pending) }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) =
            handleServiceLost("OCR service disconnected")

        override fun onBindingDied(name: ComponentName?) =
            handleServiceLost("OCR service died")

        override fun onNullBinding(name: ComponentName?) =
            handleServiceLost("OCR service unavailable")
    }

    fun startSession(bitmap: Bitmap, callback: Callback) {
        val currentSession = sessionId.incrementAndGet()
        resetSessionState()

        val readableBitmap = toSoftwareBitmap(bitmap) ?: run {
            callback.onError("Unable to read task snapshot")
            return
        }

        val pending = PendingSession(
            session = currentSession,
            bitmap = readableBitmap,
            recycleBitmap = readableBitmap !== bitmap,
            callback = callback,
        )
        if (service != null) {
            worker.execute { runSession(pending) }
        } else {
            synchronized(stateLock) { pendingSession = pending }
            if (!bindService()) {
                clearPendingSession("Unable to bind OCR service")
            }
        }
    }

    fun prioritizeBox(boxIndex: Int) = synchronized(stateLock) {
        if (boxIndex !in texts.indices || texts[boxIndex] != null) return@synchronized
        recognitionQueue.remove(boxIndex)
        recognitionQueue.addFirst(boxIndex)
    }

    fun getRecognizedText(boxIndex: Int): String? = synchronized(stateLock) {
        texts.getOrNull(boxIndex)
    }

    fun closeSession() {
        sessionId.incrementAndGet()
        resetSessionState()
        unbindService()
    }

    private fun handleServiceLost(reason: String) {
        Log.w(TAG, reason)
        unbindService()
        clearPendingSession(reason)
    }

    private fun runSession(pending: PendingSession) {
        val session = pending.session
        val callback = pending.callback
        val svc = service
        if (!isSessionActive(session) || svc == null) {
            pending.recycleBitmapIfOwned()
            if (isSessionActive(session)) {
                postToMain(session) { callback.onError("OCR service unavailable") }
            }
            return
        }

        try {
            val width = pending.bitmap.width
            val height = pending.bitmap.height
            val memory = try {
                copyToSharedMemory(pending.bitmap)
            } finally {
                pending.recycleBitmapIfOwned()
            }

            if (!storeSharedMemory(session, memory, width, height)) {
                memory.close()
                return
            }

            val detected = svc.detectText(memory, width, height)
            if (detected == null) {
                resetSessionState()
                unbindService()
                postToMain(session) { callback.onError("Text detection failed") }
                return
            }

            val detectedImages = detectImagesSafe(svc, memory, width, height, detected)
            synchronized(stateLock) {
                if (!isSessionActive(session)) return
                boxes = detected
                texts = arrayOfNulls(detected.size)
                recognitionQueue.clear()
                detected.indices.forEach(recognitionQueue::addLast)
            }
            postToMain(session) { callback.onBoxesDetected(detected, detectedImages) }

            drainRecognitionQueue(session, svc, callback)
        } catch (e: DeadObjectException) {
            Log.w(TAG, "OCR service died during session", e)
            unbindService()
            postToMain(session) { callback.onError("OCR service disconnected") }
        } catch (e: Exception) {
            Log.w(TAG, "OCR session failed", e)
            postToMain(session) { callback.onError(e.message ?: "OCR error") }
        }
    }

    private fun detectImagesSafe(
        svc: IOcrService,
        memory: SharedMemory,
        width: Int,
        height: Int,
        textBoxes: List<Rect>,
    ): List<Rect> = try {
        svc.detectImages(memory, width, height, textBoxes) ?: emptyList()
    } catch (e: DeadObjectException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Image detection failed", e)
        emptyList()
    }

    private fun drainRecognitionQueue(session: Int, svc: IOcrService, callback: Callback) {
        while (isSessionActive(session)) {
            val next = pollNextJob() ?: return
            val text = try {
                svc.recognizeRegion(next.memory, next.width, next.height, next.rect).orEmpty()
            } catch (e: DeadObjectException) {
                Log.w(TAG, "OCR service died during recognition", e)
                unbindService()
                synchronized(stateLock) { recognitionQueue.clear() }
                postToMain(session) { callback.onError("OCR service disconnected") }
                return
            } catch (e: Exception) {
                Log.w(TAG, "Recognition failed for box ${next.index}", e)
                ""
            }

            synchronized(stateLock) {
                if (!isSessionActive(session)) return
                if (next.index in texts.indices) texts[next.index] = text
            }
            postToMain(session) { callback.onBoxRecognized(next.index, text) }
        }
    }

    private fun pollNextJob(): RecognitionJob? = synchronized(stateLock) {
        if (recognitionQueue.isEmpty()) return@synchronized null
        val index = recognitionQueue.removeFirst()
        val memory = sharedMemory ?: return@synchronized null
        val rect = boxes.getOrNull(index) ?: return@synchronized null
        RecognitionJob(index, rect, memory, imageWidth, imageHeight)
    }

    private fun storeSharedMemory(session: Int, memory: SharedMemory, width: Int, height: Int): Boolean =
        synchronized(stateLock) {
            if (!isSessionActive(session)) return@synchronized false
            sharedMemory = memory
            imageWidth = width
            imageHeight = height
            true
        }

    private fun resetSessionState() {
        clearPendingSession()
        val oldMemory = synchronized(stateLock) {
            boxes = emptyList()
            texts = emptyArray()
            recognitionQueue.clear()
            sharedMemory.also { sharedMemory = null }
        }
        if (oldMemory != null) {
            worker.execute { runCatching { oldMemory.close() } }
        }
    }

    private fun clearPendingSession(errorMessage: String? = null) {
        val pending = synchronized(stateLock) {
            pendingSession.also { pendingSession = null }
        } ?: return
        pending.recycleBitmapIfOwned()
        if (errorMessage != null) {
            postToMain(pending.session) { pending.callback.onError(errorMessage) }
        }
    }

    private fun isSessionActive(session: Int): Boolean = sessionId.get() == session

    private fun postToMain(session: Int, action: () -> Unit) {
        mainHandler.post { if (isSessionActive(session)) action() }
    }

    private fun toSoftwareBitmap(bitmap: Bitmap): Bitmap? =
        if (bitmap.config == Bitmap.Config.ARGB_8888) bitmap else bitmap.copy(Bitmap.Config.ARGB_8888, false)

    private fun copyToSharedMemory(bitmap: Bitmap): SharedMemory {
        val memory = SharedMemory.create("overview_ocr_snap", bitmap.byteCount)
        val mapped = memory.mapReadWrite()
        try {
            bitmap.copyPixelsToBuffer(mapped)
        } finally {
            SharedMemory.unmap(mapped)
        }
        memory.setProtect(OsConstants.PROT_READ)
        return memory
    }

    private fun bindService(): Boolean = synchronized(bindLock) {
        if (isBound) return@synchronized true
        val bound = try {
            context.bindService(Intent(context, OcrService::class.java), connection, Context.BIND_AUTO_CREATE)
        } catch (e: SecurityException) {
            Log.w(TAG, "Failed to bind OcrService", e)
            false
        }
        isBound = bound
        bound
    }

    private fun unbindService() {
        synchronized(bindLock) {
            service = null
            if (!isBound) return
            isBound = false
            runCatching { context.unbindService(connection) }
        }
    }

    private data class PendingSession(
        val session: Int,
        val bitmap: Bitmap,
        val recycleBitmap: Boolean,
        val callback: Callback,
    ) {
        fun recycleBitmapIfOwned() {
            if (recycleBitmap && !bitmap.isRecycled) bitmap.recycle()
        }
    }

    private data class RecognitionJob(
        val index: Int,
        val rect: Rect,
        val memory: SharedMemory,
        val width: Int,
        val height: Int,
    )

    companion object {
        private const val TAG = "OcrClient"
        private val worker = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "OverviewOcrClient").apply { isDaemon = true }
        }
    }
}
