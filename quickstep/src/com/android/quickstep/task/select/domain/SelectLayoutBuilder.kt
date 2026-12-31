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

package com.android.quickstep.task.select.domain

import android.graphics.Matrix
import android.graphics.RectF
import com.android.quickstep.task.select.data.RecognizedWord
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal data class SelectWord(
    val rowId: Int,
    val bounds: RectF,
    val text: String,
)

internal data class SelectLayout(
    val paragraphBlocks: List<RectF>,
    val words: List<SelectWord>,
)

internal object SelectLayoutBuilder {

    fun build(
        recognizedWords: List<RecognizedWord>,
        imageBoxes: List<RectF>,
        matrix: Matrix,
        paragraphPad: Float,
        maxWidth: Float,
        maxHeight: Float,
    ): SelectLayout {
        val lineGroups = groupWordsByLine(recognizedWords, matrix)
        if (lineGroups.isEmpty()) return SelectLayout(emptyList(), emptyList())

        val blocks = buildParagraphBlocks(lineGroups, imageBoxes)
        val paragraphBlocks = ArrayList<RectF>(blocks.size)
        val orderedWords = ArrayList<SelectWord>(recognizedWords.size)
        var nextRowId = 0

        for (block in blocks) {
            val rightBound = block.rect.right + paragraphPad
            val bottomBound = block.rect.bottom + paragraphPad
            paragraphBlocks.add(
                RectF(
                    max(0f, block.rect.left - paragraphPad),
                    max(0f, block.rect.top - paragraphPad),
                    if (maxWidth > 0f) min(maxWidth, rightBound) else rightBound,
                    if (maxHeight > 0f) min(maxHeight, bottomBound) else bottomBound,
                )
            )
            for (row in block.rows) {
                val rowId = nextRowId++
                for (line in row.lines) {
                    for (word in line.words) {
                        orderedWords.add(word.copy(rowId = rowId))
                    }
                }
            }
        }
        return SelectLayout(paragraphBlocks, orderedWords)
    }

    fun joinSelectedText(words: List<SelectWord>, start: Int, end: Int): String {
        if (start !in words.indices || end !in start..words.lastIndex) return ""
        val sb = StringBuilder()
        var prevRowId = -1
        for (i in start..end) {
            val word = words[i]
            if (sb.isNotEmpty()) {
                sb.append(if (word.rowId == prevRowId) ' ' else '\n')
            }
            sb.append(word.text)
            prevRowId = word.rowId
        }
        return sb.toString()
    }

    private fun groupWordsByLine(words: List<RecognizedWord>, matrix: Matrix): List<LineGroup> {
        val byLine = LinkedHashMap<Int, MutableList<SelectWord>>()
        for (word in words) {
            val text = word.text
            val bounds = word.bounds
            if (text.isNullOrBlank() || bounds == null) continue
            val mapped = RectF(bounds).also(matrix::mapRect)
            byLine.getOrPut(word.lineId) { ArrayList() }
                .add(SelectWord(rowId = -1, bounds = mapped, text = text))
        }

        val groups = ArrayList<LineGroup>(byLine.size)
        for (lineWords in byLine.values) {
            val rect = RectF(lineWords[0].bounds)
            for (i in 1 until lineWords.size) {
                rect.union(lineWords[i].bounds)
            }
            groups.add(LineGroup(rect, lineWords))
        }
        return groups
    }

    private fun buildParagraphBlocks(
        lineGroups: List<LineGroup>,
        imageBoxes: List<RectF>,
    ): List<ParagraphBlock> {
        val n = lineGroups.size
        val parent = IntArray(n) { it }

        fun find(x: Int): Int {
            var cur = x
            while (parent[cur] != cur) {
                parent[cur] = parent[parent[cur]]
                cur = parent[cur]
            }
            return cur
        }

        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[rb] = ra
        }

        // Step 1: Merge tightly spaced horizontal segments on the same baseline into visual rows.
        for (i in 0 until n) {
            val r1 = lineGroups[i].rect
            val h1 = r1.height()
            val cy1 = r1.centerY()
            for (j in i + 1 until n) {
                val r2 = lineGroups[j].rect
                val h2 = r2.height()
                val cy2 = r2.centerY()
                val minH = min(h1, h2)
                if (minH <= 0f) continue
                if (abs(cy1 - cy2) > minH * SAME_ROW_Y_RATIO) continue
                if (max(h1, h2) / minH > SAME_ROW_HEIGHT_RATIO) continue
                val hGap = max(r2.left - r1.right, r1.left - r2.right)
                if (hGap <= minH * SAME_ROW_GAP_RATIO) {
                    union(i, j)
                }
            }
        }

        val rowGroups = LinkedHashMap<Int, MutableList<LineGroup>>()
        for (i in 0 until n) {
            rowGroups.getOrPut(find(i)) { ArrayList() }.add(lineGroups[i])
        }

        val rows = ArrayList<VisualRow>(rowGroups.size)
        for (members in rowGroups.values) {
            members.sortBy { it.rect.left }
            val rowRect = RectF(members[0].rect)
            var hSum = members[0].rect.height()
            for (k in 1 until members.size) {
                val r = members[k].rect
                rowRect.union(r)
                hSum += r.height()
            }
            rows.add(VisualRow(members, rowRect, hSum / members.size))
        }
        rows.sortWith(compareBy<VisualRow> { it.rect.top }.thenBy { it.rect.left })

        // Step 2: Merge vertically adjacent rows with matching font size & column alignment.
        val blocks = ArrayList<ParagraphBlock>()
        for (ri in rows.indices) {
            val row = rows[ri]
            var bestBi = -1
            var bestGap = Float.MAX_VALUE

            for (bi in blocks.indices) {
                val blk = blocks[bi]
                val minH = min(row.avgHeight, blk.avgHeight)
                val maxH = max(row.avgHeight, blk.avgHeight)
                if (minH <= 0f) continue

                val vGap = row.rect.top - blk.lastRect.bottom
                if (vGap < -minH * 0.3f || vGap > maxH * PARAGRAPH_V_GAP_RATIO) continue
                if (maxH / minH > PARAGRAPH_HEIGHT_RATIO) continue

                val ovW = min(row.rect.right, blk.lastRect.right) - max(row.rect.left, blk.lastRect.left)
                if (ovW <= 0f) continue
                val minW = min(row.rect.width(), blk.lastRect.width())
                val leftAligned = abs(row.rect.left - blk.rect.left) <= minH * PARAGRAPH_LEFT_ALIGN_RATIO
                val mostlyContained = ovW >= minW * PARAGRAPH_OVERLAP_RATIO
                if (!leftAligned && !mostlyContained) continue

                val candUnion = RectF(blk.rect).apply { union(row.rect) }
                if (collidesWithOtherContent(candUnion, ri, blk.rowIndices, rows, imageBoxes)) continue

                if (vGap < bestGap) {
                    bestGap = vGap
                    bestBi = bi
                }
            }

            if (bestBi >= 0) {
                val blk = blocks[bestBi]
                blk.rowIndices.add(ri)
                blk.rows.add(row)
                blk.rect.union(row.rect)
                blk.lastRect = row.rect
                blk.avgHeight =
                    (blk.avgHeight * (blk.rows.size - 1) + row.avgHeight) / blk.rows.size
            } else {
                blocks.add(
                    ParagraphBlock(
                        rowIndices = hashSetOf(ri),
                        rows = arrayListOf(row),
                        rect = RectF(row.rect),
                        lastRect = row.rect,
                        avgHeight = row.avgHeight,
                    )
                )
            }
        }

        blocks.sortWith(compareBy<ParagraphBlock> { it.rect.top }.thenBy { it.rect.left })
        return blocks
    }

    private fun collidesWithOtherContent(
        candidate: RectF,
        addingRowIndex: Int,
        blockRowIndices: Set<Int>,
        allRows: List<VisualRow>,
        imageBoxes: List<RectF>,
    ): Boolean {
        for (i in allRows.indices) {
            if (i == addingRowIndex || i in blockRowIndices) continue
            if (RectF.intersects(candidate, allRows[i].rect)) return true
        }
        for (imgRect in imageBoxes) {
            if (RectF.intersects(candidate, imgRect)) return true
        }
        return false
    }

    private class LineGroup(
        val rect: RectF,
        val words: List<SelectWord>,
    )

    private class VisualRow(
        val lines: MutableList<LineGroup>,
        val rect: RectF,
        val avgHeight: Float,
    )

    private class ParagraphBlock(
        val rowIndices: MutableSet<Int>,
        val rows: MutableList<VisualRow>,
        val rect: RectF,
        var lastRect: RectF,
        var avgHeight: Float,
    )

    private const val SAME_ROW_Y_RATIO = 0.45f
    private const val SAME_ROW_HEIGHT_RATIO = 1.45f
    private const val SAME_ROW_GAP_RATIO = 0.85f
    private const val PARAGRAPH_V_GAP_RATIO = 0.90f
    private const val PARAGRAPH_HEIGHT_RATIO = 1.55f
    private const val PARAGRAPH_LEFT_ALIGN_RATIO = 2.0f
    private const val PARAGRAPH_OVERLAP_RATIO = 0.65f
}
