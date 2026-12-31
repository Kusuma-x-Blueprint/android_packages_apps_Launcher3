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

    fun detect(bitmap: Bitmap, textBoxes: List<Rect>): List<DetectedImage> {
        if (bitmap.width < MIN_SNAPSHOT_DIM || bitmap.height < MIN_SNAPSHOT_DIM) return emptyList()

        val image = downscale(bitmap)
        val gridW = image.width / CELL_SIZE
        val gridH = image.height / CELL_SIZE
        if (gridW < MIN_GRID_DIM || gridH < MIN_GRID_DIM) return emptyList()

        val bgColor = estimateDominantBackground(image)
        val textMask = buildTextCellMask(textBoxes, image.scale, gridW, gridH)
        val rawGrid = buildImageCellGrid(image, gridW, gridH, textMask, bgColor)
        val filledGrid = fillInteriorHoles(rawGrid)
        val candidates = extractComponents(filledGrid, image, textBoxes, bgColor)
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

    private fun estimateDominantBackground(image: ScaledImage): Int {
        val hist = IntArray(QUANTIZED_COLOR_COUNT)
        val sumR = LongArray(QUANTIZED_COLOR_COUNT)
        val sumG = LongArray(QUANTIZED_COLOR_COUNT)
        val sumB = LongArray(QUANTIZED_COLOR_COUNT)
        var bestBin = 0
        var bestCount = -1

        for (i in image.pixels.indices step 3) {
            val c = image.pixels[i]
            val bin = quantizeRgb12(c)
            val count = ++hist[bin]
            sumR[bin] += (c shr 16) and 0xFF
            sumG[bin] += (c shr 8) and 0xFF
            sumB[bin] += c and 0xFF
            if (count > bestCount) {
                bestCount = count
                bestBin = bin
            }
        }
        val n = max(1, hist[bestBin])
        val r = (sumR[bestBin] / n).toInt()
        val g = (sumG[bestBin] / n).toInt()
        val b = (sumB[bestBin] / n).toInt()
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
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
        bgColor: Int,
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
                grid.cells[idx] = isImageOrIllustrationCell(
                    image,
                    pxStart,
                    pxEnd,
                    pyStart,
                    pyEnd,
                    bgColor,
                    seenColors,
                    stamp++,
                )
            }
        }
        return grid
    }

    private fun isImageOrIllustrationCell(
        image: ScaledImage,
        pxStart: Int,
        pxEnd: Int,
        pyStart: Int,
        pyEnd: Int,
        bgColor: Int,
        seenColors: IntArray,
        stamp: Int,
    ): Boolean {
        val pixels = image.pixels
        val w = image.width
        var gradSum = 0L
        var sampleCount = 0
        var uniqueColors = 0
        var chromaticNonBg = 0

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
                if (chroma(color) >= MIN_CHROMA && colorDiff(color, bgColor) >= MIN_BG_DIFF) {
                    chromaticNonBg++
                }
                sampleCount++
            }
        }

        if (sampleCount == 0) return false
        val meanGrad = gradSum.toFloat() / sampleCount
        return (uniqueColors >= MIN_CELL_COLORS && meanGrad >= MIN_CELL_GRAD) ||
            uniqueColors >= HIGH_CELL_COLORS ||
            chromaticNonBg >= MIN_CHROMA_PIXELS_IN_CELL
    }

    // Interior-only hole fill: fills gaps bounded on opposite sides without expanding outer edges.
    private fun fillInteriorHoles(src: CellGrid): CellGrid {
        var cur = src
        repeat(2) {
            val next = BooleanArray(cur.cells.size)
            for (y in 0 until cur.height) {
                val row = y * cur.width
                for (x in 0 until cur.width) {
                    val idx = row + x
                    if (cur.cells[idx]) {
                        next[idx] = true
                        continue
                    }
                    val horizBridge = x > 0 && x + 1 < cur.width &&
                        cur.cells[idx - 1] && cur.cells[idx + 1]
                    val vertBridge = y > 0 && y + 1 < cur.height &&
                        cur.cells[idx - cur.width] && cur.cells[idx + cur.width]
                    next[idx] = horizBridge || vertBridge
                }
            }
            cur = CellGrid(cur.width, cur.height, next)
        }
        return cur
    }

    private fun extractComponents(
        grid: CellGrid,
        image: ScaledImage,
        textBoxes: List<Rect>,
        bgColor: Int,
    ): List<DetectedImage> {
        val visited = BooleanArray(grid.cells.size)
        val queue = ArrayDeque<Int>()
        val results = ArrayList<DetectedImage>()
        val splitParts = ArrayList<Rect>()

        for (start in grid.cells.indices) {
            if (!grid.cells[start] || visited[start]) continue
            val cellBounds = traceComponent(grid, start, visited, queue) ?: continue
            val roughSmall = Rect(
                (cellBounds.left * CELL_SIZE).coerceIn(0, image.width - 1),
                (cellBounds.top * CELL_SIZE).coerceIn(0, image.height - 1),
                (cellBounds.right * CELL_SIZE).coerceIn(1, image.width),
                (cellBounds.bottom * CELL_SIZE).coerceIn(1, image.height),
            )
            splitParts.clear()
            splitByGutters(roughSmall, image, bgColor, splitParts, depth = 0)
            for (part in splitParts) {
                toValidImage(part, image, textBoxes, bgColor)?.let(results::add)
            }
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

    private fun splitByGutters(
        rect: Rect,
        image: ScaledImage,
        bgColor: Int,
        out: MutableList<Rect>,
        depth: Int,
    ) {
        val minW = (image.width * MIN_WIDTH_FRACTION).roundToInt()
        val minH = (image.height * MIN_HEIGHT_FRACTION).roundToInt()
        if (depth >= MAX_GUTTER_SPLIT_DEPTH || (rect.width() < minW * 2 && rect.height() < minH * 2)) {
            out.add(rect)
            return
        }

        if (rect.width() >= minW * 2) {
            val vGutter = findWidestVerticalGutter(rect, image, bgColor, minW)
            if (vGutter != null) {
                splitByGutters(Rect(rect.left, rect.top, vGutter.first, rect.bottom), image, bgColor, out, depth + 1)
                splitByGutters(Rect(vGutter.second, rect.top, rect.right, rect.bottom), image, bgColor, out, depth + 1)
                return
            }
        }
        if (rect.height() >= minH * 2) {
            val hGutter = findWidestHorizontalGutter(rect, image, bgColor, minH)
            if (hGutter != null) {
                splitByGutters(Rect(rect.left, rect.top, rect.right, hGutter.first), image, bgColor, out, depth + 1)
                splitByGutters(Rect(rect.left, hGutter.second, rect.right, rect.bottom), image, bgColor, out, depth + 1)
                return
            }
        }
        out.add(rect)
    }

    private fun findWidestVerticalGutter(
        rect: Rect,
        image: ScaledImage,
        bgColor: Int,
        margin: Int,
    ): Pair<Int, Int>? {
        val fromX = rect.left + margin
        val toX = rect.right - margin
        if (fromX >= toX) return null

        val minUniform = (rect.height() * GUTTER_UNIFORM_RATIO).roundToInt()
        var bestStart = -1
        var bestEnd = -1
        var runStart = -1

        for (x in fromX until toX) {
            val ref = image.pixels[rect.top * image.width + x]
            var uniformCount = 0
            for (y in rect.top until rect.bottom) {
                val c = image.pixels[y * image.width + x]
                if (colorDiff(c, ref) <= GUTTER_DIFF_TOL && colorDiff(c, bgColor) <= GUTTER_BG_TOL) {
                    uniformCount++
                }
            }
            if (uniformCount >= minUniform) {
                if (runStart < 0) runStart = x
            } else if (runStart >= 0) {
                if (x - runStart >= MIN_GUTTER_PX && (bestStart < 0 || x - runStart > bestEnd - bestStart)) {
                    bestStart = runStart
                    bestEnd = x
                }
                runStart = -1
            }
        }
        if (runStart >= 0 && toX - runStart >= MIN_GUTTER_PX &&
            (bestStart < 0 || toX - runStart > bestEnd - bestStart)
        ) {
            bestStart = runStart
            bestEnd = toX
        }
        return if (bestStart >= 0) Pair(bestStart, bestEnd) else null
    }

    private fun findWidestHorizontalGutter(
        rect: Rect,
        image: ScaledImage,
        bgColor: Int,
        margin: Int,
    ): Pair<Int, Int>? {
        val fromY = rect.top + margin
        val toY = rect.bottom - margin
        if (fromY >= toY) return null

        val minUniform = (rect.width() * GUTTER_UNIFORM_RATIO).roundToInt()
        var bestStart = -1
        var bestEnd = -1
        var runStart = -1

        for (y in fromY until toY) {
            val row = y * image.width
            val ref = image.pixels[row + rect.left]
            var uniformCount = 0
            for (x in rect.left until rect.right) {
                val c = image.pixels[row + x]
                if (colorDiff(c, ref) <= GUTTER_DIFF_TOL && colorDiff(c, bgColor) <= GUTTER_BG_TOL) {
                    uniformCount++
                }
            }
            if (uniformCount >= minUniform) {
                if (runStart < 0) runStart = y
            } else if (runStart >= 0) {
                if (y - runStart >= MIN_GUTTER_PX && (bestStart < 0 || y - runStart > bestEnd - bestStart)) {
                    bestStart = runStart
                    bestEnd = y
                }
                runStart = -1
            }
        }
        if (runStart >= 0 && toY - runStart >= MIN_GUTTER_PX &&
            (bestStart < 0 || toY - runStart > bestEnd - bestStart)
        ) {
            bestStart = runStart
            bestEnd = toY
        }
        return if (bestStart >= 0) Pair(bestStart, bestEnd) else null
    }

    private fun toValidImage(
        roughSmall: Rect,
        image: ScaledImage,
        textBoxes: List<Rect>,
        bgColor: Int,
    ): DetectedImage? {
        val refinedSmall = refineEdges(roughSmall, image, bgColor)
        if (!hasImageOrIllustrationContent(image, refinedSmall, bgColor)) return null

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

        val invScale = 1f / image.scale
        val maxR = min(rw, rh) * 0.5f
        val clippedL = refinedSmall.left <= 1
        val clippedR = refinedSmall.right >= image.width - 1
        val clippedT = refinedSmall.top <= 1
        val clippedB = refinedSmall.bottom >= image.height - 1

        var tl = (estimateCornerRadius(image, refinedSmall, leftSide = true, topSide = true) * invScale)
            .coerceIn(0f, maxR)
        var tr = (estimateCornerRadius(image, refinedSmall, leftSide = false, topSide = true) * invScale)
            .coerceIn(0f, maxR)
        var br = (estimateCornerRadius(image, refinedSmall, leftSide = false, topSide = false) * invScale)
            .coerceIn(0f, maxR)
        var bl = (estimateCornerRadius(image, refinedSmall, leftSide = true, topSide = false) * invScale)
            .coerceIn(0f, maxR)

        // Real UI cards round corners in pairs (unless an adjacent corner is clipped at screen edge).
        if (tl > 0f && tr == 0f && !clippedR && bl == 0f && !clippedB) tl = 0f
        if (tr > 0f && tl == 0f && !clippedL && br == 0f && !clippedB) tr = 0f
        if (br > 0f && bl == 0f && !clippedL && tr == 0f && !clippedT) br = 0f
        if (bl > 0f && br == 0f && !clippedR && tl == 0f && !clippedT) bl = 0f

        return DetectedImage().apply {
            bounds = fullRect
            topLeftRadius = tl
            topRightRadius = tr
            bottomRightRadius = br
            bottomLeftRadius = bl
        }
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

    // Snap edges using only the middle 60% of each side so rounded corners don't pull edges inward.
    private fun refineEdges(rect: Rect, image: ScaledImage, bgColor: Int): Rect {
        val outSearch = CELL_SIZE * 2
        val inSearch = CELL_SIZE
        val insetX = max(2, rect.width() / 5)
        val insetY = max(2, rect.height() / 5)

        var top = findStrongestHorizontalEdge(
            image, rect.left + insetX, rect.right - insetX,
            rect.top - outSearch, rect.top + inSearch, rect.top,
        )
        var bottom = findStrongestHorizontalEdge(
            image, rect.left + insetX, rect.right - insetX,
            rect.bottom - inSearch, rect.bottom + outSearch, rect.bottom,
        )
        var left = findStrongestVerticalEdge(
            image, top + insetY, bottom - insetY,
            rect.left - outSearch, rect.left + inSearch, rect.left,
        )
        var right = findStrongestVerticalEdge(
            image, top + insetY, bottom - insetY,
            rect.right - inSearch, rect.right + outSearch, rect.right,
        )

        // Snap clipped viewport-edge images cleanly to the screen border.
        if (left <= CELL_SIZE && hasNonBgAlongVertical(image, 0, top, bottom, bgColor)) left = 0
        if (right >= image.width - CELL_SIZE &&
            hasNonBgAlongVertical(image, image.width - 1, top, bottom, bgColor)
        ) {
            right = image.width
        }
        if (top <= CELL_SIZE && hasNonBgAlongHorizontal(image, 0, left, right, bgColor)) top = 0
        if (bottom >= image.height - CELL_SIZE &&
            hasNonBgAlongHorizontal(image, image.height - 1, left, right, bgColor)
        ) {
            bottom = image.height
        }

        return if (right - left >= CELL_SIZE * 4 && bottom - top >= CELL_SIZE * 4) {
            Rect(left, top, right, bottom)
        } else {
            rect
        }
    }

    private fun hasNonBgAlongVertical(
        image: ScaledImage,
        x: Int,
        yStart: Int,
        yEnd: Int,
        bgColor: Int,
    ): Boolean {
        val fromY = yStart.coerceIn(0, image.height - 1)
        val toY = yEnd.coerceIn(fromY + 1, image.height)
        for (y in fromY until toY step 4) {
            if (colorDiff(image.pixels[y * image.width + x], bgColor) > CORNER_BG_TOL) return true
        }
        return false
    }

    private fun hasNonBgAlongHorizontal(
        image: ScaledImage,
        y: Int,
        xStart: Int,
        xEnd: Int,
        bgColor: Int,
    ): Boolean {
        val fromX = xStart.coerceIn(0, image.width - 1)
        val toX = xEnd.coerceIn(fromX + 1, image.width)
        val row = y * image.width
        for (x in fromX until toX step 4) {
            if (colorDiff(image.pixels[row + x], bgColor) > CORNER_BG_TOL) return true
        }
        return false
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

    private fun estimateCornerRadius(
        image: ScaledImage,
        rect: Rect,
        leftSide: Boolean,
        topSide: Boolean,
    ): Float {
        if (leftSide && rect.left <= 1) return 0f
        if (!leftSide && rect.right >= image.width - 1) return 0f
        if (topSide && rect.top <= 1) return 0f
        if (!topSide && rect.bottom >= image.height - 1) return 0f

        val cx = if (leftSide) rect.left else rect.right - 1
        val cy = if (topSide) rect.top else rect.bottom - 1
        val ox = (if (leftSide) rect.left - 1 else rect.right).coerceIn(0, image.width - 1)
        val oy = (if (topSide) rect.top - 1 else rect.bottom).coerceIn(0, image.height - 1)
        val outsideBg = image.pixels[oy * image.width + ox]

        val dx = if (leftSide) 1 else -1
        val dy = if (topSide) 1 else -1
        val maxR = min(rect.width(), rect.height()) / 2
        if (maxR < 2) return 0f

        if (colorDiff(image.pixels[cy * image.width + cx], outsideBg) > CORNER_BG_TOL) return 0f

        val scanY = (cy + dy).coerceIn(0, image.height - 1)
        var rx = 0
        while (rx < maxR) {
            val x = (cx + dx * rx).coerceIn(0, image.width - 1)
            if (colorDiff(image.pixels[scanY * image.width + x], outsideBg) > CORNER_BG_TOL) break
            rx++
        }

        val scanX = (cx + dx).coerceIn(0, image.width - 1)
        var ry = 0
        while (ry < maxR) {
            val y = (cy + dy * ry).coerceIn(0, image.height - 1)
            if (colorDiff(image.pixels[y * image.width + scanX], outsideBg) > CORNER_BG_TOL) break
            ry++
        }

        if (rx < 2 || ry < 2) return 0f
        if (max(rx, ry).toFloat() / min(rx, ry).toFloat() > 2.2f) return 0f

        // Verify the diagonal inside the quarter-arc is actually solid interior (rejects irregular cutouts).
        val radius = (rx + ry) * 0.5f
        val diagX = (cx + dx * (radius * 0.55f).roundToInt()).coerceIn(0, image.width - 1)
        val diagY = (cy + dy * (radius * 0.55f).roundToInt()).coerceIn(0, image.height - 1)
        if (colorDiff(image.pixels[diagY * image.width + diagX], outsideBg) <= CORNER_BG_TOL) {
            return 0f
        }
        return radius
    }

    private fun hasImageOrIllustrationContent(
        image: ScaledImage,
        rect: Rect,
        bgColor: Int,
    ): Boolean {
        val seen = BooleanArray(QUANTIZED_COLOR_COUNT)
        var colorCount = 0
        var nonBgChromaticCount = 0
        var edgePixels = 0
        var totalSamples = 0

        val yEnd = min(image.height - 1, rect.bottom)
        val xEnd = min(image.width - 1, rect.right)
        for (y in rect.top until yEnd step 2) {
            val row = y * image.width
            val nextRow = (y + 1) * image.width
            for (x in rect.left until xEnd step 2) {
                val c = image.pixels[row + x]
                val quantized = quantizeRgb12(c)
                if (!seen[quantized]) {
                    seen[quantized] = true
                    colorCount++
                }
                if (chroma(c) >= MIN_CHROMA && colorDiff(c, bgColor) >= MIN_BG_DIFF) {
                    nonBgChromaticCount++
                }
                if (colorDiff(c, image.pixels[row + x + 1]) >= ILLUST_EDGE_DIFF ||
                    colorDiff(c, image.pixels[nextRow + x]) >= ILLUST_EDGE_DIFF
                ) {
                    edgePixels++
                }
                totalSamples++
            }
        }
        if (totalSamples == 0) return false
        if (colorCount >= MIN_PHOTO_REGION_COLORS) return true
        val edgeRatio = edgePixels.toFloat() / totalSamples
        val chromaRatio = nonBgChromaticCount.toFloat() / totalSamples
        return colorCount >= MIN_ILLUST_REGION_COLORS &&
            chromaRatio >= MIN_ILLUST_CHROMA_RATIO &&
            edgeRatio >= MIN_ILLUST_EDGE_RATIO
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

    private fun deduplicateAndSort(boxes: List<DetectedImage>): List<DetectedImage> {
        if (boxes.size <= 1) return boxes
        val sortedByArea = boxes.sortedByDescending {
            it.bounds.width().toLong() * it.bounds.height().toLong()
        }
        val kept = ArrayList<DetectedImage>()
        for (box in sortedByArea) {
            val boxArea = box.bounds.area()
            val contained = kept.any { existing ->
                intersectionArea(existing.bounds, box.bounds) / boxArea >= CONTAINMENT_THRESHOLD
            }
            if (!contained) kept.add(box)
        }
        return kept.sortedWith(compareBy<DetectedImage> { it.bounds.top }.thenBy { it.bounds.left })
    }

    private fun quantizeRgb12(color: Int): Int =
        (((color shr 20) and 0xF) shl 8) or (((color shr 12) and 0xF) shl 4) or ((color shr 4) and 0xF)

    private fun chroma(color: Int): Int {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return max(r, max(g, b)) - min(r, min(g, b))
    }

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
        private const val CELL_SIZE = 4
        private const val QUANTIZED_COLOR_COUNT = 4096

        private const val MIN_CELL_COLORS = 4
        private const val HIGH_CELL_COLORS = 7
        private const val MIN_CELL_GRAD = 15f
        private const val MIN_CHROMA = 32
        private const val MIN_BG_DIFF = 42
        private const val MIN_CHROMA_PIXELS_IN_CELL = 8

        private const val MIN_FILL_RATIO = 0.45f
        private const val EDGE_SNAP_MIN_GRAD = 24
        private const val MIN_PHOTO_REGION_COLORS = 18
        private const val MIN_ILLUST_REGION_COLORS = 7
        private const val MIN_ILLUST_CHROMA_RATIO = 0.20f
        private const val MIN_ILLUST_EDGE_RATIO = 0.04f
        private const val ILLUST_EDGE_DIFF = 24

        private const val MAX_GUTTER_SPLIT_DEPTH = 4
        private const val MIN_GUTTER_PX = 3
        private const val GUTTER_UNIFORM_RATIO = 0.88f
        private const val GUTTER_DIFF_TOL = 22
        private const val GUTTER_BG_TOL = 44

        private const val MIN_WIDTH_FRACTION = 0.16f
        private const val MIN_HEIGHT_FRACTION = 0.07f
        private const val MAX_AREA_FRACTION = 0.90f
        private const val MIN_ASPECT_RATIO = 0.25f
        private const val MAX_ASPECT_RATIO = 4.8f
        private const val MAX_TEXT_OVERLAP = 0.28f
        private const val CONTAINMENT_THRESHOLD = 0.80f
        private const val CORNER_BG_TOL = 34
    }
}
