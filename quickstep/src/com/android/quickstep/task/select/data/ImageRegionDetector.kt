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

import android.graphics.Bitmap
import android.graphics.Rect
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class ImageRegionDetector {

    fun detect(bitmap: Bitmap, textBoxes: List<Rect>): List<Rect> {
        if (bitmap.width < MIN_SNAPSHOT_DIM || bitmap.height < MIN_SNAPSHOT_DIM) return emptyList()

        val image = downscale(bitmap)
        val gridW = image.width / CELL_SIZE
        val gridH = image.height / CELL_SIZE
        if (gridW < MIN_GRID_DIM || gridH < MIN_GRID_DIM) return emptyList()

        val textMask = buildTextCellMask(textBoxes, image.scale, gridW, gridH)
        val rawGrid = buildImageCellGrid(image, gridW, gridH, textMask)
        val closedGrid = morphologicalClose(rawGrid)
        val candidates = extractComponents(closedGrid, image, textBoxes)
        return deduplicateAndSort(candidates)
    }

    private fun downscale(bitmap: Bitmap): ScaledImage {
        val fullW = bitmap.width
        val fullH = bitmap.height
        val scale = min(1f, TARGET_WIDTH.toFloat() / fullW.toFloat())
        val smallW = max(16, (fullW * scale).roundToInt())
        val smallH = max(16, (fullH * scale).roundToInt())
        val scaled = if (scale < 1f) {
            Bitmap.createScaledBitmap(bitmap, smallW, smallH, true)
        } else {
            bitmap
        }

        val pixels = IntArray(smallW * smallH)
        try {
            scaled.getPixels(pixels, 0, smallW, 0, 0, smallW, smallH)
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
        return ScaledImage(pixels, smallW, smallH, scale, fullW, fullH)
    }

    private fun buildTextCellMask(
        textBoxes: List<Rect>,
        scale: Float,
        gridW: Int,
        gridH: Int,
    ): CellGrid {
        val mask = CellGrid(gridW, gridH)
        for (box in textBoxes) {
            val left = ((box.left * scale) / CELL_SIZE).toInt().coerceIn(0, gridW - 1)
            val top = ((box.top * scale) / CELL_SIZE).toInt().coerceIn(0, gridH - 1)
            val right = ((box.right * scale) / CELL_SIZE).toInt().coerceIn(left, gridW - 1)
            val bottom = ((box.bottom * scale) / CELL_SIZE).toInt().coerceIn(top, gridH - 1)
            for (gy in top..bottom) {
                val row = gy * gridW
                for (gx in left..right) {
                    mask.cells[row + gx] = true
                }
            }
        }
        return mask
    }

    private fun buildImageCellGrid(
        image: ScaledImage,
        gridW: Int,
        gridH: Int,
        textMask: CellGrid,
    ): CellGrid {
        val grid = CellGrid(gridW, gridH)
        val seenColors = IntArray(QUANTIZED_COLOR_COUNT)
        var stamp = 1

        for (gy in 0 until gridH) {
            val pyStart = gy * CELL_SIZE
            val pyEnd = min(image.height - 1, pyStart + CELL_SIZE)
            for (gx in 0 until gridW) {
                val idx = gy * gridW + gx
                if (textMask.cells[idx]) continue

                val pxStart = gx * CELL_SIZE
                val pxEnd = min(image.width - 1, pxStart + CELL_SIZE)
                grid.cells[idx] = isRichImageCell(
                    image,
                    pxStart,
                    pxEnd,
                    pyStart,
                    pyEnd,
                    seenColors,
                    stamp++,
                )
            }
        }
        return grid
    }

    private fun isRichImageCell(
        image: ScaledImage,
        pxStart: Int,
        pxEnd: Int,
        pyStart: Int,
        pyEnd: Int,
        seenColors: IntArray,
        stamp: Int,
    ): Boolean {
        val pixels = image.pixels
        val w = image.width
        var gradSum = 0L
        var sampleCount = 0
        var uniqueColors = 0

        for (y in pyStart until pyEnd) {
            val row = y * w
            val nextRow = (y + 1) * w
            for (x in pxStart until pxEnd) {
                val color = pixels[row + x]
                val quantized = quantizeRgb12(color)
                if (seenColors[quantized] != stamp) {
                    seenColors[quantized] = stamp
                    uniqueColors++
                }
                gradSum += colorDiff(color, pixels[row + x + 1]) + colorDiff(color, pixels[nextRow + x])
                sampleCount++
            }
        }

        if (sampleCount == 0) return false
        val meanGrad = gradSum.toFloat() / sampleCount
        return (uniqueColors >= MIN_CELL_COLORS && meanGrad >= MIN_CELL_GRAD) ||
            uniqueColors >= HIGH_CELL_COLORS
    }

    private fun morphologicalClose(src: CellGrid): CellGrid {
        val dilated = CellGrid(
            src.width,
            src.height,
            BooleanArray(src.cells.size) { i ->
                anyNeighborEquals(src, i % src.width, i / src.width, value = true)
            },
        )
        return CellGrid(
            src.width,
            src.height,
            BooleanArray(src.cells.size) { i ->
                !anyNeighborEquals(dilated, i % src.width, i / src.width, value = false)
            },
        )
    }

    private fun anyNeighborEquals(grid: CellGrid, x: Int, y: Int, value: Boolean): Boolean {
        for (dy in -1..1) {
            val ny = y + dy
            for (dx in -1..1) {
                val nx = x + dx
                val cell = ny in 0 until grid.height && nx in 0 until grid.width &&
                    grid.cells[ny * grid.width + nx]
                if (cell == value) return true
            }
        }
        return false
    }

    private fun extractComponents(
        grid: CellGrid,
        image: ScaledImage,
        textBoxes: List<Rect>,
    ): List<Rect> {
        val visited = BooleanArray(grid.cells.size)
        val queue = ArrayDeque<Int>()
        val results = ArrayList<Rect>()

        for (start in grid.cells.indices) {
            if (!grid.cells[start] || visited[start]) continue
            val cellBounds = traceComponent(grid, start, visited, queue) ?: continue
            toValidImageRect(cellBounds, image, textBoxes)?.let(results::add)
        }
        return results
    }

    private fun traceComponent(
        grid: CellGrid,
        start: Int,
        visited: BooleanArray,
        queue: ArrayDeque<Int>,
    ): Rect? {
        visited[start] = true
        queue.addLast(start)

        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var maxY = Int.MIN_VALUE
        var count = 0

        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            val cx = cur % grid.width
            val cy = cur / grid.width
            count++
            if (cx < minX) minX = cx
            if (cy < minY) minY = cy
            if (cx > maxX) maxX = cx
            if (cy > maxY) maxY = cy

            if (cx > 0) enqueueIfActive(cur - 1, grid.cells, visited, queue)
            if (cx + 1 < grid.width) enqueueIfActive(cur + 1, grid.cells, visited, queue)
            if (cy > 0) enqueueIfActive(cur - grid.width, grid.cells, visited, queue)
            if (cy + 1 < grid.height) enqueueIfActive(cur + grid.width, grid.cells, visited, queue)
        }

        val boxCells = (maxX - minX + 1) * (maxY - minY + 1)
        if (count.toFloat() / boxCells.toFloat() < MIN_FILL_RATIO) return null
        return Rect(minX, minY, maxX + 1, maxY + 1)
    }

    private fun toValidImageRect(
        cellBounds: Rect,
        image: ScaledImage,
        textBoxes: List<Rect>,
    ): Rect? {
        val roughSmall = Rect(
            (cellBounds.left * CELL_SIZE).coerceIn(0, image.width - 1),
            (cellBounds.top * CELL_SIZE).coerceIn(0, image.height - 1),
            (cellBounds.right * CELL_SIZE).coerceIn(1, image.width),
            (cellBounds.bottom * CELL_SIZE).coerceIn(1, image.height),
        )
        val refinedSmall = refineEdges(roughSmall, image)
        if (!hasRichInteriorColors(image, refinedSmall)) return null

        val fullRect = Rect(
            (refinedSmall.left / image.scale).roundToInt().coerceIn(0, image.fullWidth - 1),
            (refinedSmall.top / image.scale).roundToInt().coerceIn(0, image.fullHeight - 1),
            (refinedSmall.right / image.scale).roundToInt().coerceIn(1, image.fullWidth),
            (refinedSmall.bottom / image.scale).roundToInt().coerceIn(1, image.fullHeight),
        )

        val rw = fullRect.width()
        val rh = fullRect.height()
        if (rw < image.fullWidth * MIN_WIDTH_FRACTION || rh < image.fullHeight * MIN_HEIGHT_FRACTION) {
            return null
        }
        val fullArea = image.fullWidth.toFloat() * image.fullHeight.toFloat()
        if (fullRect.area() > fullArea * MAX_AREA_FRACTION) return null

        val aspect = rw.toFloat() / rh.toFloat()
        if (aspect < MIN_ASPECT_RATIO || aspect > MAX_ASPECT_RATIO) return null
        if (textOverlapRatio(fullRect, textBoxes) > MAX_TEXT_OVERLAP) return null

        return fullRect
    }

    private fun enqueueIfActive(
        idx: Int,
        cells: BooleanArray,
        visited: BooleanArray,
        queue: ArrayDeque<Int>,
    ) {
        if (cells[idx] && !visited[idx]) {
            visited[idx] = true
            queue.addLast(idx)
        }
    }

    private fun refineEdges(rect: Rect, image: ScaledImage): Rect {
        val search = CELL_SIZE
        val top = findStrongestHorizontalEdge(
            image, rect.left, rect.right, rect.top - search, rect.top + search, rect.top,
        )
        val bottom = findStrongestHorizontalEdge(
            image, rect.left, rect.right, rect.bottom - search, rect.bottom + search, rect.bottom,
        )
        val left = findStrongestVerticalEdge(
            image, top, bottom, rect.left - search, rect.left + search, rect.left,
        )
        val right = findStrongestVerticalEdge(
            image, top, bottom, rect.right - search, rect.right + search, rect.right,
        )
        return if (right - left >= CELL_SIZE * 2 && bottom - top >= CELL_SIZE * 2) {
            Rect(left, top, right, bottom)
        } else {
            rect
        }
    }

    private fun findStrongestHorizontalEdge(
        image: ScaledImage,
        xStart: Int,
        xEnd: Int,
        yMin: Int,
        yMax: Int,
        fallback: Int,
    ): Int {
        val fromY = yMin.coerceIn(1, image.height - 2)
        val toY = yMax.coerceIn(fromY, image.height - 2)
        val fromX = xStart.coerceIn(0, image.width - 1)
        val toX = xEnd.coerceIn(fromX + 1, image.width)
        var bestY = fallback.coerceIn(0, image.height)
        var bestScore = EDGE_SNAP_MIN_GRAD * (toX - fromX)

        for (y in fromY..toY) {
            var score = 0
            val rowAbove = (y - 1) * image.width
            val rowBelow = (y + 1) * image.width
            for (x in fromX until toX step 2) {
                score += colorDiff(image.pixels[rowAbove + x], image.pixels[rowBelow + x]) * 2
            }
            if (score > bestScore) {
                bestScore = score
                bestY = y
            }
        }
        return bestY
    }

    private fun findStrongestVerticalEdge(
        image: ScaledImage,
        yStart: Int,
        yEnd: Int,
        xMin: Int,
        xMax: Int,
        fallback: Int,
    ): Int {
        val fromX = xMin.coerceIn(1, image.width - 2)
        val toX = xMax.coerceIn(fromX, image.width - 2)
        val fromY = yStart.coerceIn(0, image.height - 1)
        val toY = yEnd.coerceIn(fromY + 1, image.height)
        var bestX = fallback.coerceIn(0, image.width)
        var bestScore = EDGE_SNAP_MIN_GRAD * (toY - fromY)

        for (x in fromX..toX) {
            var score = 0
            for (y in fromY until toY step 2) {
                val row = y * image.width
                score += colorDiff(image.pixels[row + x - 1], image.pixels[row + x + 1]) * 2
            }
            if (score > bestScore) {
                bestScore = score
                bestX = x
            }
        }
        return bestX
    }

    private fun hasRichInteriorColors(image: ScaledImage, rect: Rect): Boolean {
        val seen = BooleanArray(QUANTIZED_COLOR_COUNT)
        var count = 0
        for (y in rect.top until rect.bottom step 2) {
            val row = y * image.width
            for (x in rect.left until rect.right step 2) {
                val quantized = quantizeRgb12(image.pixels[row + x])
                if (!seen[quantized]) {
                    seen[quantized] = true
                    if (++count >= MIN_REGION_COLORS) return true
                }
            }
        }
        return false
    }

    private fun textOverlapRatio(candidate: Rect, textBoxes: List<Rect>): Float {
        val candArea = candidate.area()
        if (candArea <= 0f) return 1f
        var overlapArea = 0f
        for (text in textBoxes) {
            overlapArea += intersectionArea(candidate, text)
        }
        return (overlapArea / candArea).coerceAtMost(1f)
    }

    private fun deduplicateAndSort(boxes: List<Rect>): List<Rect> {
        if (boxes.size <= 1) return boxes
        val sortedByArea = boxes.sortedByDescending { it.width().toLong() * it.height().toLong() }
        val kept = ArrayList<Rect>()
        for (box in sortedByArea) {
            val boxArea = box.area()
            val contained = kept.any { existing ->
                intersectionArea(existing, box) / boxArea >= CONTAINMENT_THRESHOLD
            }
            if (!contained) kept.add(box)
        }
        return kept.sortedWith(compareBy<Rect> { it.top }.thenBy { it.left })
    }

    private fun quantizeRgb12(color: Int): Int =
        (((color shr 20) and 0xF) shl 8) or (((color shr 12) and 0xF) shl 4) or ((color shr 4) and 0xF)

    private fun colorDiff(c1: Int, c2: Int): Int =
        abs(((c1 shr 16) and 0xFF) - ((c2 shr 16) and 0xFF)) +
            abs(((c1 shr 8) and 0xFF) - ((c2 shr 8) and 0xFF)) +
            abs((c1 and 0xFF) - (c2 and 0xFF))

    private fun intersectionArea(a: Rect, b: Rect): Float {
        val w = min(a.right, b.right) - max(a.left, b.left)
        val h = min(a.bottom, b.bottom) - max(a.top, b.top)
        return if (w > 0 && h > 0) w.toFloat() * h.toFloat() else 0f
    }

    private fun Rect.area(): Float = width().toFloat() * height().toFloat()

    private class ScaledImage(
        val pixels: IntArray,
        val width: Int,
        val height: Int,
        val scale: Float,
        val fullWidth: Int,
        val fullHeight: Int,
    )

    private class CellGrid(
        val width: Int,
        val height: Int,
        val cells: BooleanArray = BooleanArray(width * height),
    )

    companion object {
        private const val MIN_SNAPSHOT_DIM = 64
        private const val MIN_GRID_DIM = 4
        private const val TARGET_WIDTH = 320
        private const val CELL_SIZE = 8
        private const val QUANTIZED_COLOR_COUNT = 4096
        private const val MIN_CELL_COLORS = 6
        private const val HIGH_CELL_COLORS = 12
        private const val MIN_CELL_GRAD = 18f
        private const val MIN_FILL_RATIO = 0.55f
        private const val EDGE_SNAP_MIN_GRAD = 28
        private const val MIN_REGION_COLORS = 24
        private const val MIN_WIDTH_FRACTION = 0.16f
        private const val MIN_HEIGHT_FRACTION = 0.08f
        private const val MAX_AREA_FRACTION = 0.90f
        private const val MIN_ASPECT_RATIO = 0.25f
        private const val MAX_ASPECT_RATIO = 4.5f
        private const val MAX_TEXT_OVERLAP = 0.40f
        private const val CONTAINMENT_THRESHOLD = 0.80f
    }
}
