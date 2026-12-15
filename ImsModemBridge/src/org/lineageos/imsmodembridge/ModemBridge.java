/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.imsmodembridge;

import static org.lineageos.imsmodembridge.StartProvider.TAG;

import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.telecom.VideoProfile;
import android.telephony.TelephonyManager;
import android.telephony.ims.stub.ImsRegistrationImplBase;
import android.text.TextUtils;
import android.util.Log;

import com.android.internal.telephony.Call;
import com.android.internal.telephony.Connection;
import com.android.internal.telephony.Phone;
import com.android.internal.telephony.imsphone.ImsPhone;

import java.util.ArrayList;
import java.util.List;

import vendor.samsung.hardware.radio.network.ISehRadioNetwork;
import vendor.samsung.hardware.radio.network.SehImsCall;

/**
 * Tells the Samsung modem about IMS registration and IMS calls, as the stock IMS service and
 * telephony do. The Samsung RIL has no IRadioIms, so without this the modem does not know that a
 * VoLTE call is active, and moves to 2G without handing the call over (SRVCC).
 */
class ModemBridge extends Handler {
    private static final int EVENT_RIL_CONNECTED = 1;
    private static final int EVENT_REGISTRATION_CHANGED = 2;
    private static final int EVENT_CALLS_CHANGED = 3;
    private static final int EVENT_CHECK = 4;

    /** Catches IMS phones that are created later, and events that were not delivered. */
    private static final int CHECK_IDLE_MS = 30 * 1000;
    private static final int CHECK_IN_CALL_MS = 1000;

    private static final int MAX_CALLS = 9;

    // ISehRadioChannel: carries the messages of the stock IMS service to the RIL
    private static final String CHANNEL = "vendor.samsung.hardware.radio.channel.ISehRadioChannel";
    private static final int CHANNEL_SEND = IBinder.FIRST_CALL_TRANSACTION + 1;

    private static final int MSG_MAIN_IMS = 0x70;
    private static final int MSG_SUB_REGISTRATION = 0x01;
    private static final int MSG_SUB_PREFERENCE = 0x06;
    private static final int MSG_TYPE_NOTIFICATION = 3;

    // Registration message
    private static final int REGISTRATION_LENGTH = 268;
    private static final int REGISTRATION_RAT_OFFSET = 267;
    private static final int FEATURE_VOICE = 1;
    private static final int FEATURE_SMS = 2;
    private static final int PDN_WIFI = 1;
    private static final int PDN_IMS = 11;

    /** IMS voice preferred on LTE, CS voice on 2G and 3G. The rest are the RIL's defaults. */
    private static final byte[] PREFERENCE = {
        0, 0, 0, 0, // SMS: format, over IMS, write to UICC, fallback
        3, // E-UTRAN voice domain: IMS preferred, CS secondary
        1, // UTRAN voice domain: CS only
        1, // SS domain
        1, // USSD domain: CS
        1, // Emergency call preference: CS
        0, 0, 0, // SS CSFB, IMS support type, SRVCC version
        1, // VoLTE roaming
        3, // Notification type
    };

    // SehImsCall.type
    private static final int TYPE_VOICE = 1;
    private static final int TYPE_VIDEO = 1 << 1;
    private static final int TYPE_EMERGENCY = 1 << 3;
    private static final int TYPE_WIFI = 1 << 4;

    /** Tells the RIL that the call is from the IMS service. It ignores calls without this. */
    private static final String FROM_IMS_SERVICE = "-Y";

    private final Phone mPhone;
    private final String mLogPrefix;

    private ImsPhone mImsPhone;
    private int mSerial;

    /** Network type of the registration the modem knows about, 0 if none, -1 if not sent yet. */
    private int mSentRat = -1;
    /** Text form of the call list the modem knows about, null if not sent yet. */
    private String mSentCalls;

    ModemBridge(Phone phone) {
        super(Looper.getMainLooper());
        mPhone = phone;
        mLogPrefix = "[" + phone.getPhoneId() + "] ";
    }

    void start() {
        mPhone.mCi.registerForRilConnected(this, EVENT_RIL_CONNECTED, null);
        sendEmptyMessage(EVENT_CHECK);
    }

    @Override
    public void handleMessage(Message msg) {
        // This runs in the phone process: never let it crash
        try {
            if (msg.what == EVENT_RIL_CONNECTED) {
                mSentRat = -1;
                mSentCalls = null;
            }
            update();
        } catch (RuntimeException e) {
            Log.e(TAG, mLogPrefix + "Update failed", e);
        }
        removeMessages(EVENT_CHECK);
        sendEmptyMessageDelayed(EVENT_CHECK,
                TextUtils.isEmpty(mSentCalls) ? CHECK_IDLE_MS : CHECK_IN_CALL_MS);
    }

    private void update() {
        ImsPhone imsPhone = (ImsPhone) mPhone.getImsPhone();
        if (imsPhone != mImsPhone) {
            if (mImsPhone != null) {
                mImsPhone.unregisterForImsRegistrationChanges(this);
                mImsPhone.unregisterForPreciseCallStateChanged(this);
            }
            mImsPhone = imsPhone;
            if (imsPhone != null) {
                imsPhone.registerForImsRegistrationChanges(this, EVENT_REGISTRATION_CHANGED, null);
                imsPhone.registerForPreciseCallStateChanged(this, EVENT_CALLS_CHANGED, null);
            }
        }
        updateRegistration();
        updateCalls();
    }

    private void updateRegistration() {
        int rat = getRegistrationRat();
        // Also send the first state if there is no registration: the modem keeps the old one when
        // only this process or the RIL restarts
        if (rat == mSentRat) {
            return;
        }
        boolean wifi = rat == TelephonyManager.NETWORK_TYPE_IWLAN;
        byte[] body = new byte[REGISTRATION_LENGTH];
        if (rat != 0) {
            if (!sendToRil(MSG_SUB_PREFERENCE, PREFERENCE)) {
                return;
            }
            body[0] = 1;
            body[1] = FEATURE_VOICE | FEATURE_SMS;
        }
        body[2] = (byte) (wifi ? PDN_WIFI : PDN_IMS);
        body[REGISTRATION_RAT_OFFSET] =
                (byte) (rat != 0 ? rat : TelephonyManager.NETWORK_TYPE_LTE);
        if (sendToRil(MSG_SUB_REGISTRATION, body)) {
            Log.i(TAG, mLogPrefix + "Registration: " + rat);
            mSentRat = rat;
        }
    }

    private int getRegistrationRat() {
        if (mImsPhone == null || !mImsPhone.isImsRegistered()) {
            return 0;
        }
        return switch (mImsPhone.getImsRegistrationTech()) {
            case ImsRegistrationImplBase.REGISTRATION_TECH_LTE ->
                    TelephonyManager.NETWORK_TYPE_LTE;
            case ImsRegistrationImplBase.REGISTRATION_TECH_NR ->
                    TelephonyManager.NETWORK_TYPE_NR;
            case ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN,
                    ImsRegistrationImplBase.REGISTRATION_TECH_CROSS_SIM ->
                    TelephonyManager.NETWORK_TYPE_IWLAN;
            default -> 0;
        };
    }

    private void updateCalls() {
        List<SehImsCall> calls = new ArrayList<>();
        if (mImsPhone != null) {
            addCalls(calls, mImsPhone.getRingingCall());
            addCalls(calls, mImsPhone.getForegroundCall());
            addCalls(calls, mImsPhone.getBackgroundCall());
        }

        StringBuilder key = new StringBuilder();
        StringBuilder log = new StringBuilder();
        for (SehImsCall call : calls) {
            String state = call.state + "/" + call.type + "/" + call.isMt + "/" + call.isMpty;
            key.append(state).append('/').append(call.number).append(' ');
            log.append(state).append(' ');
        }
        if (key.toString().equals(mSentCalls)) {
            return;
        }

        IBinder binder = ServiceManager.checkService(ISehRadioNetwork.DESCRIPTOR + "/slot"
                + (mPhone.getPhoneId() + 1));
        if (binder == null) {
            Log.w(TAG, mLogPrefix + "No network service");
            return;
        }
        try {
            ISehRadioNetwork.Stub.asInterface(binder)
                    .setImsCallList(++mSerial, calls.toArray(new SehImsCall[0]));
            Log.i(TAG, mLogPrefix + "Calls: " + (calls.isEmpty() ? "none" : log));
            mSentCalls = key.toString();
        } catch (RemoteException e) {
            Log.w(TAG, mLogPrefix + "Cannot send the calls", e);
        }
    }

    private void addCalls(List<SehImsCall> calls, Call imsCall) {
        for (Connection connection : imsCall.getConnections()) {
            int state = toRilState(connection.getState());
            if (state < 0 || calls.size() >= MAX_CALLS) {
                continue;
            }
            SehImsCall call = new SehImsCall();
            call.state = state;
            call.type = VideoProfile.isVideo(connection.getVideoState())
                    ? TYPE_VIDEO : TYPE_VOICE;
            if (connection.isEmergencyCall()) {
                call.type |= TYPE_EMERGENCY;
            }
            if (connection.isWifi()) {
                call.type |= TYPE_WIFI;
            }
            call.isMt = connection.isIncoming() ? 1 : 0;
            call.isMpty = connection.isMultiparty() ? 1 : 0;
            String number = connection.getAddress();
            // The RIL needs at least one character before the suffix
            call.number = (TextUtils.isEmpty(number) ? "0" : number) + FROM_IMS_SERVICE;
            calls.add(call);
        }
    }

    private static int toRilState(Call.State state) {
        return switch (state) {
            case ACTIVE -> 0;
            case HOLDING -> 1;
            case DIALING -> 2;
            case ALERTING -> 3;
            case INCOMING -> 4;
            case WAITING -> 5;
            default -> -1;
        };
    }

    /** Sends a message of the stock IMS service: length, 2 unused, main, sub, type, body. */
    private boolean sendToRil(int sub, byte[] body) {
        int length = 7 + body.length;
        byte[] message = new byte[length];
        message[0] = (byte) length;
        message[1] = (byte) (length >> 8);
        message[4] = MSG_MAIN_IMS;
        message[5] = (byte) sub;
        message[6] = MSG_TYPE_NOTIFICATION;
        System.arraycopy(body, 0, message, 7, body.length);

        IBinder binder = ServiceManager.checkService(CHANNEL
                + (mPhone.getPhoneId() == 0 ? "/imsd" : "/imsd" + (mPhone.getPhoneId() + 1)));
        if (binder == null) {
            Log.w(TAG, mLogPrefix + "No channel service");
            return false;
        }
        Parcel data = Parcel.obtain(binder);
        try {
            data.writeInterfaceToken(CHANNEL);
            data.writeByteArray(message);
            return binder.transact(CHANNEL_SEND, data, null, IBinder.FLAG_ONEWAY);
        } catch (RemoteException e) {
            Log.w(TAG, mLogPrefix + "Cannot send message " + sub, e);
            return false;
        } finally {
            data.recycle();
        }
    }
}
