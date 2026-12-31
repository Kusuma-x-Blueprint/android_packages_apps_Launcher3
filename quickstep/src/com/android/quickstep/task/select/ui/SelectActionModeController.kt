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

import android.app.PendingIntent
import android.app.RemoteAction
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Rect
import android.graphics.RectF
import android.util.Log
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextClassifier
import com.android.launcher3.R
import com.android.launcher3.util.Executors.MAIN_EXECUTOR
import com.android.launcher3.util.Executors.UI_HELPER_EXECUTOR
import java.util.concurrent.atomic.AtomicInteger

internal class SelectActionModeController(
    private val hostView: View,
    private val callbacks: SelectOverlayView.Callbacks,
    private val selection: SelectionState,
) {
    interface SelectionState {
        fun hasTextSelection(): Boolean
        fun selectedText(): String
        fun selectedWordCount(): Int
        fun totalWordCount(): Int
        fun selectedImageRect(): Rect?
        fun selectedContentBounds(): RectF?
        fun onSelectAll()
        fun onSelectionDismissed()
        fun onClearSelection()
    }

    private val context = hostView.context
    private val classifyToken = AtomicInteger(0)
    private var actionMode: ActionMode? = null
    private var isFinishing = false
    private var smartActions: List<RemoteAction> = emptyList()
    private var processTextActivities: List<ResolveInfo> = emptyList()

    private val callback = object : ActionMode.Callback2() {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean = true

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
            menu.clear()
            if (selection.selectedImageRect() != null) {
                populateImageMenu(menu)
            } else if (selection.hasTextSelection()) {
                populateTextMenu(menu)
            }
            return true
        }

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            val handled = when (item.itemId) {
                ID_LENS -> {
                    selection.selectedImageRect()?.let(callbacks::onLensImage)
                    true
                }
                ID_SAVE -> {
                    selection.selectedImageRect()?.let(callbacks::onSaveImage)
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
                    selection.onSelectAll()
                    true
                }
                else -> handleDynamicMenuItem(item.itemId)
            }
            if (handled && item.itemId != ID_SELECT_ALL) {
                selection.onClearSelection()
            }
            return handled
        }

        override fun onDestroyActionMode(mode: ActionMode) {
            if (actionMode === mode) {
                actionMode = null
            }
            // Keep selection when hiding the toolbar programmatically (e.g. during handle drag).
            if (!isFinishing) {
                clearSmartActions()
                selection.onSelectionDismissed()
            }
        }

        override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
            val bounds = selection.selectedContentBounds()
            if (bounds != null) {
                bounds.round(outRect)
            } else {
                outRect.set(0, 0, view.width, view.height)
            }
        }
    }

    fun showOrUpdate() {
        if (selection.selectedContentBounds() == null) {
            hide()
            return
        }
        val current = actionMode
        if (current != null) {
            current.invalidate()
            current.invalidateContentRect()
        } else {
            actionMode = hostView.startActionMode(callback, ActionMode.TYPE_FLOATING)
        }
    }

    fun hide() {
        val current = actionMode ?: return
        isFinishing = true
        try {
            current.finish()
        } finally {
            isFinishing = false
            actionMode = null
        }
    }

    fun clearSmartActions() {
        classifyToken.incrementAndGet()
        smartActions = emptyList()
    }

    fun refreshTextClassification() {
        val text = selection.selectedText()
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
                if (classifyToken.get() != token ||
                    selection.selectedImageRect() != null ||
                    !selection.hasTextSelection()
                ) {
                    return@execute
                }
                smartActions = actions
                actionMode?.invalidate()
            }
        }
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
        val hasText = selection.selectedText().isNotBlank()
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

        if (selection.selectedWordCount() < selection.totalWordCount()) {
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
            val text = selection.selectedText()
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

    private fun queryProcessTextActivities(): List<ResolveInfo> {
        val intent = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain")
        return context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
    }

    private fun copySelection() {
        selection.selectedImageRect()?.let { rect ->
            callbacks.onCopyImage(rect)
            return
        }
        val text = selection.selectedText()
        if (text.isBlank()) return
        context.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText("Overview Select", text))
    }

    private fun shareSelection() {
        selection.selectedImageRect()?.let { rect ->
            callbacks.onShareImage(rect)
            return
        }
        val text = selection.selectedText()
        if (text.isBlank()) return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        context.startActivity(Intent.createChooser(intent, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    companion object {
        private const val TAG = "SelectActionMode"
        private const val ID_LENS = android.R.id.textAssist
        private const val ID_SAVE = 1
        private const val ID_COPY = 2
        private const val ID_SHARE = 3
        private const val ID_SELECT_ALL = 4
        private const val ID_SMART_BASE = 100
        private const val ID_PROCESS_TEXT_BASE = 200
    }
}
