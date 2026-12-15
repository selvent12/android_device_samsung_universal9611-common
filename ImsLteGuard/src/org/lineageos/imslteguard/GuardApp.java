/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.imslteguard;

import android.app.Application;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.UserHandle;
import android.provider.Settings;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.util.Log;
import android.util.SparseArray;

import java.util.List;
import java.util.concurrent.Executor;

/**
 * Keeps VoLTE calls on LTE on modems that are never told about the AP IMS
 * registration (no IRadioIms). Such a voice-centric modem regards LTE as
 * having no voice service and periodically reselects to 2G, which silences
 * running VoLTE calls since SRVCC cannot happen. While IMS voice is
 * registered over LTE, 2G is disallowed; when LTE or IMS goes away, 2G is
 * allowed again so circuit-switched calls keep working.
 *
 * ImsModemBridge tells the modem about the registration and the calls, so this
 * is off by default. To turn it on, for example to compare, and reboot:
 *   adb shell settings put global ims_lte_guard 1
 * While off, it only allows 2G once for each subscription: the restriction of
 * an earlier version is stored by telephony and would stay forever.
 */
public class GuardApp extends Application {
    static final String TAG = "ImsLteGuard";

    private static final String SETTING_ENABLED = "ims_lte_guard";
    private static final String PREFS_RELEASED = "released";
    private static final long RELEASE_RETRY_MS = 10_000;

    private final SparseArray<SubGuard> mGuards = new SparseArray<>();
    private Handler mHandler;
    private Executor mExecutor;
    private SubscriptionManager mSubscriptionManager;
    private boolean mEnabled;
    private final Runnable mRelease = this::releaseSubscriptions;

    @Override
    public void onCreate() {
        super.onCreate();
        if (UserHandle.myUserId() != UserHandle.USER_SYSTEM) {
            return;
        }
        HandlerThread thread = new HandlerThread(TAG);
        thread.start();
        mHandler = new Handler(thread.getLooper());
        mExecutor = mHandler::post;
        mSubscriptionManager = getSystemService(SubscriptionManager.class);
        mEnabled = Settings.Global.getInt(getContentResolver(), SETTING_ENABLED, 0) != 0;
        mSubscriptionManager.addOnSubscriptionsChangedListener(mExecutor,
                new SubscriptionManager.OnSubscriptionsChangedListener() {
                    @Override
                    public void onSubscriptionsChanged() {
                        update();
                    }
                });
        mHandler.post(this::update);
        Log.i(TAG, mEnabled ? "started" : "off");
    }

    /** Keep 2G available for a circuit-switched USSD request on this subscription. */
    void onUssdStarting(int subId) {
        if (mHandler == null) {
            return;
        }
        mHandler.post(() -> {
            SubGuard guard = mGuards.get(subId);
            if (guard != null) {
                guard.startUssdHold();
            }
        });
    }

    private void update() {
        if (mEnabled) {
            updateSubscriptions();
        } else {
            releaseSubscriptions();
        }
    }

    private SharedPreferences getReleased() {
        return createDeviceProtectedStorageContext()
                .getSharedPreferences(PREFS_RELEASED, MODE_PRIVATE);
    }

    /** Allow 2G once. After that the setting belongs to the user. */
    private void releaseSubscriptions() {
        mHandler.removeCallbacks(mRelease);
        List<SubscriptionInfo> infos = mSubscriptionManager.getActiveSubscriptionInfoList();
        if (infos == null) {
            return;
        }
        SharedPreferences released = getReleased();
        for (SubscriptionInfo info : infos) {
            String key = Integer.toString(info.getSubscriptionId());
            if (released.getBoolean(key, false)) {
                continue;
            }
            if (SubGuard.allow2g(this, info.getSubscriptionId())) {
                released.edit().putBoolean(key, true).apply();
            } else {
                mHandler.postDelayed(mRelease, RELEASE_RETRY_MS);
            }
        }
    }

    private void updateSubscriptions() {
        List<SubscriptionInfo> infos = mSubscriptionManager.getActiveSubscriptionInfoList();
        SparseArray<SubGuard> keep = new SparseArray<>();
        if (infos != null) {
            for (SubscriptionInfo info : infos) {
                int subId = info.getSubscriptionId();
                SubGuard guard = mGuards.get(subId);
                if (guard == null) {
                    // Release it again if the guard is turned off later
                    getReleased().edit().remove(Integer.toString(subId)).apply();
                    guard = new SubGuard(this, subId, mHandler, mExecutor);
                    guard.start();
                }
                keep.put(subId, guard);
            }
        }
        for (int i = 0; i < mGuards.size(); i++) {
            if (keep.get(mGuards.keyAt(i)) == null) {
                mGuards.valueAt(i).stop();
            }
        }
        mGuards.clear();
        for (int i = 0; i < keep.size(); i++) {
            mGuards.put(keep.keyAt(i), keep.valueAt(i));
        }
    }
}
