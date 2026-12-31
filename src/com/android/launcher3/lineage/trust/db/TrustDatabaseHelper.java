/*
 * Copyright (C) 2019 The LineageOS Project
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
package com.android.launcher3.lineage.trust.db;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.ContentObserver;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import lineageos.providers.LineageSettings;

import java.util.HashSet;
import java.util.Set;

public class TrustDatabaseHelper extends SQLiteOpenHelper {
    private static final int DATABASE_VERSION = 1;
    private static final String DATABASE_NAME = "trust_apps_db";

    private static final String TABLE_NAME = "trust_apps";
    private static final String KEY_UID = "uid";
    private static final String KEY_PKGNAME = "pkgname";
    private static final String KEY_HIDDEN = "hidden";
    private static final String KEY_PROTECTED = "protected";

    @Nullable
    private static TrustDatabaseHelper sSingleton;

    private final ContentResolver mContentResolver;
    private final Set<String> mProtectedApps = new HashSet<>();

    private TrustDatabaseHelper(@NonNull Context context) {
        super(context.getApplicationContext(), DATABASE_NAME, null, DATABASE_VERSION);
        mContentResolver = context.getApplicationContext().getContentResolver();
        updateProtectedApps();
        mContentResolver.registerContentObserver(
                LineageSettings.Secure.getUriFor(LineageSettings.Secure.PROTECTED_APPS),
                false,
                new ContentObserver(new Handler(Looper.getMainLooper())) {
                    @Override
                    public void onChange(boolean selfChange) {
                        updateProtectedApps();
                    }
                });
    }

    public static synchronized TrustDatabaseHelper getInstance(@NonNull Context context) {
        if (sSingleton == null) {
            sSingleton = new TrustDatabaseHelper(context);
        }

        return sSingleton;
    }

    private void updateProtectedApps() {
        final String value = LineageSettings.Secure.getString(
                mContentResolver, LineageSettings.Secure.PROTECTED_APPS);
        final Set<String> updated = new HashSet<>();
        if (!TextUtils.isEmpty(value)) {
            for (String pkg : value.split(",")) {
                if (!TextUtils.isEmpty(pkg)) {
                    updated.add(pkg);
                }
            }
        }
        synchronized (mProtectedApps) {
            mProtectedApps.clear();
            mProtectedApps.addAll(updated);
        }
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        String CMD_CREATE_TABLE = "CREATE TABLE " + TABLE_NAME +
                "(" +
                KEY_UID + " INTEGER PRIMARY KEY AUTOINCREMENT," +
                KEY_PKGNAME + " TEXT," +
                KEY_HIDDEN + " INTEGER DEFAULT 0," +
                KEY_PROTECTED + " INTEGER DEFAULT 0" +
                ")";
        db.execSQL(CMD_CREATE_TABLE);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
    }

    public void addHiddenApp(@NonNull String packageName) {
        if (isPackageHidden(packageName)) {
            return;
        }

        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();

        try {
            ContentValues values = new ContentValues();
            values.put(KEY_PKGNAME, packageName);
            values.put(KEY_HIDDEN, 1);

            int rows = db.update(TABLE_NAME, values, KEY_PKGNAME + " = ?",
                    new String[]{packageName});
            if (rows != 1) {
                // Entry doesn't exist, create a new one
                db.insertOrThrow(TABLE_NAME, null, values);
            }
            db.setTransactionSuccessful();
        } catch (Exception e) {
            // Ignored
        } finally {
            db.endTransaction();
        }
    }

    public void removeHiddenApp(@NonNull String packageName) {
        if (!isPackageHidden(packageName)) {
            return;
        }

        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();

        try {
            ContentValues values = new ContentValues();
            values.put(KEY_HIDDEN, 0);

            db.update(TABLE_NAME, values, KEY_PKGNAME + " = ?", new String[]{packageName});
            db.setTransactionSuccessful();
        } catch (Exception e) {
            // Ignored
        } finally {
            db.endTransaction();
        }
    }

    public boolean isPackageHidden(@NonNull String packageName) {
        String query = String.format("SELECT * FROM %s WHERE %s = ? AND %s = ?", TABLE_NAME,
                KEY_PKGNAME, KEY_HIDDEN);
        SQLiteDatabase db = getReadableDatabase();
        Cursor cursor = db.rawQuery(query, new String[]{packageName, String.valueOf(1)});
        boolean result = false;
        try {
            result = cursor.getCount() != 0;
        } catch (Exception e) {
            // Ignored
        } finally {
            if (cursor != null && !cursor.isClosed()) {
                cursor.close();
            }
        }

        return result;
    }

    public Set<String> getHiddenPackages() {
        Set<String> result = new HashSet<>();
        String query = String.format("SELECT DISTINCT %s FROM %s WHERE %s = ?",
                KEY_PKGNAME, TABLE_NAME, KEY_HIDDEN);
        SQLiteDatabase db = getReadableDatabase();
        Cursor cursor = db.rawQuery(query, new String[]{String.valueOf(1)});
        try {
            while (cursor.moveToNext()) {
                String pkg = cursor.getString(0);
                if (!TextUtils.isEmpty(pkg)) {
                    result.add(pkg);
                }
            }
        } catch (Exception e) {
            // Ignored
        } finally {
            if (cursor != null && !cursor.isClosed()) {
                cursor.close();
            }
        }

        return result;
    }

    public boolean isPackageProtected(@NonNull String packageName) {
        synchronized (mProtectedApps) {
            return mProtectedApps.contains(packageName);
        }
    }
}
