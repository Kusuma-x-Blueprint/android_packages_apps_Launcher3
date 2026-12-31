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
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.TypedValue
import android.view.View
import android.view.animation.DecelerateInterpolator
import com.android.launcher3.R
import kotlin.math.max
import kotlin.math.roundToInt

internal class SelectImage(
    val viewBounds: RectF,
    val bitmapBounds: Rect,
    val cornerRadii: FloatArray,
)

internal class SelectOverlayRenderer(
    private val hostView: View,
) {
    private val context: Context = hostView.context
    private val isNightMode =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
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

    val paragraphPad = dp(3f)
    val selectionPadX = dp(1.5f)
    val selectionPadY = dp(1f)
    val defaultImageRadius = dp(6f)
    private val paragraphRadius = dp(8f)
    private val selectionRadius = dp(4f)
    private val fallbackHandleRadius = dp(10f)
    private val badgeRadius = dp(13f)
    private val badgeInset = dp(8f)
    private val badgeIconHalf = dp(7.5f).roundToInt()

    private val imagePath = Path()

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

    private var scanAnimator: ValueAnimator? = null
    private var revealAnimator: ValueAnimator? = null
    private var revealAlpha = 1f

    fun draw(
        canvas: Canvas,
        width: Int,
        height: Int,
        showScrim: Boolean,
        images: List<SelectImage>,
        selectedImageIndex: Int,
        paragraphBlocks: List<RectF>,
        selectionHighlights: List<RectF>,
        leftHandleBounds: RectF,
        rightHandleBounds: RectF,
    ) {
        if (showScrim) {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
        }
        val alphaFactor = revealAlpha.coerceIn(0f, 1f)

        for (i in images.indices) {
            val image = images[i]
            val selected = selectedImageIndex == i
            val fill = if (selected) imageSelectedFillPaint else imageFillPaint
            val stroke = if (selected) selectedStrokePaint else imageStrokePaint
            imagePath.rewind()
            imagePath.addRoundRect(image.viewBounds, image.cornerRadii, Path.Direction.CW)
            drawPath(canvas, imagePath, fill, alphaFactor)
            drawPath(canvas, imagePath, stroke, alphaFactor)
            drawImageBadge(canvas, image.viewBounds, selected, alphaFactor)
        }

        for (block in paragraphBlocks) {
            drawRoundRect(canvas, block, paragraphRadius, paragraphFillPaint, alphaFactor)
        }

        if (selectionHighlights.isNotEmpty()) {
            for (highlight in selectionHighlights) {
                drawRoundRect(canvas, highlight, selectionRadius, selectedFillPaint, alphaFactor)
            }
            drawHandle(canvas, leftHandleDrawable, leftHandleBounds, alphaFactor)
            drawHandle(canvas, rightHandleDrawable, rightHandleBounds, alphaFactor)
        }
    }

    fun computeHandleBounds(
        isStart: Boolean,
        anchorX: Float,
        anchorY: Float,
        maxWidth: Int,
        maxHeight: Int,
        outRect: RectF,
    ) {
        val drawable = if (isStart) leftHandleDrawable else rightHandleDrawable
        val w = (drawable?.intrinsicWidth?.takeIf { it > 0 }
            ?: (fallbackHandleRadius * 2f).roundToInt()).toFloat()
        val h = (drawable?.intrinsicHeight?.takeIf { it > 0 }
            ?: (fallbackHandleRadius * 2f).roundToInt()).toFloat()
        // Matches AOSP Editor.SelectionHandleView.getHotspotX for LTR handles.
        val hotspotX = if (isStart) w * 0.75f else w * 0.25f
        val rawLeft = anchorX - hotspotX
        val left = if (maxWidth > 0) rawLeft.coerceIn(0f, max(0f, maxWidth - w)) else rawLeft
        val top = if (maxHeight > 0) anchorY.coerceIn(0f, max(0f, maxHeight - h)) else anchorY
        outRect.set(left, top, left + w, top + h)
    }

    fun startScanPulse() {
        stopScanPulse()
        scanAnimator = ValueAnimator.ofInt(SCAN_MIN_ALPHA, SCAN_MAX_ALPHA).apply {
            duration = SCAN_PULSE_DURATION_MS
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                scrimPaint.alpha = it.animatedValue as Int
                hostView.invalidate()
            }
            start()
        }
    }

    fun stopScanPulse() {
        scanAnimator?.cancel()
        scanAnimator = null
        scrimPaint.alpha = SCRIM_ALPHA
    }

    fun startRevealAnimation() {
        stopRevealAnimation()
        revealAlpha = 0f
        revealAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = REVEAL_DURATION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                revealAlpha = it.animatedValue as Float
                hostView.invalidate()
            }
            start()
        }
    }

    fun stopRevealAnimation() {
        revealAnimator?.cancel()
        revealAnimator = null
        revealAlpha = 1f
    }

    private fun drawPath(
        canvas: Canvas,
        path: Path,
        paint: Paint,
        alphaFactor: Float,
    ) {
        val origAlpha = paint.alpha
        paint.alpha = (origAlpha * alphaFactor).roundToInt().coerceIn(0, 255)
        canvas.drawPath(path, paint)
        paint.alpha = origAlpha
    }

    private fun drawRoundRect(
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

    private fun drawHandle(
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
            canvas.drawCircle(
                bounds.centerX(),
                bounds.centerY(),
                fallbackHandleRadius,
                handleFallbackPaint,
            )
            handleFallbackPaint.alpha = origAlpha
        }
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
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics)

    companion object {
        private const val SCRIM_ALPHA = 40
        private const val PARAGRAPH_FILL_ALPHA = 48
        private const val SELECTION_FILL_ALPHA = 105
        private const val SCAN_MIN_ALPHA = 28
        private const val SCAN_MAX_ALPHA = 72
        private const val BADGE_ALPHA = 220
        private const val BADGE_SELECTED_ALPHA = 240
        private const val SCAN_PULSE_DURATION_MS = 650L
        private const val REVEAL_DURATION_MS = 180L
    }
}
