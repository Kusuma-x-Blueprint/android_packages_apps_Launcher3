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

package com.android.quickstep.util;

import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.android.quickstep.views.TaskView;
import com.android.systemui.shared.recents.model.Task;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Manages the set of package names locked in Recents.
 */
public final class TaskLockUtils {

    private static final String PREFS_NAME = "recents_locked_tasks";
    private static final String KEY_LOCKED_PACKAGES = "locked_packages";

    private TaskLockUtils() {
    }

    private static SharedPreferences getPrefs(@NonNull Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    @NonNull
    public static Set<String> getLockedPackages(@NonNull Context context) {
        Set<String> stored = getPrefs(context)
                .getStringSet(KEY_LOCKED_PACKAGES, Collections.emptySet());
        return stored != null ? new HashSet<>(stored) : new HashSet<>();
    }

    public static boolean isPackageLocked(@NonNull Context context, @Nullable String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            return false;
        }
        return getLockedPackages(context).contains(packageName);
    }

    public static boolean isTaskLocked(@NonNull Context context, @Nullable TaskView taskView) {
        if (taskView == null) {
            return false;
        }
        GroupTask groupTask = taskView.getGroupTask();
        if (groupTask == null) {
            return false;
        }
        Set<String> locked = getLockedPackages(context);
        if (locked.isEmpty()) {
            return false;
        }
        for (Task task : groupTask.getTasks()) {
            String pkg = getPackageName(task);
            if (pkg != null && locked.contains(pkg)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Toggles the lock state of {@code packageName}.
     *
     * @return {@code true} if the package is now locked, {@code false} if unlocked.
     */
    public static boolean toggleLock(@NonNull Context context, @Nullable String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            return false;
        }
        Set<String> locked = getLockedPackages(context);
        boolean nowLocked;
        if (locked.contains(packageName)) {
            locked.remove(packageName);
            nowLocked = false;
        } else {
            locked.add(packageName);
            nowLocked = true;
        }
        getPrefs(context).edit().putStringSet(KEY_LOCKED_PACKAGES, locked).apply();
        return nowLocked;
    }

    @Nullable
    public static String getPackageName(@Nullable Task task) {
        if (task == null) {
            return null;
        }
        ComponentName cn = task.getTopComponent();
        if (cn != null) {
            return cn.getPackageName();
        }
        return task.key != null ? task.key.getPackageName() : null;
    }
}
