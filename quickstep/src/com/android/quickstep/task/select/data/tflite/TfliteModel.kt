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
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

internal class DirectFloatBuffer(count: Int) {
    val byteBuffer: ByteBuffer = ByteBuffer.allocateDirect(count * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())
    private val floatBuffer: FloatBuffer = byteBuffer.asFloatBuffer()

    fun writeAll(src: FloatArray) {
        floatBuffer.clear()
        floatBuffer.put(src)
        byteBuffer.rewind()
    }

    fun clearForOutput() {
        byteBuffer.clear()
    }

    fun readAll(dst: FloatArray) {
        floatBuffer.rewind()
        floatBuffer.get(dst)
    }

    fun get(index: Int): Float = floatBuffer.get(index)
}

internal open class TfliteModel(
    assets: AssetManager,
    assetPath: String,
) : AutoCloseable {

    protected val interpreter: Interpreter = Interpreter(
        loadMappedModel(assets, assetPath),
        Interpreter.Options()
            .setNumThreads(recommendedThreads())
            .setUseXNNPACK(true)
            .setUseNNAPI(false),
    )

    override fun close() {
        interpreter.close()
    }

    private companion object {
        fun recommendedThreads(): Int =
            (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)

        fun loadMappedModel(assets: AssetManager, assetPath: String): MappedByteBuffer {
            assets.openFd(assetPath).use { afd ->
                FileInputStream(afd.fileDescriptor).use { fis ->
                    return fis.channel.map(
                        FileChannel.MapMode.READ_ONLY,
                        afd.startOffset,
                        afd.declaredLength,
                    )
                }
            }
        }
    }
}
