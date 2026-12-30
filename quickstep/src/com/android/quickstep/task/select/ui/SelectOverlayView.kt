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

package com.android.quickstep.task.select.ui

import android.animation.ValueAnimator
import android.app.PendingIntent
import android.app.RemoteAction
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.Log
import android.util.TypedValue
import android.view.ActionMode
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextClassifier
import android.widget.FrameLayout
import android.widget.Magnifier
import com.android.launcher3.R
import com.android.launcher3.util.Executors.MAIN_EXECUTOR
import com.android.launcher3.util.Executors.UI_HELPER_EXECUTOR
import com.android.quickstep.task.select.data.RecognizedWord
import com.android.quickstep.util.TaskCornerRadius
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class SelectOverlayView(
    context: Context,
    private val callbacks: Callbacks,
) : FrameLayout(context) {

    interface Callbacks {
        fun onLinePrioritized(lineIndex: Int)
        fun isLensAvailable(): Boolean
        fun onLensImage(cropRect: Rect)
        fun onSaveImage(cropRect: Rect)
        fun onCopyImage(cropRect: Rect)
        fun onShareImage(cropRect: Rect)
    }

    private val isNightMode =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    private val accentColor = themeColor(
        android.R.color.system_accent1_600,
        android.R.color.system_accent1_200,
    )
    private val onAccentColor = themeColor(
        android.R.color.system_neutral1_0,
        android.R.color.system_accent1_900,
    )
    private val badgeSurfaceColor = themeColor(
        android.R.color.system_neutral1_50,
        android.R.color.system_neutral1_900,
    )
    private val badgeOnSurfaceColor = themeColor(
        android.R.color.system_neutral1_900,
        android.R.color.system_neutral1_100,
    )
    private val cardCornerRadius = TaskCornerRadius.get(context)
    private val paragraphRadius = dp(8f)
    private val paragraphPad = dp(3f)
    private val selectionRadius = dp(4f)
    private val selectionPadX = dp(1.5f)
    private val selectionPadY = dp(1f)
    private val imageBoxRadius = dp(10f)
    private val hitSlop = dp(8f)
    private val handleTouchMinSize = dp(44f)
    private val fallbackHandleRadius = dp(10f)
    private val badgeRadius = dp(13f)
    private val badgeInset = dp(8f)
    private val badgeIconHalf = dp(7.5f).roundToInt()

    private val scrimPaint = fillPaint(Color.argb(SCRIM_ALPHA, 0, 0, 0))
    private val paragraphFillPaint = fillPaint(Color.argb(PARAGRAPH_FILL_ALPHA, 255, 255, 255))
    private val imageFillPaint = fillPaint(Color.argb(18, 255, 255, 255))
    private val imageStrokePaint = strokePaint(Color.argb(185, 255, 255, 255), dp(1.5f))
    private val imageSelectedFillPaint = fillPaint(withAlpha(accentColor, 48))
    private val selectedFillPaint = fillPaint(withAlpha(accentColor, SELECTION_FILL_ALPHA))
    private val selectedStrokePaint = strokePaint(withAlpha(accentColor, 235), dp(2f))
    private val handleFallbackPaint = fillPaint(accentColor)
    private val badgeBgPaint = fillPaint(withAlpha(badgeSurfaceColor, BADGE_ALPHA))
    private val imageBadgeDrawable: Drawable? =
        context.getDrawable(R.drawable.ic_select_image)?.mutate()
    private val leftHandleDrawable: Drawable? =
        loadSystemHandle(android.R.attr.textSelectHandleLeft)
    private val rightHandleDrawable: Drawable? =
        loadSystemHandle(android.R.attr.textSelectHandleRight)

    private val thumbnailMatrix = Matrix()
    private val lines = ArrayList<LineEntry>()
    private val paragraphBlocks = ArrayList<RectF>()
    private val items = ArrayList<WordItem>()
    private val selectionHighlightRects = ArrayList<RectF>()
    private val leftHandleBounds = RectF()
    private val rightHandleBounds = RectF()

    private var selectionStart = -1
    private var selectionEnd = -1
    private var pendingTapLineId = -1
    private var pendingTapX = 0f
    private var pendingTapY = 0f

    private val imageViewBoxes = ArrayList<RectF>()
    private val imageBitmapBoxes = ArrayList<Rect>()
    private var selectedImageIndex = -1

    private var isProcessing = false
    private var activeHandle = HANDLE_NONE
    private var handleTouchOffsetY = 0f
    private var dragAnchor = -1
    private var lastDragRangeStart = -1
    private var lastDragRangeEnd = -1
    private var magnifier: Magnifier? = null
    private var scanAnimator: ValueAnimator? = null
    private var revealAnimator: ValueAnimator? = null
    private var revealAlpha = 1f

    private var actionMode: ActionMode? = null
    private var isFinishingActionMode = false
    private val classifyToken = AtomicInteger(0)
    private var smartActions: List<RemoteAction> = emptyList()
    private var processTextActivities: List<ResolveInfo> = emptyList()

    private val actionModeCallback = object : ActionMode.Callback2() {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean = true

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
            menu.clear()
            if (selectedImageIndex >= 0) {
                populateImageMenu(menu)
            } else if (hasTextSelection()) {
                populateTextMenu(menu)
            }
            return true
        }

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            val handled = when (item.itemId) {
                ID_LENS -> {
                    lensImageSelection()
                    true
                }
                ID_SAVE -> {
                    saveImageSelection()
                    true
                }
                ID_COPY -> {
                    copySelection()
                    true
                }
                ID_SHARE -> {
                    shareSelection()
                    true
                }
                ID_SELECT_ALL -> {
                    selectAll()
                    true
                }
                else -> handleDynamicMenuItem(item.itemId)
            }
            if (handled && item.itemId != ID_SELECT_ALL) {
                clearSelection()
            }
            return handled
        }

        override fun onDestroyActionMode(mode: ActionMode) {
            if (actionMode === mode) {
                actionMode = null
            }
            // Keep selection when hiding the toolbar programmatically (e.g. during handle drag).
            if (!isFinishingActionMode) {
                clearSelectionStateOnly()
            }
        }

        override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
            val bounds = selectedContentBounds()
            if (bounds != null) {
                bounds.round(outRect)
            } else {
                outRect.set(0, 0, view.width, view.height)
            }
        }
    }

    init {
        setWillNotDraw(false)
        isClickable = true
        isFocusable = true
        isFocusableInTouchMode = true
        clipChildren = false
        clipToPadding = false
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, cardCornerRadius)
            }
        }
        clipToOutline = true
    }

    fun setProcessing(processing: Boolean) {
        isProcessing = processing
        if (processing) {
            stopRevealAnimation()
            lines.clear()
            paragraphBlocks.clear()
            items.clear()
            imageViewBoxes.clear()
            imageBitmapBoxes.clear()
            clearSelection()
            startScanPulse()
        } else {
            stopScanPulse()
        }
        invalidate()
    }

    fun setDetectedBoxes(textBoxes: List<Rect>, imageBoxes: List<Rect>, matrix: Matrix?) {
        isProcessing = false
        stopScanPulse()
        clearSelection()
        lines.clear()
        paragraphBlocks.clear()
        items.clear()
        imageViewBoxes.clear()
        imageBitmapBoxes.clear()

        thumbnailMatrix.set(matrix ?: Matrix.IDENTITY_MATRIX)
        for (i in textBoxes.indices) {
            val mapped = RectF(textBoxes[i]).also(thumbnailMatrix::mapRect)
            lines.add(LineEntry(lineId = i, viewRect = mapped))
        }
        for (box in imageBoxes) {
            imageBitmapBoxes.add(Rect(box))
            imageViewBoxes.add(RectF(box).also(thumbnailMatrix::mapRect))
        }
        rebuildLayout(updatedLineId = -1)
        startRevealAnimation()
        requestFocus()
    }

    fun onLineRecognized(lineIndex: Int, recognizedWords: List<@JvmSuppressWildcards RecognizedWord>) {
        val entry = lines.getOrNull(lineIndex) ?: return
        entry.recognized = true
        entry.words.clear()
        for (word in recognizedWords) {
            val text = word.text
            val bounds = word.bounds
            if (text.isNullOrBlank() || bounds == null) continue
            val mapped = RectF(bounds).also(thumbnailMatrix::mapRect)
            entry.words.add(
                WordItem(
                    lineId = lineIndex,
                    rowId = -1,
                    viewRect = mapped,
                    text = text,
                )
            )
        }
        rebuildLayout(updatedLineId = lineIndex)
        if (hasTextSelection()) {
            refreshTextClassification()
            if (activeHandle == HANDLE_NONE && dragAnchor < 0) {
                showOrUpdateActionMode()
            }
        } else if (selectedImageIndex < 0) {
            finishActionMode()
        }
        invalidate()
    }

    fun selectAll() {
        if (items.isEmpty()) return
        selectedImageIndex = -1
        pendingTapLineId = -1
        setSelectionRange(0, items.lastIndex)
        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        refreshTextClassification()
        showOrUpdateActionMode()
        invalidate()
    }

    fun hasDetectedTextBoxes(): Boolean = items.isNotEmpty()

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && hasActiveSelection()) {
            if (event.action == KeyEvent.ACTION_UP) {
                clearSelection()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDetachedFromWindow() {
        stopScanPulse()
        stopRevealAnimation()
        dismissMagnifier()
        finishActionMode()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (isProcessing || hasDetectedBoxes()) {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
        }
        val alphaFactor = revealAlpha.coerceIn(0f, 1f)

        for (i in imageViewBoxes.indices) {
            val rect = imageViewBoxes[i]
            val selected = selectedImageIndex == i
            val fill = if (selected) imageSelectedFillPaint else imageFillPaint
            val stroke = if (selected) selectedStrokePaint else imageStrokePaint
            drawScaledAlphaRoundRect(canvas, rect, imageBoxRadius, fill, alphaFactor)
            drawScaledAlphaRoundRect(canvas, rect, imageBoxRadius, stroke, alphaFactor)
            drawImageBadge(canvas, rect, selected, alphaFactor)
        }

        // Pixel-style borderless soft tint grouped by paragraph block.
        for (block in paragraphBlocks) {
            drawScaledAlphaRoundRect(canvas, block, paragraphRadius, paragraphFillPaint, alphaFactor)
        }

        // Continuous native-style per-row selection highlight + system teardrop handles.
        if (hasTextSelection()) {
            for (highlight in selectionHighlightRects) {
                drawScaledAlphaRoundRect(
                    canvas,
                    highlight,
                    selectionRadius,
                    selectedFillPaint,
                    alphaFactor,
                )
            }
            drawSelectionHandle(canvas, leftHandleDrawable, leftHandleBounds, alphaFactor)
            drawSelectionHandle(canvas, rightHandleDrawable, rightHandleBounds, alphaFactor)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isProcessing) return true

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> handleTouchDown(event.x, event.y)
            MotionEvent.ACTION_MOVE -> handleTouchMove(event.x, event.y)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> handleTouchEnd()
        }
        return true
    }

    private fun handleTouchDown(x: Float, y: Float) {
        if (hasTextSelection()) {
            val hitHandle = hitTestHandle(x, y)
            if (hitHandle != HANDLE_NONE) {
                activeHandle = hitHandle
                dragAnchor = -1
                pendingTapLineId = -1
                val anchorItem = if (hitHandle == HANDLE_START) {
                    items[selectionStart]
                } else {
                    items[selectionEnd]
                }
                handleTouchOffsetY = y - anchorItem.viewRect.centerY()
                parent?.requestDisallowInterceptTouchEvent(true)
                finishActionMode()
                performHapticFeedback(HapticFeedbackConstants.TEXT_HANDLE_MOVE)
                updateMagnifierForActiveHandle()
                return
            }
        }

        activeHandle = HANDLE_NONE
        val textHit = findItemAt(x, y)
        if (textHit >= 0) {
            selectedImageIndex = -1
            if (selectionStart == textHit && selectionEnd == textHit) {
                clearSelection()
                return
            }
            val item = items[textHit]
            if (item.text == null) {
                pendingTapLineId = item.lineId
                pendingTapX = x
                pendingTapY = y
            } else {
                pendingTapLineId = -1
            }
            dragAnchor = textHit
            lastDragRangeStart = textHit
            lastDragRangeEnd = textHit
            parent?.requestDisallowInterceptTouchEvent(true)
            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            setSelectionRange(textHit, textHit)
            finishActionMode()
            invalidate()
            return
        }

        dragAnchor = -1
        pendingTapLineId = -1
        val imageHit = findImageBoxAt(x, y)
        if (imageHit >= 0) {
            if (selectedImageIndex == imageHit) {
                clearSelection()
                return
            }
            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            classifyToken.incrementAndGet()
            smartActions = emptyList()
            clearTextSelectionStateOnly()
            selectedImageIndex = imageHit
            showOrUpdateActionMode()
            invalidate()
            return
        }

        clearSelection()
    }

    private fun handleTouchMove(x: Float, y: Float) {
        if (activeHandle != HANDLE_NONE && hasTextSelection()) {
            val targetY = y - handleTouchOffsetY
            val nearest = findNearestItem(x, targetY)
            if (nearest >= 0) {
                var newStart = selectionStart
                var newEnd = selectionEnd
                if (activeHandle == HANDLE_START) {
                    newStart = nearest
                } else {
                    newEnd = nearest
                }
                if (newStart > newEnd) {
                    val tmp = newStart
                    newStart = newEnd
                    newEnd = tmp
                    activeHandle = if (activeHandle == HANDLE_START) HANDLE_END else HANDLE_START
                }
                if (newStart != selectionStart || newEnd != selectionEnd) {
                    performHapticFeedback(HapticFeedbackConstants.TEXT_HANDLE_MOVE)
                    setSelectionRange(newStart, newEnd)
                    invalidate()
                }
            }
            updateMagnifierForActiveHandle()
            return
        }

        if (dragAnchor < 0) return
        val hit = findItemAt(x, y)
        if (hit < 0) return
        val start = min(dragAnchor, hit)
        val end = max(dragAnchor, hit)
        if (start != lastDragRangeStart || end != lastDragRangeEnd) {
            pendingTapLineId = -1
            lastDragRangeStart = start
            lastDragRangeEnd = end
            performHapticFeedback(HapticFeedbackConstants.TEXT_HANDLE_MOVE)
            setSelectionRange(start, end)
            finishActionMode()
            invalidate()
        }
    }

    private fun handleTouchEnd() {
        val wasDraggingText = activeHandle != HANDLE_NONE || dragAnchor >= 0
        activeHandle = HANDLE_NONE
        dragAnchor = -1
        lastDragRangeStart = -1
        lastDragRangeEnd = -1
        dismissMagnifier()
        parent?.requestDisallowInterceptTouchEvent(false)
        if (wasDraggingText && hasTextSelection()) {
            refreshTextClassification()
            showOrUpdateActionMode()
        }
    }

    private fun rebuildLayout(updatedLineId: Int) {
        val prevStart = items.getOrNull(selectionStart)
        val prevEnd = items.getOrNull(selectionEnd)
        val prevAnchor = items.getOrNull(dragAnchor)
        val hadSelection = hasTextSelection()

        val activeLines = lines.filter { !it.recognized || it.words.isNotEmpty() }
        val blocks = buildParagraphBlocks(activeLines)

        paragraphBlocks.clear()
        items.clear()

        var nextRowId = 0
        for (block in blocks) {
            val padded = RectF(
                max(0f, block.rect.left - paragraphPad),
                max(0f, block.rect.top - paragraphPad),
                if (width > 0) min(width.toFloat(), block.rect.right + paragraphPad) else block.rect.right + paragraphPad,
                if (height > 0) min(height.toFloat(), block.rect.bottom + paragraphPad) else block.rect.bottom + paragraphPad,
            )
            paragraphBlocks.add(padded)

            for (row in block.rows) {
                val rowId = nextRowId++
                for (line in row.lines) {
                    if (line.recognized) {
                        for (word in line.words) {
                            items.add(word.copy(rowId = rowId))
                        }
                    } else {
                        items.add(
                            WordItem(
                                lineId = line.lineId,
                                rowId = rowId,
                                viewRect = line.viewRect,
                                text = null,
                            )
                        )
                    }
                }
            }
        }

        if (hadSelection) {
            restoreSelectionAfterRebuild(prevStart, prevEnd, prevAnchor, updatedLineId)
        } else {
            clearTextSelectionStateOnly()
        }
    }

    private fun restoreSelectionAfterRebuild(
        prevStart: WordItem?,
        prevEnd: WordItem?,
        prevAnchor: WordItem?,
        updatedLineId: Int,
    ) {
        if (items.isEmpty()) {
            clearTextSelectionStateOnly()
            return
        }

        // If the user tapped a placeholder line before it split into words, snap to the tapped word.
        if (pendingTapLineId >= 0 && pendingTapLineId == updatedLineId) {
            pendingTapLineId = -1
            val snapped = findClosestWordInLine(updatedLineId, pendingTapX)
            if (snapped >= 0) {
                setSelectionRange(snapped, snapped)
                if (dragAnchor >= 0) dragAnchor = snapped
            } else {
                clearTextSelectionStateOnly()
            }
            return
        }

        val newStart = findMappedIndex(prevStart, updatedLineId, preferFirst = true)
        val newEnd = findMappedIndex(prevEnd, updatedLineId, preferFirst = false)
        if (newStart >= 0 && newEnd >= 0) {
            setSelectionRange(min(newStart, newEnd), max(newStart, newEnd))
            if (prevAnchor != null) {
                dragAnchor = findMappedIndex(prevAnchor, updatedLineId, preferFirst = true)
            }
        } else if (newStart >= 0) {
            setSelectionRange(newStart, newStart)
        } else if (newEnd >= 0) {
            setSelectionRange(newEnd, newEnd)
        } else {
            clearTextSelectionStateOnly()
        }
    }

    private fun findClosestWordInLine(lineId: Int, x: Float): Int {
        var bestIdx = -1
        var bestDist = Float.MAX_VALUE
        for (i in items.indices) {
            val item = items[i]
            if (item.lineId != lineId) continue
            val dx = when {
                x < item.viewRect.left -> item.viewRect.left - x
                x > item.viewRect.right -> x - item.viewRect.right
                else -> 0f
            }
            if (dx < bestDist) {
                bestDist = dx
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun findMappedIndex(
        oldItem: WordItem?,
        updatedLineId: Int,
        preferFirst: Boolean,
    ): Int {
        if (oldItem == null) return -1
        if (oldItem.lineId == updatedLineId) {
            return if (preferFirst) {
                items.indexOfFirst { it.lineId == updatedLineId }
            } else {
                items.indexOfLast { it.lineId == updatedLineId }
            }
        }
        val exact = items.indexOfFirst {
            it.lineId == oldItem.lineId &&
                it.text == oldItem.text &&
                it.viewRect == oldItem.viewRect
        }
        if (exact >= 0) return exact
        return if (preferFirst) {
            items.indexOfFirst { it.lineId == oldItem.lineId }
        } else {
            items.indexOfLast { it.lineId == oldItem.lineId }
        }
    }

    private fun buildParagraphBlocks(activeLines: List<LineEntry>): List<ParagraphBlock> {
        if (activeLines.isEmpty()) return emptyList()
        val n = activeLines.size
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
            val r1 = activeLines[i].effectiveRect()
            val h1 = r1.height()
            val cy1 = r1.centerY()
            for (j in i + 1 until n) {
                val r2 = activeLines[j].effectiveRect()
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

        val rowGroups = LinkedHashMap<Int, MutableList<LineEntry>>()
        for (i in 0 until n) {
            rowGroups.getOrPut(find(i)) { ArrayList() }.add(activeLines[i])
        }

        val rows = ArrayList<VisualRow>(rowGroups.size)
        for (members in rowGroups.values) {
            members.sortBy { it.effectiveRect().left }
            val rowRect = RectF(members[0].effectiveRect())
            var hSum = members[0].effectiveRect().height()
            for (k in 1 until members.size) {
                val r = members[k].effectiveRect()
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
                if (collidesWithOtherContent(candUnion, ri, blk.rowIndices, rows)) continue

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
    ): Boolean {
        for (i in allRows.indices) {
            if (i == addingRowIndex || i in blockRowIndices) continue
            if (RectF.intersects(candidate, allRows[i].rect)) return true
        }
        for (imgRect in imageViewBoxes) {
            if (RectF.intersects(candidate, imgRect)) return true
        }
        return false
    }

    private fun setSelectionRange(start: Int, end: Int) {
        if (items.isEmpty()) {
            clearTextSelectionStateOnly()
            return
        }
        selectionStart = start.coerceIn(0, items.lastIndex)
        selectionEnd = end.coerceIn(selectionStart, items.lastIndex)

        for (i in selectionStart..selectionEnd) {
            val item = items[i]
            if (item.text == null) {
                callbacks.onLinePrioritized(item.lineId)
            }
        }
        rebuildSelectionVisuals()
    }

    private fun rebuildSelectionVisuals() {
        selectionHighlightRects.clear()
        leftHandleBounds.setEmpty()
        rightHandleBounds.setEmpty()
        if (!hasTextSelection()) return

        var currentRowId = -1
        var currentRect: RectF? = null
        for (i in selectionStart..selectionEnd) {
            val item = items[i]
            if (currentRect != null && item.rowId == currentRowId) {
                currentRect.union(item.viewRect)
            } else {
                currentRect?.let { finalizeHighlightRect(it) }
                currentRowId = item.rowId
                currentRect = RectF(item.viewRect)
            }
        }
        currentRect?.let { finalizeHighlightRect(it) }

        val firstRect = items[selectionStart].viewRect
        val lastRect = items[selectionEnd].viewRect
        computeHandleBounds(
            drawable = leftHandleDrawable,
            anchorX = firstRect.left,
            anchorY = firstRect.bottom,
            isStart = true,
            outRect = leftHandleBounds,
        )
        computeHandleBounds(
            drawable = rightHandleDrawable,
            anchorX = lastRect.right,
            anchorY = lastRect.bottom,
            isStart = false,
            outRect = rightHandleBounds,
        )
    }

    private fun finalizeHighlightRect(rect: RectF) {
        rect.inset(-selectionPadX, -selectionPadY)
        selectionHighlightRects.add(rect)
    }

    private fun computeHandleBounds(
        drawable: Drawable?,
        anchorX: Float,
        anchorY: Float,
        isStart: Boolean,
        outRect: RectF,
    ) {
        val w = (drawable?.intrinsicWidth?.takeIf { it > 0 } ?: (fallbackHandleRadius * 2f).roundToInt()).toFloat()
        val h = (drawable?.intrinsicHeight?.takeIf { it > 0 } ?: (fallbackHandleRadius * 2f).roundToInt()).toFloat()
        // Matches AOSP Editor.SelectionHandleView.getHotspotX for LTR handles.
        val hotspotX = if (isStart) w * 0.75f else w * 0.25f
        val rawLeft = anchorX - hotspotX
        val left = if (width > 0) rawLeft.coerceIn(0f, max(0f, width - w)) else rawLeft
        val top = if (height > 0) anchorY.coerceIn(0f, max(0f, height - h)) else anchorY
        outRect.set(left, top, left + w, top + h)
    }

    private fun drawSelectionHandle(
        canvas: Canvas,
        drawable: Drawable?,
        bounds: RectF,
        alphaFactor: Float,
    ) {
        if (bounds.isEmpty) return
        val alpha = (255 * alphaFactor).roundToInt().coerceIn(0, 255)
        if (drawable != null) {
            drawable.alpha = alpha
            drawable.setBounds(
                bounds.left.roundToInt(),
                bounds.top.roundToInt(),
                bounds.right.roundToInt(),
                bounds.bottom.roundToInt(),
            )
            drawable.draw(canvas)
        } else {
            val origAlpha = handleFallbackPaint.alpha
            handleFallbackPaint.alpha = alpha
            canvas.drawCircle(bounds.centerX(), bounds.centerY(), fallbackHandleRadius, handleFallbackPaint)
            handleFallbackPaint.alpha = origAlpha
        }
    }

    private fun hitTestHandle(x: Float, y: Float): Int {
        val dLeft = handleHitDistance(leftHandleBounds, x, y)
        val dRight = handleHitDistance(rightHandleBounds, x, y)
        return when {
            dLeft == Float.MAX_VALUE && dRight == Float.MAX_VALUE -> HANDLE_NONE
            dLeft <= dRight -> HANDLE_START
            else -> HANDLE_END
        }
    }

    private fun handleHitDistance(bounds: RectF, x: Float, y: Float): Float {
        if (bounds.isEmpty) return Float.MAX_VALUE
        val halfW = max(bounds.width() * 0.5f, handleTouchMinSize * 0.5f)
        val halfH = max(bounds.height() * 0.5f, handleTouchMinSize * 0.5f)
        val cx = bounds.centerX()
        val cy = bounds.centerY()
        if (abs(x - cx) > halfW || abs(y - cy) > halfH) return Float.MAX_VALUE
        return hypot(x - cx, y - cy)
    }

    private fun updateMagnifierForActiveHandle() {
        if (!isAttachedToWindow || !hasTextSelection()) return
        val targetRect = if (activeHandle == HANDLE_START) {
            items[selectionStart].viewRect
        } else {
            items[selectionEnd].viewRect
        }
        val magX = (if (activeHandle == HANDLE_START) targetRect.left else targetRect.right)
            .coerceIn(0f, max(0f, width.toFloat()))
        val magY = targetRect.centerY().coerceIn(0f, max(0f, height.toFloat()))
        val mag = magnifier ?: Magnifier.Builder(this).build().also { magnifier = it }
        mag.show(magX, magY)
    }

    private fun dismissMagnifier() {
        magnifier?.dismiss()
    }

    private fun populateImageMenu(menu: Menu) {
        var order = 0
        if (callbacks.isLensAvailable()) {
            menu.add(Menu.NONE, ID_LENS, order++, R.string.action_lens)
                .setIcon(R.drawable.ic_lens)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        menu.add(Menu.NONE, ID_COPY, order++, android.R.string.copy)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        menu.add(Menu.NONE, ID_SHARE, order++, R.string.action_share)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        menu.add(Menu.NONE, ID_SAVE, order++, R.string.action_save)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
    }

    private fun populateTextMenu(menu: Menu) {
        val hasText = selectedText().isNotBlank()
        var order = 0

        if (hasText) {
            for (i in smartActions.indices) {
                val action = smartActions[i]
                menu.add(Menu.NONE, ID_SMART_BASE + i, order++, action.title)
                    .setIcon(action.icon.loadDrawable(context))
                    .setShowAsAction(
                        if (i == 0) MenuItem.SHOW_AS_ACTION_ALWAYS
                        else MenuItem.SHOW_AS_ACTION_IF_ROOM
                    )
            }
        }

        menu.add(Menu.NONE, ID_COPY, order++, android.R.string.copy)
            .setEnabled(hasText)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        menu.add(Menu.NONE, ID_SHARE, order++, R.string.action_share)
            .setEnabled(hasText)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)

        val selectedCount = if (hasTextSelection()) selectionEnd - selectionStart + 1 else 0
        if (selectedCount < items.size) {
            menu.add(Menu.NONE, ID_SELECT_ALL, order++, android.R.string.selectAll)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        }

        if (hasText) {
            processTextActivities = queryProcessTextActivities()
            val pm = context.packageManager
            for (i in processTextActivities.indices) {
                val ri = processTextActivities[i]
                menu.add(Menu.NONE, ID_PROCESS_TEXT_BASE + i, order++, ri.loadLabel(pm))
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
            }
        }
    }

    private fun handleDynamicMenuItem(itemId: Int): Boolean {
        if (itemId in ID_SMART_BASE until ID_PROCESS_TEXT_BASE) {
            val action = smartActions.getOrNull(itemId - ID_SMART_BASE) ?: return false
            try {
                action.actionIntent.send()
            } catch (e: PendingIntent.CanceledException) {
                Log.w(TAG, "Smart action intent canceled", e)
            }
            return true
        }
        if (itemId >= ID_PROCESS_TEXT_BASE) {
            val ri = processTextActivities.getOrNull(itemId - ID_PROCESS_TEXT_BASE) ?: return false
            val text = selectedText()
            if (text.isBlank()) return false
            val intent = Intent(Intent.ACTION_PROCESS_TEXT).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_PROCESS_TEXT, text)
                putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
                setClassName(ri.activityInfo.packageName, ri.activityInfo.name)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(intent)
            } catch (e: ActivityNotFoundException) {
                Log.w(TAG, "Unable to launch process text activity", e)
            }
            return true
        }
        return false
    }

    private fun refreshTextClassification() {
        val text = selectedText()
        val token = classifyToken.incrementAndGet()
        if (text.isBlank()) {
            smartActions = emptyList()
            return
        }
        val appContext = context.applicationContext
        UI_HELPER_EXECUTOR.execute {
            val actions = try {
                val tcm = appContext.getSystemService(TextClassificationManager::class.java)
                val classifier = tcm?.textClassifier
                if (classifier != null && classifier !== TextClassifier.NO_OP) {
                    classifier.classifyText(text, 0, text.length, null).actions
                } else {
                    emptyList()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Text classification failed", e)
                emptyList()
            }
            MAIN_EXECUTOR.execute {
                if (classifyToken.get() != token || selectedImageIndex >= 0 || !hasTextSelection()) {
                    return@execute
                }
                smartActions = actions
                actionMode?.invalidate()
            }
        }
    }

    private fun queryProcessTextActivities(): List<ResolveInfo> {
        val intent = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain")
        return context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
    }

    private fun showOrUpdateActionMode() {
        if (selectedContentBounds() == null) {
            finishActionMode()
            return
        }
        val current = actionMode
        if (current != null) {
            current.invalidate()
            current.invalidateContentRect()
        } else {
            actionMode = startActionMode(actionModeCallback, ActionMode.TYPE_FLOATING)
        }
    }

    private fun finishActionMode() {
        val current = actionMode ?: return
        isFinishingActionMode = true
        try {
            current.finish()
        } finally {
            isFinishingActionMode = false
            actionMode = null
        }
    }

    private fun clearSelection() {
        clearSelectionStateOnly()
        finishActionMode()
    }

    private fun clearSelectionStateOnly() {
        classifyToken.incrementAndGet()
        smartActions = emptyList()
        clearTextSelectionStateOnly()
        selectedImageIndex = -1
        invalidate()
    }

    private fun clearTextSelectionStateOnly() {
        selectionStart = -1
        selectionEnd = -1
        pendingTapLineId = -1
        activeHandle = HANDLE_NONE
        dragAnchor = -1
        selectionHighlightRects.clear()
        leftHandleBounds.setEmpty()
        rightHandleBounds.setEmpty()
        dismissMagnifier()
    }

    private fun hasDetectedBoxes(): Boolean = items.isNotEmpty() || imageViewBoxes.isNotEmpty()

    private fun hasTextSelection(): Boolean =
        selectionStart in items.indices && selectionEnd in selectionStart..items.lastIndex

    private fun hasActiveSelection(): Boolean = selectedImageIndex >= 0 || hasTextSelection()

    private fun findItemAt(x: Float, y: Float): Int {
        var exactIdx = -1
        var exactDist = Float.MAX_VALUE
        var nearIdx = -1
        var nearDist = Float.MAX_VALUE

        for (i in items.indices) {
            val rect = items[i].viewRect
            if (x in rect.left..rect.right && y in rect.top..rect.bottom) {
                val d = hypot(x - rect.centerX(), y - rect.centerY())
                if (d < exactDist) {
                    exactDist = d
                    exactIdx = i
                }
            } else if (x in (rect.left - hitSlop)..(rect.right + hitSlop) &&
                y in (rect.top - hitSlop)..(rect.bottom + hitSlop)
            ) {
                val dx = when {
                    x < rect.left -> rect.left - x
                    x > rect.right -> x - rect.right
                    else -> 0f
                }
                val dy = when {
                    y < rect.top -> rect.top - y
                    y > rect.bottom -> y - rect.bottom
                    else -> 0f
                }
                val d = hypot(dx, dy)
                if (d < nearDist) {
                    nearDist = d
                    nearIdx = i
                }
            }
        }
        return if (exactIdx >= 0) exactIdx else nearIdx
    }

    private fun findNearestItem(x: Float, y: Float): Int {
        if (items.isEmpty()) return -1
        var bestIdx = -1
        var bestScore = Float.MAX_VALUE

        for (i in items.indices) {
            val rect = items[i].viewRect
            val dx = when {
                x < rect.left -> rect.left - x
                x > rect.right -> x - rect.right
                else -> 0f
            }
            val dy = when {
                y < rect.top -> rect.top - y
                y > rect.bottom -> y - rect.bottom
                else -> 0f
            }
            // Heavily weight vertical distance so horizontal handle dragging stays on the row.
            val score = dy * 3f + dx
            if (score < bestScore) {
                bestScore = score
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun findImageBoxAt(x: Float, y: Float): Int {
        var bestIdx = -1
        var bestArea = Float.MAX_VALUE
        for (i in imageViewBoxes.indices) {
            val rect = imageViewBoxes[i]
            if (x in rect.left..rect.right && y in rect.top..rect.bottom) {
                val area = rect.width() * rect.height()
                if (area < bestArea) {
                    bestArea = area
                    bestIdx = i
                }
            }
        }
        return bestIdx
    }

    private fun drawScaledAlphaRoundRect(
        canvas: Canvas,
        rect: RectF,
        radius: Float,
        paint: Paint,
        alphaFactor: Float,
    ) {
        val origAlpha = paint.alpha
        paint.alpha = (origAlpha * alphaFactor).roundToInt().coerceIn(0, 255)
        canvas.drawRoundRect(rect, radius, radius, paint)
        paint.alpha = origAlpha
    }

    private fun drawImageBadge(canvas: Canvas, rect: RectF, selected: Boolean, alphaFactor: Float) {
        if (rect.width() < badgeRadius * 3f || rect.height() < badgeRadius * 3f) return
        val cx = rect.right - badgeInset - badgeRadius
        val cy = rect.bottom - badgeInset - badgeRadius
        val baseBgColor = if (selected) accentColor else badgeSurfaceColor
        val baseBgAlpha = if (selected) BADGE_SELECTED_ALPHA else BADGE_ALPHA
        badgeBgPaint.color = withAlpha(baseBgColor, (baseBgAlpha * alphaFactor).roundToInt())
        canvas.drawCircle(cx, cy, badgeRadius, badgeBgPaint)

        val drawable = imageBadgeDrawable ?: return
        drawable.setTint(if (selected) onAccentColor else badgeOnSurfaceColor)
        drawable.alpha = (255 * alphaFactor).roundToInt().coerceIn(0, 255)
        drawable.setBounds(
            cx.roundToInt() - badgeIconHalf,
            cy.roundToInt() - badgeIconHalf,
            cx.roundToInt() + badgeIconHalf,
            cy.roundToInt() + badgeIconHalf,
        )
        drawable.draw(canvas)
    }

    private fun selectedContentBounds(): RectF? {
        if (selectedImageIndex >= 0) {
            return imageViewBoxes.getOrNull(selectedImageIndex)
        }
        if (!hasTextSelection()) return null
        val union = RectF()
        for (rect in selectionHighlightRects) {
            union.union(rect)
        }
        if (!leftHandleBounds.isEmpty) union.union(leftHandleBounds)
        if (!rightHandleBounds.isEmpty) union.union(rightHandleBounds)
        return if (union.isEmpty) null else union
    }

    private fun selectedImageRect(): Rect? =
        imageBitmapBoxes.getOrNull(selectedImageIndex)?.let(::Rect)

    private fun selectedText(): String {
        if (!hasTextSelection()) return ""
        val sb = StringBuilder()
        var prevRowId = -1
        for (i in selectionStart..selectionEnd) {
            val item = items[i]
            val text = item.text
            if (text.isNullOrBlank()) continue
            if (sb.isNotEmpty()) {
                sb.append(if (item.rowId == prevRowId) ' ' else '\n')
            }
            sb.append(text)
            prevRowId = item.rowId
        }
        return sb.toString()
    }

    private fun lensImageSelection() {
        selectedImageRect()?.let(callbacks::onLensImage)
    }

    private fun saveImageSelection() {
        selectedImageRect()?.let(callbacks::onSaveImage)
    }

    private fun copySelection() {
        selectedImageRect()?.let { rect ->
            callbacks.onCopyImage(rect)
            return
        }
        val text = selectedText()
        if (text.isBlank()) return
        context.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText("Overview Select", text))
    }

    private fun shareSelection() {
        selectedImageRect()?.let { rect ->
            callbacks.onShareImage(rect)
            return
        }
        val text = selectedText()
        if (text.isBlank()) return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        context.startActivity(Intent.createChooser(intent, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun startScanPulse() {
        stopScanPulse()
        scanAnimator = ValueAnimator.ofInt(SCAN_MIN_ALPHA, SCAN_MAX_ALPHA).apply {
            duration = SCAN_PULSE_DURATION_MS
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                scrimPaint.alpha = it.animatedValue as Int
                invalidate()
            }
            start()
        }
    }

    private fun stopScanPulse() {
        scanAnimator?.cancel()
        scanAnimator = null
        scrimPaint.alpha = SCRIM_ALPHA
    }

    private fun startRevealAnimation() {
        stopRevealAnimation()
        revealAlpha = 0f
        revealAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = REVEAL_DURATION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                revealAlpha = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopRevealAnimation() {
        revealAnimator?.cancel()
        revealAnimator = null
        revealAlpha = 1f
    }

    private fun loadSystemHandle(attr: Int): Drawable? {
        val tv = TypedValue()
        if (!context.theme.resolveAttribute(attr, tv, true) || tv.resourceId == 0) return null
        return context.getDrawable(tv.resourceId)?.mutate()?.apply {
            setTint(accentColor)
        }
    }

    private fun themeColor(lightRes: Int, darkRes: Int): Int =
        context.getColor(if (isNightMode) darkRes else lightRes)

    private fun fillPaint(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.FILL
    }

    private fun strokePaint(color: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = width
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    private class LineEntry(
        val lineId: Int,
        val viewRect: RectF,
        var recognized: Boolean = false,
        val words: MutableList<WordItem> = ArrayList(),
    ) {
        fun effectiveRect(): RectF {
            if (!recognized || words.isEmpty()) return viewRect
            val union = RectF(words[0].viewRect)
            for (i in 1 until words.size) {
                union.union(words[i].viewRect)
            }
            return union
        }
    }

    private data class WordItem(
        val lineId: Int,
        val rowId: Int,
        val viewRect: RectF,
        val text: String?,
    )

    private class VisualRow(
        val lines: MutableList<LineEntry>,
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

    companion object {
        private const val TAG = "SelectOverlayView"
        private const val SCRIM_ALPHA = 40
        private const val PARAGRAPH_FILL_ALPHA = 48
        private const val SELECTION_FILL_ALPHA = 105
        private const val SCAN_MIN_ALPHA = 28
        private const val SCAN_MAX_ALPHA = 72
        private const val BADGE_ALPHA = 220
        private const val BADGE_SELECTED_ALPHA = 240
        private const val SCAN_PULSE_DURATION_MS = 650L
        private const val REVEAL_DURATION_MS = 180L

        private const val HANDLE_NONE = 0
        private const val HANDLE_START = 1
        private const val HANDLE_END = 2

        private const val SAME_ROW_Y_RATIO = 0.45f
        private const val SAME_ROW_HEIGHT_RATIO = 1.45f
        private const val SAME_ROW_GAP_RATIO = 0.85f
        private const val PARAGRAPH_V_GAP_RATIO = 0.90f
        private const val PARAGRAPH_HEIGHT_RATIO = 1.55f
        private const val PARAGRAPH_LEFT_ALIGN_RATIO = 2.0f
        private const val PARAGRAPH_OVERLAP_RATIO = 0.65f

        private const val ID_LENS = android.R.id.textAssist
        private const val ID_SAVE = 1
        private const val ID_COPY = 2
        private const val ID_SHARE = 3
        private const val ID_SELECT_ALL = 4
        private const val ID_SMART_BASE = 100
        private const val ID_PROCESS_TEXT_BASE = 200
    }
}
