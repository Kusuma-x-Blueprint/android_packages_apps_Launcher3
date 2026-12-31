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

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.RectF
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.Magnifier
import com.android.quickstep.task.select.data.DetectedImage
import com.android.quickstep.task.select.data.RecognizedWord
import com.android.quickstep.task.select.domain.SelectLayoutBuilder
import com.android.quickstep.task.select.domain.SelectWord
import com.android.quickstep.util.TaskCornerRadius
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

class SelectOverlayView(
    context: Context,
    callbacks: Callbacks,
) : FrameLayout(context) {

    interface Callbacks {
        fun isLensAvailable(): Boolean
        fun onLensImage(cropRect: Rect)
        fun onSaveImage(cropRect: Rect)
        fun onCopyImage(cropRect: Rect)
        fun onShareImage(cropRect: Rect)
    }

    private val cardCornerRadius = TaskCornerRadius.get(context)
    private val hitSlop = dp(8f)
    private val handleTouchMinSize = dp(44f)
    private val renderer = SelectOverlayRenderer(this)
    private val actionModeController = SelectActionModeController(
        hostView = this,
        callbacks = callbacks,
        selection = object : SelectActionModeController.SelectionState {
            override fun hasTextSelection(): Boolean = this@SelectOverlayView.hasTextSelection()
            override fun selectedText(): String =
                SelectLayoutBuilder.joinSelectedText(words, selectionStart, selectionEnd)
            override fun selectedWordCount(): Int =
                if (this@SelectOverlayView.hasTextSelection()) selectionEnd - selectionStart + 1 else 0
            override fun totalWordCount(): Int = words.size
            override fun selectedImageRect(): Rect? =
                images.getOrNull(selectedImageIndex)?.bitmapBounds?.let(::Rect)
            override fun selectedContentBounds(): RectF? = computeSelectedContentBounds()
            override fun onSelectAll() = selectAll()
            override fun onSelectionDismissed() = clearSelectionStateOnly()
            override fun onClearSelection() = clearSelection()
        },
    )

    private var paragraphBlocks: List<RectF> = emptyList()
    private var words: List<SelectWord> = emptyList()
    private val selectionHighlights = ArrayList<RectF>()
    private val leftHandleBounds = RectF()
    private val rightHandleBounds = RectF()
    private var selectionStart = -1
    private var selectionEnd = -1

    private val images = ArrayList<SelectImage>()
    private var selectedImageIndex = -1

    private var isProcessing = false
    private var activeHandle = HANDLE_NONE
    private var handleTouchOffsetY = 0f
    private var dragAnchor = -1
    private var lastDragRangeStart = -1
    private var lastDragRangeEnd = -1
    private var magnifier: Magnifier? = null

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
            renderer.stopRevealAnimation()
            paragraphBlocks = emptyList()
            words = emptyList()
            images.clear()
            clearSelection()
            renderer.startScanPulse()
        } else {
            renderer.stopScanPulse()
        }
        invalidate()
    }

    fun setContent(
        recognizedWords: List<@JvmSuppressWildcards RecognizedWord>,
        detectedImages: List<@JvmSuppressWildcards DetectedImage>,
        matrix: Matrix?,
    ) {
        isProcessing = false
        renderer.stopScanPulse()
        clearSelection()
        images.clear()

        val mapMatrix = matrix ?: Matrix.IDENTITY_MATRIX
        val imageViewBoxes = ArrayList<RectF>(detectedImages.size)
        for (img in detectedImages) {
            val bounds = img.bounds ?: continue
            val viewRect = RectF(bounds).also(mapMatrix::mapRect)
            val maxR = min(viewRect.width(), viewRect.height()) * 0.5f
            val tl = mapMatrix.mapRadius(img.topLeftRadius).coerceIn(0f, maxR)
            val tr = mapMatrix.mapRadius(img.topRightRadius).coerceIn(0f, maxR)
            val br = mapMatrix.mapRadius(img.bottomRightRadius).coerceIn(0f, maxR)
            val bl = mapMatrix.mapRadius(img.bottomLeftRadius).coerceIn(0f, maxR)
            val hasRoundedCorner = tl >= 1f || tr >= 1f || br >= 1f || bl >= 1f
            val radii = if (hasRoundedCorner) {
                floatArrayOf(tl, tl, tr, tr, br, br, bl, bl)
            } else {
                val r = min(renderer.defaultImageRadius, maxR)
                floatArrayOf(r, r, r, r, r, r, r, r)
            }
            images.add(SelectImage(viewRect, Rect(bounds), radii))
            imageViewBoxes.add(viewRect)
        }

        val layout = SelectLayoutBuilder.build(
            recognizedWords = recognizedWords,
            imageBoxes = imageViewBoxes,
            matrix = mapMatrix,
            paragraphPad = renderer.paragraphPad,
            maxWidth = width.toFloat(),
            maxHeight = height.toFloat(),
        )
        paragraphBlocks = layout.paragraphBlocks
        words = layout.words
        renderer.startRevealAnimation()
        requestFocus()
    }

    fun selectAll() {
        if (words.isEmpty()) return
        selectedImageIndex = -1
        setSelectionRange(0, words.lastIndex)
        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        actionModeController.refreshTextClassification()
        actionModeController.showOrUpdate()
        invalidate()
    }

    fun hasDetectedTextBoxes(): Boolean = words.isNotEmpty()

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
        renderer.stopScanPulse()
        renderer.stopRevealAnimation()
        magnifier?.dismiss()
        actionModeController.hide()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        renderer.draw(
            canvas = canvas,
            width = width,
            height = height,
            showScrim = isProcessing || words.isNotEmpty() || images.isNotEmpty(),
            images = images,
            selectedImageIndex = selectedImageIndex,
            paragraphBlocks = paragraphBlocks,
            selectionHighlights = selectionHighlights,
            leftHandleBounds = leftHandleBounds,
            rightHandleBounds = rightHandleBounds,
        )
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
                val anchorWord = if (hitHandle == HANDLE_START) words[selectionStart] else words[selectionEnd]
                handleTouchOffsetY = y - anchorWord.bounds.centerY()
                parent?.requestDisallowInterceptTouchEvent(true)
                actionModeController.hide()
                performHapticFeedback(HapticFeedbackConstants.TEXT_HANDLE_MOVE)
                updateMagnifierForActiveHandle()
                return
            }
        }

        activeHandle = HANDLE_NONE
        val textHit = findWordAt(x, y)
        if (textHit >= 0) {
            selectedImageIndex = -1
            if (selectionStart == textHit && selectionEnd == textHit) {
                clearSelection()
                return
            }
            dragAnchor = textHit
            lastDragRangeStart = textHit
            lastDragRangeEnd = textHit
            parent?.requestDisallowInterceptTouchEvent(true)
            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            setSelectionRange(textHit, textHit)
            actionModeController.hide()
            invalidate()
            return
        }

        dragAnchor = -1
        val imageHit = findImageBoxAt(x, y)
        if (imageHit >= 0) {
            if (selectedImageIndex == imageHit) {
                clearSelection()
                return
            }
            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            actionModeController.clearSmartActions()
            clearTextSelectionStateOnly()
            selectedImageIndex = imageHit
            actionModeController.showOrUpdate()
            invalidate()
            return
        }

        clearSelection()
    }

    private fun handleTouchMove(x: Float, y: Float) {
        if (activeHandle != HANDLE_NONE && hasTextSelection()) {
            val nearest = findNearestWord(x, y - handleTouchOffsetY)
            if (nearest >= 0) {
                var newStart = selectionStart
                var newEnd = selectionEnd
                if (activeHandle == HANDLE_START) newStart = nearest else newEnd = nearest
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
        val hit = findWordAt(x, y)
        if (hit < 0) return
        val start = min(dragAnchor, hit)
        val end = max(dragAnchor, hit)
        if (start != lastDragRangeStart || end != lastDragRangeEnd) {
            lastDragRangeStart = start
            lastDragRangeEnd = end
            performHapticFeedback(HapticFeedbackConstants.TEXT_HANDLE_MOVE)
            setSelectionRange(start, end)
            actionModeController.hide()
            invalidate()
        }
    }

    private fun handleTouchEnd() {
        val wasDraggingText = activeHandle != HANDLE_NONE || dragAnchor >= 0
        activeHandle = HANDLE_NONE
        dragAnchor = -1
        lastDragRangeStart = -1
        lastDragRangeEnd = -1
        magnifier?.dismiss()
        parent?.requestDisallowInterceptTouchEvent(false)
        if (wasDraggingText && hasTextSelection()) {
            actionModeController.refreshTextClassification()
            actionModeController.showOrUpdate()
        }
    }

    private fun setSelectionRange(start: Int, end: Int) {
        if (words.isEmpty()) {
            clearTextSelectionStateOnly()
            return
        }
        selectionStart = start.coerceIn(0, words.lastIndex)
        selectionEnd = end.coerceIn(selectionStart, words.lastIndex)
        rebuildSelectionVisuals()
    }

    private fun rebuildSelectionVisuals() {
        selectionHighlights.clear()
        leftHandleBounds.setEmpty()
        rightHandleBounds.setEmpty()
        if (!hasTextSelection()) return

        var currentRowId = -1
        var currentRect: RectF? = null
        for (i in selectionStart..selectionEnd) {
            val word = words[i]
            if (currentRect != null && word.rowId == currentRowId) {
                currentRect.union(word.bounds)
            } else {
                currentRect?.let(::addHighlightRect)
                currentRowId = word.rowId
                currentRect = RectF(word.bounds)
            }
        }
        currentRect?.let(::addHighlightRect)

        val firstRect = words[selectionStart].bounds
        val lastRect = words[selectionEnd].bounds
        renderer.computeHandleBounds(
            isStart = true,
            anchorX = firstRect.left,
            anchorY = firstRect.bottom,
            maxWidth = width,
            maxHeight = height,
            outRect = leftHandleBounds,
        )
        renderer.computeHandleBounds(
            isStart = false,
            anchorX = lastRect.right,
            anchorY = lastRect.bottom,
            maxWidth = width,
            maxHeight = height,
            outRect = rightHandleBounds,
        )
    }

    private fun addHighlightRect(rect: RectF) {
        rect.inset(-renderer.selectionPadX, -renderer.selectionPadY)
        selectionHighlights.add(rect)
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
        val rect = if (activeHandle == HANDLE_START) words[selectionStart].bounds else words[selectionEnd].bounds
        val magX = (if (activeHandle == HANDLE_START) rect.left else rect.right)
            .coerceIn(0f, max(0f, width.toFloat()))
        val magY = rect.centerY().coerceIn(0f, max(0f, height.toFloat()))
        val mag = magnifier ?: Magnifier.Builder(this).build().also { magnifier = it }
        mag.show(magX, magY)
    }

    private fun findWordAt(x: Float, y: Float): Int {
        var exactIdx = -1
        var exactDist = Float.MAX_VALUE
        var nearIdx = -1
        var nearDist = Float.MAX_VALUE

        for (i in words.indices) {
            val rect = words[i].bounds
            if (x in rect.left..rect.right && y in rect.top..rect.bottom) {
                val d = hypot(x - rect.centerX(), y - rect.centerY())
                if (d < exactDist) {
                    exactDist = d
                    exactIdx = i
                }
            } else if (x in (rect.left - hitSlop)..(rect.right + hitSlop) &&
                y in (rect.top - hitSlop)..(rect.bottom + hitSlop)
            ) {
                val d = hypot(axisDistance(x, rect.left, rect.right), axisDistance(y, rect.top, rect.bottom))
                if (d < nearDist) {
                    nearDist = d
                    nearIdx = i
                }
            }
        }
        return if (exactIdx >= 0) exactIdx else nearIdx
    }

    private fun findNearestWord(x: Float, y: Float): Int {
        if (words.isEmpty()) return -1
        var bestIdx = -1
        var bestScore = Float.MAX_VALUE
        for (i in words.indices) {
            val rect = words[i].bounds
            // Weight vertical distance higher so horizontal handle dragging stays on the row.
            val score = axisDistance(y, rect.top, rect.bottom) * 3f + axisDistance(x, rect.left, rect.right)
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
        for (i in images.indices) {
            val rect = images[i].viewBounds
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

    private fun computeSelectedContentBounds(): RectF? {
        if (selectedImageIndex >= 0) {
            return images.getOrNull(selectedImageIndex)?.viewBounds
        }
        if (!hasTextSelection()) return null
        val union = RectF()
        for (rect in selectionHighlights) union.union(rect)
        if (!leftHandleBounds.isEmpty) union.union(leftHandleBounds)
        if (!rightHandleBounds.isEmpty) union.union(rightHandleBounds)
        return if (union.isEmpty) null else union
    }

    private fun clearSelection() {
        actionModeController.clearSmartActions()
        clearSelectionStateOnly()
        actionModeController.hide()
    }

    private fun clearSelectionStateOnly() {
        clearTextSelectionStateOnly()
        selectedImageIndex = -1
        invalidate()
    }

    private fun clearTextSelectionStateOnly() {
        selectionStart = -1
        selectionEnd = -1
        activeHandle = HANDLE_NONE
        dragAnchor = -1
        selectionHighlights.clear()
        leftHandleBounds.setEmpty()
        rightHandleBounds.setEmpty()
        magnifier?.dismiss()
    }

    private fun hasTextSelection(): Boolean =
        selectionStart in words.indices && selectionEnd in selectionStart..words.lastIndex

    private fun hasActiveSelection(): Boolean = selectedImageIndex >= 0 || hasTextSelection()

    private fun axisDistance(value: Float, minVal: Float, maxVal: Float): Float = when {
        value < minVal -> minVal - value
        value > maxVal -> value - maxVal
        else -> 0f
    }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    companion object {
        private const val HANDLE_NONE = 0
        private const val HANDLE_START = 1
        private const val HANDLE_END = 2
    }
}
