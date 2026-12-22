package com.genymobile.scrcpy.control;

import com.genymobile.scrcpy.AndroidVersions;
import com.genymobile.scrcpy.FakeContext;
import com.genymobile.scrcpy.util.Command;
import com.genymobile.scrcpy.util.Ln;
import com.genymobile.scrcpy.util.Settings;

import android.annotation.TargetApi;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;

import java.io.Closeable;

/**
 * Edits the focused text field of the phone through the keyboard (input method) of the AllRelay app.
 *
 * <p>Key events cannot express all the characters (Vietnamese or emojis for example). The keyboard is selected when the user starts
 * typing on the PC, and the previous one is selected back at the end of the session.
 *
 * <p>The protocol must be consistent with PcKeyboardService in the Android app.
 */
public final class PcKeyboard implements Closeable {

    private static final String IME_ID = "com.allrelay.app/.PcKeyboardService";
    private static final String AUTHORITY = "com.allrelay.app.keyboard";
    private static final String METHOD_CONNECT = "connect";
    private static final String EXTRA_BINDER = "binder";
    private static final String EXTRA_PREVIOUS_IME = "previousIme";

    private static final int TRANSACTION_EDIT = IBinder.FIRST_CALL_TRANSACTION;
    private static final int RESULT_NO_EDITOR = 0;
    private static final int RESULT_DONE = 1;
    private static final int RESULT_NOT_SELECTED = 2;

    // Time for the focused text field to be bound to the keyboard once selected
    private static final long EDITOR_TIMEOUT_MS = 1000;

    // The app selects the previous keyboard back if this process dies
    private final IBinder token = new Binder();
    private IBinder keyboard;
    private String previousImeId;
    private boolean failed;

    public boolean isActive() {
        return keyboard != null;
    }

    /**
     * @return {@code false} if there is no text field to edit
     */
    public boolean edit(int deleteCount, String text) {
        if (keyboard != null) {
            int result = transactEdit(deleteCount, text);
            if (result != RESULT_NOT_SELECTED) {
                return result == RESULT_DONE;
            }
            // The user selected another keyboard since the last edit
            keyboard = null;
        }

        if (failed || !select()) {
            return false;
        }
        long deadline = SystemClock.uptimeMillis() + EDITOR_TIMEOUT_MS;
        int result;
        while ((result = transactEdit(deleteCount, text)) == RESULT_NO_EDITOR && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(20);
        }
        return result == RESULT_DONE;
    }

    @TargetApi(AndroidVersions.API_29_ANDROID_10)
    private boolean select() {
        try {
            long start = SystemClock.uptimeMillis();
            String currentImeId = Settings.getValue(Settings.TABLE_SECURE, "default_input_method");
            if (!IME_ID.equals(currentImeId)) {
                previousImeId = currentImeId;
            }
            Command.exec("ime", "enable", IME_ID);
            Command.exec("ime", "set", IME_ID);

            Bundle extras = new Bundle();
            extras.putBinder(EXTRA_BINDER, token);
            Bundle result = FakeContext.get().getContentResolver().call(AUTHORITY, METHOD_CONNECT, previousImeId, extras);
            keyboard = result != null ? result.getBinder(EXTRA_BINDER) : null;
            if (keyboard == null) {
                throw new IllegalStateException("the keyboard did not start");
            }
            // If this keyboard was already selected (after a crash), only the app knows the previous one
            previousImeId = result.getString(EXTRA_PREVIOUS_IME);
            Ln.i("PC keyboard selected in " + (SystemClock.uptimeMillis() - start) + "ms");
            return true;
        } catch (Exception e) {
            Ln.e("Could not select the PC keyboard, only basic characters can be typed", e);
            failed = true;
            restore();
            return false;
        }
    }

    private int transactEdit(int deleteCount, String text) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInt(deleteCount);
            data.writeString(text);
            if (!keyboard.transact(TRANSACTION_EDIT, data, reply, 0)) {
                return RESULT_NOT_SELECTED;
            }
            reply.readException();
            return reply.readInt();
        } catch (RemoteException e) {
            return RESULT_NOT_SELECTED;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void restore() {
        if (previousImeId == null) {
            return;
        }
        // The thread is interrupted to end the session, but the commands below must be executed
        Thread.interrupted();
        try {
            // Do not override the choice of the user
            if (IME_ID.equals(Settings.getValue(Settings.TABLE_SECURE, "default_input_method"))) {
                Command.exec("ime", "set", previousImeId);
            }
            Command.exec("ime", "disable", IME_ID);
            Ln.i("Phone keyboard restored");
        } catch (Exception e) {
            Ln.e("Could not restore the phone keyboard", e);
        }
        previousImeId = null;
    }

    @Override
    public void close() {
        keyboard = null;
        restore();
    }
}
