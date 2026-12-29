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
import com.android.launcher3.R
import com.android.launcher3.util.Executors.MAIN_EXECUTOR
import com.android.launcher3.util.Executors.UI_HELPER_EXECUTOR
import com.android.quickstep.util.TaskCornerRadius
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class SelectOverlayView(
    context: Context,
    private val callbacks: Callbacks,
) : FrameLayout(context) {

    interface Callbacks {
        fun onBoxPrioritized(boxIndex: Int)
        fun getText(boxIndex: Int): String?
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
    private val boxRadius = dp(6f)
    private val imageBoxRadius = dp(10f)
    private val hitSlop = dp(8f)
    private val badgeRadius = dp(13f)
    private val badgeInset = dp(8f)
    private val badgeIconHalf = dp(7.5f).roundToInt()

    private val scrimPaint = fillPaint(Color.argb(SCRIM_ALPHA, 0, 0, 0))
    private val boxFillPaint = fillPaint(Color.argb(56, 255, 255, 255))
    private val boxStrokePaint = strokePaint(Color.argb(140, 255, 255, 255), dp(1.25f))
    private val imageFillPaint = fillPaint(Color.argb(18, 255, 255, 255))
    private val imageStrokePaint = strokePaint(Color.argb(185, 255, 255, 255), dp(1.5f))
    private val imageSelectedFillPaint = fillPaint(withAlpha(accentColor, 48))
    private val selectedFillPaint = fillPaint(withAlpha(accentColor, 105))
    private val selectedStrokePaint = strokePaint(withAlpha(accentColor, 235), dp(2f))
    private val badgeBgPaint = fillPaint(withAlpha(badgeSurfaceColor, BADGE_ALPHA))
    private val imageBadgeDrawable: Drawable? =
        context.getDrawable(R.drawable.ic_select_image)?.mutate()

    private val viewBoxes = ArrayList<RectF>()
    private val selectedIndices = LinkedHashSet<Int>()

    private val imageViewBoxes = ArrayList<RectF>()
    private val imageBitmapBoxes = ArrayList<Rect>()
    private var selectedImageIndex = -1

    private var isProcessing = false
    private var dragAnchor = -1
    private var lastDragRangeStart = -1
    private var lastDragRangeEnd = -1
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
            } else if (selectedIndices.isNotEmpty()) {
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
            // Keep selection when hiding the toolbar programmatically (e.g. during drag).
            if (!isFinishingActionMode) {
                clearSelectionStateOnly()
            }
        }

        override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
            val bounds = selectedBounds()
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
            viewBoxes.clear()
            imageViewBoxes.clear()
            imageBitmapBoxes.clear()
            clearSelection()
            startScanPulse()
        } else {
            stopScanPulse()
        }
        invalidate()
    }

    fun setDetectedBoxes(textBoxes: List<Rect>, imageBoxes: List<Rect>, thumbnailMatrix: Matrix?) {
        isProcessing = false
        stopScanPulse()
        clearSelection()
        viewBoxes.clear()
        imageViewBoxes.clear()
        imageBitmapBoxes.clear()
        val matrix = thumbnailMatrix ?: Matrix.IDENTITY_MATRIX
        for (box in textBoxes) {
            viewBoxes.add(RectF(box).also(matrix::mapRect))
        }
        for (box in imageBoxes) {
            imageBitmapBoxes.add(Rect(box))
            imageViewBoxes.add(RectF(box).also(matrix::mapRect))
        }
        startRevealAnimation()
        requestFocus()
    }

    fun onBoxTextReady(index: Int) {
        if (selectedIndices.contains(index)) {
            refreshTextClassification()
            actionMode?.invalidate()
        }
    }

    fun selectAll() {
        if (viewBoxes.isEmpty()) return
        selectedImageIndex = -1
        selectedIndices.clear()
        for (i in viewBoxes.indices) {
            selectedIndices.add(i)
            callbacks.onBoxPrioritized(i)
        }
        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        refreshTextClassification()
        showOrUpdateActionMode()
        invalidate()
    }

    fun hasDetectedTextBoxes(): Boolean = viewBoxes.isNotEmpty()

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
        for (i in viewBoxes.indices) {
            val rect = viewBoxes[i]
            val selected = selectedIndices.contains(i)
            val fill = if (selected) selectedFillPaint else boxFillPaint
            val stroke = if (selected) selectedStrokePaint else boxStrokePaint
            drawScaledAlphaRoundRect(canvas, rect, boxRadius, fill, alphaFactor)
            drawScaledAlphaRoundRect(canvas, rect, boxRadius, stroke, alphaFactor)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isProcessing) return true

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> handleTouchDown(event.x, event.y)
            MotionEvent.ACTION_MOVE -> handleTouchMove(event.x, event.y)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragAnchor >= 0 && selectedIndices.isNotEmpty()) {
                    refreshTextClassification()
                    showOrUpdateActionMode()
                }
                dragAnchor = -1
                lastDragRangeStart = -1
                lastDragRangeEnd = -1
            }
        }
        return true
    }

    private fun handleTouchDown(x: Float, y: Float) {
        val textHit = findBoxAt(x, y)
        if (textHit >= 0) {
            dragAnchor = textHit
            selectedImageIndex = -1
            if (selectedIndices.size == 1 && selectedIndices.contains(textHit)) {
                clearSelection()
                return
            }
            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            selectRange(textHit, textHit)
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
            classifyToken.incrementAndGet()
            smartActions = emptyList()
            selectedIndices.clear()
            selectedImageIndex = imageHit
            showOrUpdateActionMode()
            invalidate()
            return
        }

        clearSelection()
    }

    private fun handleTouchMove(x: Float, y: Float) {
        if (dragAnchor < 0) return
        val hit = findBoxAt(x, y)
        if (hit < 0) return
        val start = min(dragAnchor, hit)
        val end = max(dragAnchor, hit)
        if (start != lastDragRangeStart || end != lastDragRangeEnd) {
            performHapticFeedback(HapticFeedbackConstants.TEXT_HANDLE_MOVE)
            selectRange(start, end)
        }
    }

    private fun selectRange(start: Int, end: Int) {
        lastDragRangeStart = start
        lastDragRangeEnd = end
        selectedIndices.clear()
        for (i in start..end) {
            selectedIndices.add(i)
            callbacks.onBoxPrioritized(i)
        }
        finishActionMode()
        invalidate()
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

        if (selectedIndices.size < viewBoxes.size) {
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
                if (classifyToken.get() != token || selectedImageIndex >= 0 || selectedIndices.isEmpty()) {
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
        if (selectedBounds() == null) {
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
        selectedIndices.clear()
        selectedImageIndex = -1
        invalidate()
    }

    private fun hasDetectedBoxes(): Boolean = viewBoxes.isNotEmpty() || imageViewBoxes.isNotEmpty()

    private fun hasActiveSelection(): Boolean = selectedImageIndex >= 0 || selectedIndices.isNotEmpty()

    private fun findBoxAt(x: Float, y: Float): Int =
        viewBoxes.indexOfFirst { rect ->
            x in (rect.left - hitSlop)..(rect.right + hitSlop) &&
                y in (rect.top - hitSlop)..(rect.bottom + hitSlop)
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

    private fun selectedBounds(): RectF? {
        if (selectedImageIndex >= 0) {
            return imageViewBoxes.getOrNull(selectedImageIndex)
        }
        if (selectedIndices.isEmpty()) return null
        val union = RectF()
        for (idx in selectedIndices) {
            viewBoxes.getOrNull(idx)?.let(union::union)
        }
        return if (union.isEmpty) null else union
    }

    private fun selectedImageRect(): Rect? =
        imageBitmapBoxes.getOrNull(selectedImageIndex)?.let(::Rect)

    private fun selectedText(): String =
        selectedIndices.sorted()
            .mapNotNull(callbacks::getText)
            .filter { it.isNotBlank() }
            .joinToString("\n")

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

    companion object {
        private const val TAG = "SelectOverlayView"
        private const val SCRIM_ALPHA = 40
        private const val SCAN_MIN_ALPHA = 28
        private const val SCAN_MAX_ALPHA = 72
        private const val BADGE_ALPHA = 220
        private const val BADGE_SELECTED_ALPHA = 240
        private const val SCAN_PULSE_DURATION_MS = 650L
        private const val REVEAL_DURATION_MS = 180L
        private const val ID_LENS = android.R.id.textAssist
        private const val ID_SAVE = 1
        private const val ID_COPY = 2
        private const val ID_SHARE = 3
        private const val ID_SELECT_ALL = 4
        private const val ID_SMART_BASE = 100
        private const val ID_PROCESS_TEXT_BASE = 200
    }
}
