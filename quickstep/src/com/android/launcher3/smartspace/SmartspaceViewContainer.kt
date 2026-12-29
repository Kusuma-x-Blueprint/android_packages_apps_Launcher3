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

package com.android.launcher3.smartspace

import android.app.ActivityOptions
import android.app.PendingIntent
import android.app.smartspace.SmartspaceAction
import android.app.smartspace.SmartspaceTarget
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Drawable
import android.icu.text.DateFormat
import android.icu.text.DisplayContext
import android.os.Parcelable
import android.provider.CalendarContract
import android.text.TextUtils
import android.util.Log
import android.util.SparseArray
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.android.launcher3.DeviceProfile
import com.android.launcher3.LauncherPrefs
import com.android.launcher3.R
import com.android.launcher3.celllayout.CellLayoutLayoutParams
import com.android.launcher3.util.SafeCloseable
import com.android.launcher3.util.ScreenOnTracker
import com.android.launcher3.util.Themes
import com.android.launcher3.views.ActivityContext
import com.android.launcher3.views.UpdateDeferrableView
import java.util.Date
import java.util.Locale

class SmartspaceViewContainer(context: Context, columns: Int) :
    FrameLayout(context),
    DeviceProfile.OnDeviceProfileChangeListener,
    ScreenOnTracker.ScreenOnListener,
    UpdateDeferrableView {

    private val activityContext: ActivityContext = ActivityContext.lookupContext(context)
    private val repository = SmartspaceRepository.INSTANCE.get(context)
    private val screenOnTracker = ScreenOnTracker.INSTANCE.get(context)

    private val contentRoot: LinearLayout
    private val titleView: TextView
    private val subtitleGroup: LinearLayout
    private val cardSubtitleView: TextView
    private val weatherView: TextView

    private val iconSize = resources.getDimensionPixelSize(R.dimen.smartspace_icon_size)
    private var dateFormat: DateFormat? = null
    private var isReceiverRegistered = false

    private var stateCloseable: SafeCloseable? = null
    private var updatesDeferred = false
    private var currentState = SmartspaceRepository.SmartspaceState()
    private var pendingState: SmartspaceRepository.SmartspaceState? = null

    private val timeReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (
                    intent.action == Intent.ACTION_TIMEZONE_CHANGED ||
                        intent.action == Intent.ACTION_LOCALE_CHANGED
                ) {
                    dateFormat = null
                }
                if (currentState.card == null) {
                    updateDateTitle()
                }
            }
        }

    init {
        layoutParams = CellLayoutLayoutParams(0, 0, columns, 1).apply { canReorder = false }
        setAddStatesFromChildren(true)

        contentRoot =
            LayoutInflater.from(context).inflate(R.layout.smartspace_container, this, false)
                as LinearLayout
        titleView = contentRoot.requireViewById(R.id.smartspace_title)
        subtitleGroup = contentRoot.requireViewById(R.id.smartspace_subtitle_group)
        cardSubtitleView = contentRoot.requireViewById(R.id.smartspace_card_subtitle)
        weatherView = contentRoot.requireViewById(R.id.smartspace_weather_text)

        val textColor = Themes.getAttrColor(context, R.attr.workspaceTextColor)
        titleView.setTextColor(textColor)
        cardSubtitleView.setTextColor(textColor)
        weatherView.setTextColor(textColor)

        val openSettingsListener = OnLongClickListener {
            openSmartspaceSettings(it)
            true
        }
        setOnLongClickListener(openSettingsListener)
        contentRoot.setOnLongClickListener(openSettingsListener)
        titleView.setOnLongClickListener(openSettingsListener)
        cardSubtitleView.setOnLongClickListener(openSettingsListener)
        weatherView.setOnLongClickListener(openSettingsListener)

        addView(
            contentRoot,
            LayoutParams(
                LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL,
            ),
        )
        renderState(currentState)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        onDeviceProfileChanged(activityContext.deviceProfile)
        activityContext.addOnDeviceProfileChangeListener(this)
        screenOnTracker.addListener(this)
        if (!isReceiverRegistered) {
            val filter =
                IntentFilter().apply {
                    addAction(Intent.ACTION_TIME_TICK)
                    addAction(Intent.ACTION_TIME_CHANGED)
                    addAction(Intent.ACTION_TIMEZONE_CHANGED)
                    addAction(Intent.ACTION_LOCALE_CHANGED)
                }
            context.registerReceiver(timeReceiver, filter, Context.RECEIVER_EXPORTED)
            isReceiverRegistered = true
        }
        if (currentState.card == null) {
            updateDateTitle()
        }
        stateCloseable = repository.addListener(::onStateUpdated)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        activityContext.removeOnDeviceProfileChangeListener(this)
        screenOnTracker.removeListener(this)
        if (isReceiverRegistered) {
            try {
                context.unregisterReceiver(timeReceiver)
            } catch (_: IllegalArgumentException) {}
            isReceiverRegistered = false
        }
        stateCloseable?.close()
        stateCloseable = null
    }

    override fun dispatchSaveInstanceState(container: SparseArray<Parcelable>) {
        dispatchFreezeSelfOnly(container)
    }

    override fun dispatchRestoreInstanceState(container: SparseArray<Parcelable>) {
        dispatchThawSelfOnly(container)
    }

    override fun onDeviceProfileChanged(dp: DeviceProfile) {
        val horizontalPadding = dp.getCellHorizontalSpace() / 2
        contentRoot.setPaddingRelative(
            horizontalPadding,
            contentRoot.paddingTop,
            horizontalPadding,
            contentRoot.paddingBottom,
        )
    }

    override fun onScreenOnChanged(isOn: Boolean) {
        if (isOn && currentState.card == null) {
            updateDateTitle()
        }
    }

    override fun setUpdatesDeferred(isDeferred: Boolean) {
        updatesDeferred = isDeferred
        if (!isDeferred) {
            pendingState?.let(::renderState)
            pendingState = null
        }
    }

    private fun onStateUpdated(state: SmartspaceRepository.SmartspaceState) {
        if (updatesDeferred) {
            pendingState = state
        } else {
            renderState(state)
        }
    }

    private fun renderState(state: SmartspaceRepository.SmartspaceState) {
        currentState = state
        val hasCardSubtitle = renderTitleAndCard(state.card)
        val hasWeather = renderWeather(state.weather)
        subtitleGroup.visibility = if (hasCardSubtitle || hasWeather) VISIBLE else GONE
    }

    private fun renderTitleAndCard(target: SmartspaceTarget?): Boolean {
        val headerAction = target?.headerAction
        val titleText = headerAction?.title
        if (headerAction == null || TextUtils.isEmpty(titleText)) {
            updateDateTitle()
            titleView.setCompoundDrawablesRelative(null, null, null, null)
            titleView.setOnClickListener { openCalendar(it) }
            cardSubtitleView.text = null
            cardSubtitleView.setCompoundDrawablesRelative(null, null, null, null)
            cardSubtitleView.setOnClickListener(null)
            cardSubtitleView.visibility = GONE
            return false
        }

        titleView.text = titleText
        titleView.setCompoundDrawablesRelative(null, null, null, null)
        val hasAction = headerAction.pendingIntent != null || headerAction.intent != null
        val clickListener =
            if (hasAction) OnClickListener { launchAction(it, headerAction) } else null
        titleView.setOnClickListener(clickListener)

        val subtitleText = headerAction.subtitle
        val iconDrawable = loadScaledDrawable(headerAction.icon?.loadDrawable(context))
        if (!TextUtils.isEmpty(subtitleText)) {
            cardSubtitleView.text = subtitleText
            cardSubtitleView.setCompoundDrawablesRelative(iconDrawable, null, null, null)
            cardSubtitleView.setOnClickListener(clickListener)
            cardSubtitleView.visibility = VISIBLE
            return true
        }

        titleView.setCompoundDrawablesRelative(iconDrawable, null, null, null)
        cardSubtitleView.text = null
        cardSubtitleView.setCompoundDrawablesRelative(null, null, null, null)
        cardSubtitleView.setOnClickListener(null)
        cardSubtitleView.visibility = GONE
        return false
    }

    private fun renderWeather(target: SmartspaceTarget?): Boolean {
        val headerAction = target?.headerAction
        val text =
            headerAction?.title?.takeUnless(TextUtils::isEmpty)
                ?: headerAction?.subtitle?.takeUnless(TextUtils::isEmpty)
        if (headerAction == null || TextUtils.isEmpty(text)) {
            weatherView.visibility = GONE
            weatherView.text = null
            weatherView.setCompoundDrawablesRelative(null, null, null, null)
            weatherView.setOnClickListener(null)
            return false
        }

        weatherView.text = text
        val iconDrawable = loadScaledDrawable(headerAction.icon?.loadDrawable(context))
        weatherView.setCompoundDrawablesRelative(iconDrawable, null, null, null)
        weatherView.contentDescription = headerAction.contentDescription ?: text
        weatherView.setOnClickListener { launchAction(it, headerAction) }
        weatherView.visibility = VISIBLE
        return true
    }

    private fun updateDateTitle() {
        val formatter =
            dateFormat
                ?: DateFormat.getInstanceForSkeleton(DATE_SKELETON, Locale.getDefault())
                    .apply { setContext(DisplayContext.CAPITALIZATION_FOR_BEGINNING_OF_SENTENCE) }
                    .also { dateFormat = it }
        titleView.text = formatter.format(Date())
    }

    private fun openCalendar(view: View) {
        val uri =
            CalendarContract.CONTENT_URI.buildUpon()
                .appendPath("time")
                .let { ContentUris.appendId(it, System.currentTimeMillis()) }
                .build()
        val intent =
            Intent(Intent.ACTION_VIEW)
                .setData(uri)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        launchIntent(view, intent)
    }

    private fun openSmartspaceSettings(view: View) {
        val intent =
            Intent(Intent.ACTION_APPLICATION_PREFERENCES)
                .setPackage(view.context.packageName)
                .putExtra(EXTRA_FRAGMENT_ARG_KEY, LauncherPrefs.SMARTSPACE_ENABLED.sharedPrefKey)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        try {
            view.context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "Unable to open Smartspace settings", e)
        }
    }

    private fun launchAction(view: View, action: SmartspaceAction) {
        val pi = action.pendingIntent
        val fillInIntent =
            action.extras?.getParcelable(
                SmartspaceRepository.EXTRA_FILL_IN_INTENT,
                Intent::class.java,
            )
        val intent = action.intent
        when {
            pi != null && fillInIntent != null -> launchPendingIntent(view, pi, fillInIntent)
            pi != null -> launchPendingIntent(view, pi)
            intent != null -> launchIntent(view, intent)
        }
    }

    private fun launchIntent(view: View, intent: Intent) {
        if (!activityContext.handleIncorrectSplitTargetSelection()) {
            activityContext.startActivitySafely(view, intent, null)
        }
    }

    private fun launchPendingIntent(view: View, pendingIntent: PendingIntent) {
        if (!activityContext.handleIncorrectSplitTargetSelection()) {
            activityContext.sendPendingIntentWithAnimation(view, pendingIntent, null)
        }
    }

    private fun launchPendingIntent(
        view: View,
        pendingIntent: PendingIntent,
        fillInIntent: Intent,
    ) {
        if (activityContext.handleIncorrectSplitTargetSelection()) return
        try {
            val options =
                ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    )
                    .toBundle()
            pendingIntent.send(view.context, 0, fillInIntent, null, null, null, options)
        } catch (e: PendingIntent.CanceledException) {
            Log.w(TAG, "Unable to send Smartspace card PendingIntent", e)
        }
    }

    private fun loadScaledDrawable(drawable: Drawable?): Drawable? =
        drawable?.apply { setBounds(0, 0, iconSize, iconSize) }

    private companion object {
        const val TAG = "SmartspaceViewContainer"
        const val DATE_SKELETON = "EEEMMMd"
        const val EXTRA_FRAGMENT_ARG_KEY = ":settings:fragment_args_key"
    }
}
