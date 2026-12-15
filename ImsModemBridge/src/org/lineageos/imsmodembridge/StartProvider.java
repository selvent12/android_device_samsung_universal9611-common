/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.imsmodembridge;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.android.internal.telephony.Phone;
import com.android.internal.telephony.PhoneFactory;

/** Has no content. Starts one {@link ModemBridge} per phone once telephony is up. */
public class StartProvider extends ContentProvider {
    static final String TAG = "ImsModemBridge";

    private static final int RETRY_MS = 1000;

    @Override
    public boolean onCreate() {
        new Handler(Looper.getMainLooper()).post(this::start);
        return true;
    }

    private void start() {
        Phone[] phones;
        try {
            phones = PhoneFactory.getPhones();
        } catch (IllegalStateException e) {
            // Providers are created before telephony
            new Handler(Looper.getMainLooper()).postDelayed(this::start, RETRY_MS);
            return;
        }
        for (Phone phone : phones) {
            new ModemBridge(phone).start();
        }
        Log.i(TAG, "Started for " + phones.length + " phones");
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args,
            String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        return 0;
    }
}
