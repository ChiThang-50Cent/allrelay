package com.allrelay.daemon.control;

import com.allrelay.daemon.FakeContext;
import com.allrelay.daemon.util.Command;
import com.allrelay.daemon.util.Ln;
import com.allrelay.daemon.util.Settings;
import com.allrelay.daemon.util.SettingsException;
import com.allrelay.daemon.wrappers.ServiceManager;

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

    // Time for the system to start the keyboard once selected
    private static final long SELECT_TIMEOUT_MS = 3000;
    // Time for the focused text field to be bound to the keyboard once selected
    private static final long EDITOR_TIMEOUT_MS = 1000;
    private static final int MAX_SELECT_ATTEMPTS = 3;

    // The app selects the previous keyboard back if this process dies
    private final IBinder token = new Binder();
    private IBinder keyboard;
    private String previousImeId;
    private long editorDeadline;
    private boolean failed;
    private boolean failedWhileLocked;

    public boolean isActive() {
        return keyboard != null;
    }

    /**
     * @return {@code false} if there is no text field to edit
     */
    public boolean edit(int deleteCount, String text) {
        if (failedWhileLocked && !ServiceManager.getWindowManager().isKeyguardLocked()) {
            failed = false;
            failedWhileLocked = false;
        }
        int selectAttempts = 0;
        while (true) {
            int result = keyboard != null ? transactEdit(deleteCount, text) : RESULT_NOT_SELECTED;
            if (result == RESULT_NOT_SELECTED) {
                // The keyboard is not selected yet, or the user selected another one since the last edit, or the system selected the previous one
                // back just after the selection
                keyboard = null;
                if (failed || selectAttempts == MAX_SELECT_ATTEMPTS || !select()) {
                    return false;
                }
                ++selectAttempts;
            } else if (result == RESULT_NO_EDITOR && SystemClock.uptimeMillis() < editorDeadline) {
                SystemClock.sleep(20);
            } else {
                return result == RESULT_DONE;
            }
        }
    }

    private boolean select() {
        try {
            long start = SystemClock.uptimeMillis();
            String currentImeId = getSelectedImeId();
            if (!IME_ID.equals(currentImeId)) {
                previousImeId = currentImeId;
            }
            Command.exec("ime", "enable", IME_ID);

            Bundle extras = new Bundle();
            extras.putBinder(EXTRA_BINDER, token);
            Bundle result;
            do {
                if (SystemClock.uptimeMillis() - start > SELECT_TIMEOUT_MS) {
                    throw new IllegalStateException("the keyboard did not start");
                }
                // While it handles the change of the enabled keyboards, the system may select the previous one back a few milliseconds later. So
                // select the keyboard again until it is started and still selected.
                Command.exec("ime", "set", IME_ID);
                result = FakeContext.get().getContentResolver().call(AUTHORITY, METHOD_CONNECT, previousImeId, extras);
            } while (result == null || !IME_ID.equals(getSelectedImeId()));
            keyboard = result.getBinder(EXTRA_BINDER);
            // If this keyboard was already selected (after a crash), only the app knows the previous one
            previousImeId = result.getString(EXTRA_PREVIOUS_IME);
            editorDeadline = SystemClock.uptimeMillis() + EDITOR_TIMEOUT_MS;
            Ln.i("PC keyboard selected in " + (SystemClock.uptimeMillis() - start) + "ms");
            return true;
        } catch (Exception e) {
            Ln.e("Could not select the PC keyboard, only basic characters can be typed", e);
            failed = true;
            // The system does not start any keyboard on the lock screen: try again once unlocked
            failedWhileLocked = ServiceManager.getWindowManager().isKeyguardLocked();
            restore();
            return false;
        }
    }

    private static String getSelectedImeId() throws SettingsException {
        return Settings.getValue(Settings.TABLE_SECURE, "default_input_method");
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
            if (IME_ID.equals(getSelectedImeId())) {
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
