/*
 * Copyright (C) 2019-2026 The LineageOS Project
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
package com.android.launcher3.lineage.trust;

import android.app.ActionBar;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Resources;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.MenuItem;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.fragment.app.FragmentActivity;
import androidx.preference.CheckBoxPreference;
import androidx.preference.PreferenceScreen;
import androidx.recyclerview.widget.RecyclerView;

import com.android.launcher3.AppFilter;
import com.android.launcher3.LauncherAppState;
import com.android.launcher3.R;
import com.android.launcher3.lineage.trust.db.TrustDatabaseHelper;
import com.android.settingslib.widget.SettingsBasePreferenceFragment;
import com.android.settingslib.widget.SettingsThemeHelper;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class TrustAppsActivity extends FragmentActivity {

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.settings_activity);

        setActionBar(findViewById(R.id.action_bar));
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);

        ActionBar actionBar = getActionBar();
        if (actionBar != null) {
            actionBar.setDisplayHomeAsUpEnabled(true);
        }

        if (savedInstanceState == null) {
            getSupportFragmentManager()
                    .beginTransaction()
                    .replace(R.id.content_frame, new TrustAppsFragment())
                    .commit();
        }
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            finish();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    @Override
    public Resources.Theme getTheme() {
        Resources.Theme theme = super.getTheme();
        if (SettingsThemeHelper.isExpressiveTheme(this)) {
            theme.applyStyle(
                    com.android.settingslib.widget.theme.R.style.Theme_SubSettingsBase_Expressive,
                    true);
        }
        return theme;
    }

    public static class TrustAppsFragment extends SettingsBasePreferenceFragment {

        private final ExecutorService mExecutor = Executors.newSingleThreadExecutor();
        private final Handler mMainHandler = new Handler(Looper.getMainLooper());

        private TrustDatabaseHelper mDbHelper;

        @Override
        public void onCreatePreferences(@Nullable Bundle savedInstanceState,
                @Nullable String rootKey) {
            final Context context = requireContext();
            mDbHelper = TrustDatabaseHelper.getInstance(context);
            setPreferenceScreen(getPreferenceManager().createPreferenceScreen(context));
            loadApps();
        }

        @Override
        public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
            super.onViewCreated(view, savedInstanceState);
            final RecyclerView listView = getListView();
            if (listView != null) {
                listView.setClipToPadding(false);
                ViewCompat.setOnApplyWindowInsetsListener(listView, (v, windowInsets) -> {
                    Insets insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars());
                    v.setPadding(v.getPaddingLeft(), v.getPaddingTop(),
                            v.getPaddingRight(), insets.bottom);
                    return WindowInsetsCompat.CONSUMED;
                });
            }
        }

        @Override
        public void onDestroy() {
            super.onDestroy();
            mExecutor.shutdownNow();
        }

        private void loadApps() {
            final Context context = getContext();
            if (context == null) {
                return;
            }
            final Context appContext = context.getApplicationContext();

            mExecutor.execute(() -> {
                final PackageManager pm = appContext.getPackageManager();
                final AppFilter appFilter = new AppFilter(appContext);

                final Intent filter = new Intent(Intent.ACTION_MAIN, null);
                filter.addCategory(Intent.CATEGORY_LAUNCHER);

                final List<ResolveInfo> apps = pm.queryIntentActivities(
                        filter, PackageManager.GET_META_DATA);

                final Set<String> seenPackages = new HashSet<>();
                final List<AppEntry> entries = new ArrayList<>();

                for (ResolveInfo app : apps) {
                    if (!appFilter.shouldShowApp(app.activityInfo.getComponentName())) {
                        continue;
                    }
                    final String pkgName = app.activityInfo.packageName;
                    if (!seenPackages.add(pkgName)) {
                        continue;
                    }
                    final CharSequence labelCs = app.loadLabel(pm);
                    final String label = TextUtils.isEmpty(labelCs) ? pkgName : labelCs.toString();
                    final Drawable icon = app.loadIcon(pm);
                    final boolean isHidden = mDbHelper.isPackageHidden(pkgName);
                    entries.add(new AppEntry(pkgName, label, icon, isHidden));
                }

                final Collator collator = Collator.getInstance();
                Collections.sort(entries, (a, b) -> collator.compare(a.label, b.label));

                mMainHandler.post(() -> {
                    if (!isAdded() || getPreferenceScreen() == null) {
                        return;
                    }
                    populatePreferences(entries);
                });
            });
        }

        private void populatePreferences(List<AppEntry> entries) {
            final PreferenceScreen screen = getPreferenceScreen();
            if (screen == null) {
                return;
            }
            screen.removeAll();

            final Context prefContext = getPreferenceManager().getContext();
            for (AppEntry entry : entries) {
                final CheckBoxPreference pref = new CheckBoxPreference(prefContext);
                pref.setKey(entry.packageName);
                pref.setPersistent(false);
                pref.setTitle(entry.label);
                pref.setIcon(entry.icon);
                pref.setChecked(entry.isHidden);
                pref.setOnPreferenceChangeListener((preference, newValue) -> {
                    final boolean hidden = (Boolean) newValue;
                    final Context appContext = requireContext().getApplicationContext();
                    mExecutor.execute(() -> {
                        if (hidden) {
                            mDbHelper.addHiddenApp(entry.packageName);
                        } else {
                            mDbHelper.removeHiddenApp(entry.packageName);
                        }
                        mMainHandler.post(() ->
                                LauncherAppState.INSTANCE.get(appContext)
                                        .getModel().reloadIfActive());
                    });
                    return true;
                });
                screen.addPreference(pref);
            }
        }

        private static final class AppEntry {
            final String packageName;
            final String label;
            final Drawable icon;
            final boolean isHidden;

            AppEntry(String packageName, String label, Drawable icon, boolean isHidden) {
                this.packageName = packageName;
                this.label = label;
                this.icon = icon;
                this.isHidden = isHidden;
            }
        }
    }
}
