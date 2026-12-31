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

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.smartspace.SmartspaceAction
import android.app.smartspace.SmartspaceTarget
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.Process
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ListView
import android.widget.RemoteViews
import android.widget.TextView
import com.android.launcher3.LauncherPrefChangeListener
import com.android.launcher3.LauncherPrefs
import com.android.launcher3.LauncherPrefs.Companion.SMARTSPACE_ENABLED
import com.android.launcher3.dagger.ApplicationContext
import com.android.launcher3.dagger.LauncherAppComponent
import com.android.launcher3.dagger.LauncherAppSingleton
import com.android.launcher3.util.DaggerSingletonObject
import com.android.launcher3.util.DaggerSingletonTracker
import com.android.launcher3.util.Executors.MAIN_EXECUTOR
import com.android.launcher3.util.SafeCloseable
import com.android.launcher3.util.SandboxContext
import java.lang.reflect.Modifier
import java.util.concurrent.CopyOnWriteArraySet
import javax.inject.Inject

/**
 * Provides home-screen Smartspace targets by headlessly reading the Google App's
 * At a Glance widget when installed.
 */
@LauncherAppSingleton
class SmartspaceRepository
@Inject
constructor(
    @ApplicationContext private val context: Context,
    private val prefs: LauncherPrefs,
    tracker: DaggerSingletonTracker,
) {
    data class SmartspaceState(
        val weather: SmartspaceTarget? = null,
        val card: SmartspaceTarget? = null,
    )

    fun interface Listener {
        fun onSmartspaceUpdated(state: SmartspaceState)
    }

    private val listeners = CopyOnWriteArraySet<Listener>()
    private val widgetPrefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val appWidgetManager: AppWidgetManager? = AppWidgetManager.getInstance(context)
    private val host = HeadlessAppWidgetHost(context)
    private val pendingIntentTagId: Int =
        Resources.getSystem().getIdentifier("pending_intent_tag", "id", "android")
    private val fillInIntentTagId: Int =
        Resources.getSystem().getIdentifier("fillInIntent", "id", "android")

    private var hostView: HeadlessAppWidgetHostView? = null
    private var widgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID
    private var listening = false

    @Volatile private var widgetWeather: SmartspaceTarget? = null
    @Volatile private var widgetCard: SmartspaceTarget? = null

    private val packageReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val pkg = intent.data?.schemeSpecificPart ?: return
                if (pkg == GSA_PACKAGE) {
                    MAIN_EXECUTOR.execute { refreshWidgetBinding() }
                }
            }
        }

    private val prefListener = LauncherPrefChangeListener { key ->
        if (key == SMARTSPACE_ENABLED.sharedPrefKey) {
            MAIN_EXECUTOR.execute { refreshWidgetBinding() }
        }
    }

    init {
        if (context !is SandboxContext) {
            val filter =
                IntentFilter().apply {
                    addAction(Intent.ACTION_PACKAGE_ADDED)
                    addAction(Intent.ACTION_PACKAGE_REMOVED)
                    addAction(Intent.ACTION_PACKAGE_REPLACED)
                    addAction(Intent.ACTION_PACKAGE_CHANGED)
                    addDataScheme("package")
                }
            context.registerReceiver(packageReceiver, filter, Context.RECEIVER_EXPORTED)
            tracker.addCloseable {
                try {
                    context.unregisterReceiver(packageReceiver)
                } catch (_: IllegalArgumentException) {}
            }

            try {
                prefs.addListener(prefListener, SMARTSPACE_ENABLED)
                tracker.addCloseable { prefs.removeListener(prefListener, SMARTSPACE_ENABLED) }
            } catch (_: IllegalStateException) {}

            tracker.addCloseable { MAIN_EXECUTOR.execute { clearWidgetBinding() } }
            MAIN_EXECUTOR.execute { refreshWidgetBinding() }
        }
    }

    fun addListener(listener: Listener): SafeCloseable {
        listeners.add(listener)
        val current = currentState()
        MAIN_EXECUTOR.execute { listener.onSmartspaceUpdated(current) }
        return SafeCloseable { listeners.remove(listener) }
    }

    private fun currentState(): SmartspaceState {
        if (context is SandboxContext) return lastState
        return SmartspaceState(weather = widgetWeather, card = widgetCard).also { lastState = it }
    }

    private fun dispatchState() {
        val state = currentState()
        MAIN_EXECUTOR.execute { listeners.forEach { it.onSmartspaceUpdated(state) } }
    }

    private fun refreshWidgetBinding() {
        val enabled =
            try {
                prefs.get(SMARTSPACE_ENABLED)
            } catch (_: IllegalStateException) {
                false
            }
        if (!enabled) {
            clearWidgetBinding()
            widgetWeather = null
            widgetCard = null
            dispatchState()
            return
        }

        val manager = appWidgetManager ?: return
        val provider =
            try {
                manager.getInstalledProvidersForPackage(GSA_PACKAGE, null)?.firstOrNull {
                    it.provider.className == WIDGET_CLASS_NAME
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to query Google Smartspace widget provider", e)
                null
            }

        if (provider == null) {
            clearWidgetBinding()
            widgetWeather = null
            widgetCard = null
            dispatchState()
            return
        }

        if (
            hostView != null &&
                widgetId != AppWidgetManager.INVALID_APPWIDGET_ID &&
                manager.getAppWidgetInfo(widgetId)?.provider == provider.provider
        ) {
            return
        }

        clearWidgetBinding()

        var id = widgetPrefs.getInt(PREF_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val alreadyBound =
            id != AppWidgetManager.INVALID_APPWIDGET_ID &&
                manager.getAppWidgetInfo(id)?.provider == provider.provider

        if (!alreadyBound) {
            if (id != AppWidgetManager.INVALID_APPWIDGET_ID) {
                host.deleteAppWidgetId(id)
            }
            id = host.allocateAppWidgetId()
            val bound =
                manager.bindAppWidgetIdIfAllowed(id, provider.profile, provider.provider, null)
            if (!bound) {
                Log.w(TAG, "Unable to bind Google Smartspace widget")
                host.deleteAppWidgetId(id)
                widgetPrefs.edit().remove(PREF_WIDGET_ID).apply()
                widgetWeather = null
                widgetCard = null
                dispatchState()
                return
            }
            widgetPrefs.edit().putInt(PREF_WIDGET_ID, id).apply()
        }

        widgetId = id
        if (!listening) {
            host.startListening()
            listening = true
        }

        val view = host.createView(context, widgetId, provider) as HeadlessAppWidgetHostView
        view.updateCallback = { updatedView -> extractAndDispatch(updatedView) }
        hostView = view
        extractAndDispatch(view)
    }

    private fun clearWidgetBinding() {
        hostView?.updateCallback = null
        hostView = null
        if (listening) {
            host.stopListening()
            listening = false
        }
        widgetId = AppWidgetManager.INVALID_APPWIDGET_ID
    }

    private fun extractAndDispatch(appWidgetHostView: ViewGroup) {
        val texts = mutableListOf<TextView>()
        val images = mutableListOf<ImageView>()
        collectViews(appWidgetHostView, texts, images)

        if (texts.isEmpty()) {
            widgetWeather = null
            widgetCard = null
            dispatchState()
            return
        }

        var weatherIconView: ImageView? = null
        var temperatureText: TextView? = null
        var cardIconView: ImageView? = null
        var titleView: TextView? = null
        var subtitleView: TextView? = null
        var subtitle2View: TextView? = null
        var cardRoot: ViewGroup = appWidgetHostView
        var cardListView: ListView? = null

        if (images.isNotEmpty()) {
            weatherIconView = images.last()
            temperatureText = texts.last()
        }
        if (images.size > 1 && texts.size > 2) {
            cardIconView = images.first()
            titleView = texts[0]
            subtitleView = texts[1]
            if (texts.size > 3) {
                subtitle2View = texts[2]
            }
        } else {
            // TNG widget has smartspace content in a ListView
            findFirstListView(appWidgetHostView)?.let { listView ->
                val adapter = listView.adapter ?: return@let
                if (adapter.count == 0) return@let
                val itemView = adapter.getView(0, null, listView) as? ViewGroup ?: return@let
                val lvTexts = mutableListOf<TextView>()
                val lvImages = mutableListOf<ImageView>()
                collectViews(itemView, lvTexts, lvImages)
                cardIconView = lvImages.firstOrNull()
                titleView = lvTexts.getOrNull(0)
                subtitleView = lvTexts.getOrNull(1)
                cardRoot = itemView
                cardListView = listView
            }
        }

        widgetWeather = buildWeatherTarget(weatherIconView, temperatureText, appWidgetHostView)
        widgetCard =
            buildCardTarget(
                cardIconView,
                titleView,
                subtitleView,
                subtitle2View,
                cardRoot,
                cardListView,
            )
        dispatchState()
    }

    private fun buildWeatherTarget(
        weatherIconView: ImageView?,
        temperatureView: TextView?,
        root: ViewGroup,
    ): SmartspaceTarget? {
        val bitmap = extractBitmap(weatherIconView) ?: return null
        val temperature = temperatureView?.text?.toString()?.trim()
        if (temperature.isNullOrEmpty() || !looksLikeTemperature(temperature)) {
            return null
        }

        val pendingIntent =
            findPendingIntent(temperatureView, root)
                ?: findPendingIntent(weatherIconView, root)
        val action =
            SmartspaceAction.Builder("googleWidgetWeatherAction", temperature)
                .setIcon(Icon.createWithBitmap(bitmap))
                .setPendingIntent(pendingIntent)
                .build()

        return SmartspaceTarget.Builder(
                "googleWidgetWeather",
                WIDGET_COMPONENT,
                Process.myUserHandle(),
            )
            .setFeatureType(SmartspaceTarget.FEATURE_WEATHER)
            .setHeaderAction(action)
            .build()
    }

    private fun buildCardTarget(
        cardIconView: ImageView?,
        titleView: TextView?,
        subtitleView: TextView?,
        subtitle2View: TextView?,
        root: ViewGroup,
        listView: ListView?,
    ): SmartspaceTarget? {
        val bitmap = extractBitmap(cardIconView) ?: return null
        if (titleView == null || subtitleView == null) return null

        val title =
            titleView.text.toString() +
                if (subtitle2View != null) " ${subtitleView.text}" else ""
        val subtitle = (subtitle2View ?: subtitleView).text
        val pendingIntent =
            findPendingIntent(titleView, root)
                ?: findPendingIntent(subtitleView, root)
                ?: (listView?.tag as? PendingIntent)
        val fillInIntent =
            if (listView != null) findListItemFillInIntent(titleView, subtitleView, root) else null

        val action =
            SmartspaceAction.Builder("googleWidgetCardAction", title)
                .setSubtitle(subtitle)
                .setIcon(Icon.createWithBitmap(bitmap))
                .setPendingIntent(pendingIntent)
                .apply {
                    if (fillInIntent != null) {
                        setExtras(Bundle().apply { putParcelable(EXTRA_FILL_IN_INTENT, fillInIntent) })
                    }
                }
                .build()

        return SmartspaceTarget.Builder(
                "googleWidgetCard",
                WIDGET_COMPONENT,
                Process.myUserHandle(),
            )
            .setFeatureType(SmartspaceTarget.FEATURE_CALENDAR)
            .setHeaderAction(action)
            .build()
    }

    private fun collectViews(
        group: ViewGroup,
        texts: MutableList<TextView>,
        images: MutableList<ImageView>,
    ) {
        for (i in 0 until group.childCount) {
            when (val child = group.getChildAt(i)) {
                is TextView -> if (!child.text.isNullOrEmpty()) texts.add(child)
                is ImageView -> if (child.drawable is BitmapDrawable) images.add(child)
                is ViewGroup -> collectViews(child, texts, images)
            }
        }
    }

    private fun findFirstListView(group: ViewGroup): ListView? {
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child is ListView) return child
            if (child is ViewGroup) {
                findFirstListView(child)?.let { return it }
            }
        }
        return null
    }

    private fun extractBitmap(imageView: ImageView?): Bitmap? =
        (imageView?.drawable as? BitmapDrawable)?.bitmap

    private fun findPendingIntent(startView: View?, root: ViewGroup): PendingIntent? {
        if (pendingIntentTagId == 0) return null
        var current: View? = startView
        while (current != null) {
            val pi = current.getTag(pendingIntentTagId) as? PendingIntent
            if (pi != null) return pi
            if (current === root) break
            current = current.parent as? View
        }
        return null
    }

    private fun findListItemFillInIntent(
        titleView: View?,
        subtitleView: View?,
        itemView: ViewGroup,
    ): Intent? {
        val clickable =
            findClickableView(titleView, itemView) ?: findClickableView(subtitleView, itemView)
        if (clickable != null) {
            extractFillInIntent(clickable)?.let { return it }
        }
        if (fillInIntentTagId != 0) {
            val response = itemView.getTag(fillInIntentTagId) as? RemoteViews.RemoteResponse
            if (response != null) return response.getLaunchOptions(itemView).first
        }
        return null
    }

    private fun extractFillInIntent(view: View): Intent? =
        try {
            val listenerInfoField = View::class.java.getDeclaredField("mListenerInfo")
            listenerInfoField.isAccessible = true
            val listenerInfo = listenerInfoField.get(view) ?: return null
            val onClickField = listenerInfo.javaClass.getDeclaredField("mOnClickListener")
            onClickField.isAccessible = true
            val listener = onClickField.get(listenerInfo) ?: return null
            findRemoteResponse(listener)?.getLaunchOptions(view)?.first
        } catch (_: Exception) {
            null
        }

    private fun findRemoteResponse(obj: Any, depth: Int = 0): RemoteViews.RemoteResponse? {
        if (obj is RemoteViews.RemoteResponse) return obj
        if (depth >= 2) return null
        for (field in obj.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers)) continue
            field.isAccessible = true
            val value = field.get(obj) ?: continue
            if (value is RemoteViews.RemoteResponse) return value
            if (value.javaClass.name.startsWith("android.widget.RemoteViews")) {
                findRemoteResponse(value, depth + 1)?.let { return it }
            }
        }
        return null
    }

    private fun findClickableView(startView: View?, root: ViewGroup): View? {
        var current: View? = startView
        while (current != null) {
            if (current.hasOnClickListeners()) return current
            if (current === root) break
            current = current.parent as? View
        }
        return null
    }

    private fun looksLikeTemperature(text: String): Boolean {
        val hasDigit = text.any { it.isDigit() }
        val hasUnit = text.contains("°") || text.contains("C") || text.contains("F")
        return hasDigit && hasUnit
    }

    private class HeadlessAppWidgetHost(context: Context) : AppWidgetHost(context, HOST_ID) {
        override fun onCreateView(
            context: Context,
            appWidgetId: Int,
            appWidget: AppWidgetProviderInfo?,
        ): AppWidgetHostView = HeadlessAppWidgetHostView(context)
    }

    @SuppressLint("ViewConstructor")
    private class HeadlessAppWidgetHostView(context: Context) : AppWidgetHostView(context) {
        var updateCallback: ((AppWidgetHostView) -> Unit)? = null

        override fun updateAppWidget(remoteViews: RemoteViews?) {
            super.updateAppWidget(remoteViews)
            updateCallback?.invoke(this)
        }
    }

    companion object {
        const val EXTRA_FILL_IN_INTENT = "smartspace_fill_in_intent"
        private const val TAG = "SmartspaceRepository"
        private const val HOST_ID = 1028
        private const val PREFS_NAME = "smartspace_widget_prefs"
        private const val PREF_WIDGET_ID = "google_smartspace_widget_id"
        private const val GSA_PACKAGE = "com.google.android.googlequicksearchbox"
        private const val WIDGET_CLASS_NAME =
            "com.google.android.apps.gsa.staticplugins.smartspace.widget.SmartspaceWidgetProvider"
        private val WIDGET_COMPONENT = ComponentName(GSA_PACKAGE, WIDGET_CLASS_NAME)

        @Volatile private var lastState = SmartspaceState()

        @JvmField
        val INSTANCE = DaggerSingletonObject(LauncherAppComponent::getSmartspaceRepository)
    }
}
