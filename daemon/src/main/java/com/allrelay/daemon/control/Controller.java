/*
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 *
 * This file comes from scrcpy 5.2 <https://github.com/Genymobile/scrcpy>, and has been modified for AllRelay.
 * Licensed under the Apache License, Version 2.0 (see daemon/LICENSE).
 */
package com.allrelay.daemon.control;

import com.allrelay.daemon.AsyncProcessor;
import com.allrelay.daemon.CleanUp;
import com.allrelay.daemon.Options;
import com.allrelay.daemon.device.Device;
import com.allrelay.daemon.model.Point;
import com.allrelay.daemon.model.Position;
import com.allrelay.daemon.util.Ln;
import com.allrelay.daemon.video.CaptureControl;
import com.allrelay.daemon.video.SurfaceCapture;
import com.allrelay.daemon.wrappers.ClipboardManager;
import com.allrelay.daemon.wrappers.InputManager;
import com.allrelay.daemon.wrappers.ServiceManager;

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.io.IOException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class Controller implements AsyncProcessor {

    private static final int DEFAULT_DEVICE_ID = 0;

    // Value of the pointerId field in touch messages
    private static final int POINTER_ID_MOUSE = -1;

    // Interval between simulated user activity events
    private static final long KEEP_ACTIVE_INTERVAL_MS = 4000;

    // Delay for the encoder to produce a requested key frame before restarting the capture
    private static final long KEY_FRAME_TIMEOUT_MS = 500;

    // A clipboard change notified within this delay after we set the same text is our own change
    private static final long CLIPBOARD_ECHO_MS = 1000;

    private static final ScheduledExecutorService EXECUTOR = Executors.newSingleThreadScheduledExecutor();

    private Thread thread;
    private Thread keepActiveThread;

    private final PcKeyboard pcKeyboard = new PcKeyboard();

    private final ControlChannel controlChannel;
    private final CleanUp cleanUp;
    private final DeviceMessageSender sender;
    private final boolean powerOn;
    private final boolean keepActive;

    private final KeyCharacterMap charMap = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);

    private final Object clipboardLock = new Object();
    private String lastSetClipboardText;
    private long lastSetClipboardTime;
    private android.content.ClipboardManager.OnPrimaryClipChangedListener clipboardListener;

    // Set by the screen stream
    private volatile PositionMapper positionMapper;

    private long lastTouchDown;
    private final PointersState pointersState = new PointersState();
    private final MotionEvent.PointerProperties[] pointerProperties = new MotionEvent.PointerProperties[PointersState.MAX_POINTERS];
    private final MotionEvent.PointerCoords[] pointerCoords = new MotionEvent.PointerCoords[PointersState.MAX_POINTERS];

    private boolean keepDisplayPowerOff;

    // Used for requesting a key frame on RESET_VIDEO message
    private volatile SurfaceCapture surfaceCapture;

    public Controller(ControlChannel controlChannel, CleanUp cleanUp, Options options) {
        this.controlChannel = controlChannel;
        this.cleanUp = cleanUp;
        this.powerOn = options.getPowerOn();
        this.keepActive = options.getKeepActive();
        initPointers();
        sender = new DeviceMessageSender(controlChannel);

        // Synchronize Android clipboard to the computer automatically
        ClipboardManager clipboardManager = ServiceManager.getClipboardManager();
        if (clipboardManager != null) {
            clipboardListener = () -> {
                String text = Device.getClipboardText();
                if (text != null && !isOwnClipboardChange(text)) {
                    DeviceMessage msg = DeviceMessage.createClipboard(text);
                    sender.send(msg);
                }
            };
            clipboardManager.addPrimaryClipChangedListener(clipboardListener);
        } else {
            Ln.w("No clipboard manager, copy-paste between device and computer will not work");
        }
    }

    public void setPositionMapper(PositionMapper positionMapper) {
        this.positionMapper = positionMapper;
    }

    public void setSurfaceCapture(SurfaceCapture surfaceCapture) {
        this.surfaceCapture = surfaceCapture;
    }

    private void initPointers() {
        for (int i = 0; i < PointersState.MAX_POINTERS; ++i) {
            MotionEvent.PointerProperties props = new MotionEvent.PointerProperties();
            props.toolType = MotionEvent.TOOL_TYPE_FINGER;

            MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
            coords.orientation = 0;
            coords.size = 0;

            pointerProperties[i] = props;
            pointerCoords[i] = coords;
        }
    }

    private void control() throws IOException {
        // on start, power on the device
        if (powerOn && !Device.isScreenOn(Device.MAIN_DISPLAY_ID)) {
            Device.pressReleaseKeycode(KeyEvent.KEYCODE_POWER, Device.INJECT_MODE_ASYNC);

            // dirty hack
            // After POWER is injected, the device is powered on asynchronously.
            // To turn the device screen off while mirroring, the client will send a message that
            // would be handled before the device is actually powered on, so its effect would
            // be "canceled" once the device is turned back on.
            // Adding this delay prevents to handle the message before the device is actually
            // powered on.
            SystemClock.sleep(500);
        }

        boolean alive = true;
        while (!Thread.currentThread().isInterrupted() && alive) {
            alive = handleEvent();
        }
    }

    private void startKeepActiveThread() {
        keepActiveThread = new Thread(() -> {
            try {
                while (true) {
                    Thread.sleep(KEEP_ACTIVE_INTERVAL_MS);
                    Device.keepActive(Device.MAIN_DISPLAY_ID);
                }
            } catch (InterruptedException e) {
                // ignore
            } catch (Throwable e) {
                Ln.e("Keep active error", e);
            } finally {
                Ln.d("Keep active thread stopped");
            }
        });
        keepActiveThread.setName("keep-active");
        keepActiveThread.setDaemon(true);
        keepActiveThread.start();
    }

    @Override
    public void start(TerminationListener listener) {
        if (keepActive) {
            startKeepActiveThread();
        }

        thread = new Thread(() -> {
            try {
                control();
            } catch (IOException e) {
                Ln.e("Controller error", e);
            } finally {
                Ln.d("Controller stopped");
                pcKeyboard.close();
                listener.onTerminated(true);
            }
        }, "control-recv");
        thread.start();
        sender.start();
    }

    @Override
    public void stop() {
        if (clipboardListener != null) {
            ServiceManager.getClipboardManager().removePrimaryClipChangedListener(clipboardListener);
            clipboardListener = null;
        }
        if (keepActiveThread != null) {
            keepActiveThread.interrupt();
        }
        if (thread != null) {
            thread.interrupt();
        }
        sender.stop();
    }

    @Override
    public void join() throws InterruptedException {
        if (thread != null) {
            thread.join();
        }
        // The receive thread may exit naturally on EOF when the client closes
        // the control socket. In that case, explicitly stop the sender thread
        // before joining it, otherwise it may block forever on queue.take().
        sender.stop();
        sender.join();
    }

    private boolean handleEvent() throws IOException {
        ControlMessage msg;
        try {
            msg = controlChannel.recv();
        } catch (ControlProtocolException e) {
            Ln.e("Control protocol error", e);
            return false;
        } catch (IOException e) {
            // this is expected on close
            return false;
        }

        int type = msg.getType();
        switch (type) {
            case ControlMessage.TYPE_INJECT_KEYCODE:
                injectKeycode(msg.getAction(), msg.getKeycode(), msg.getRepeat(), msg.getMetaState());
                break;
            case ControlMessage.TYPE_INJECT_TEXT:
                editText(0, msg.getText());
                break;
            case ControlMessage.TYPE_EDIT_TEXT:
                editText(msg.getDeleteCount(), msg.getText());
                break;
            case ControlMessage.TYPE_INJECT_TOUCH_EVENT:
                injectTouch(msg.getAction(), msg.getPointerId(), msg.getPosition(), msg.getPressure(), msg.getActionButton(), msg.getButtons());
                break;
            case ControlMessage.TYPE_INJECT_SCROLL_EVENT:
                injectScroll(msg.getPosition(), msg.getHScroll(), msg.getVScroll(), msg.getButtons());
                break;
            case ControlMessage.TYPE_SET_CLIPBOARD:
                setClipboard(msg.getText(), msg.getPaste(), msg.getSequence());
                break;
            case ControlMessage.TYPE_SET_DISPLAY_POWER:
                setDisplayPower(msg.getOn());
                break;
            case ControlMessage.TYPE_RESET_VIDEO:
                resetVideo();
                break;
            default:
                throw new AssertionError("Unexpected message type: " + type);
        }
        return true;
    }

    private boolean injectKeycode(int action, int keycode, int repeat, int metaState) {
        if (keepDisplayPowerOff && action == KeyEvent.ACTION_UP && (keycode == KeyEvent.KEYCODE_POWER || keycode == KeyEvent.KEYCODE_WAKEUP)) {
            scheduleDisplayPowerOff();
        }
        // The keyboard edits the text without going through the input events queue, so the key must be handled before the next edit
        int injectMode = pcKeyboard.isActive() ? Device.INJECT_MODE_WAIT_FOR_FINISH : Device.INJECT_MODE_ASYNC;
        return Device.injectKeyEvent(action, keycode, repeat, metaState, injectMode);
    }

    /**
     * Replace the {@code deleteCount} characters before the cursor by {@code text}.
     */
    private void editText(int deleteCount, String text) {
        if (pcKeyboard.edit(deleteCount, text)) {
            return;
        }
        // No text field (a game or a terminal for example): send keys
        for (int i = 0; i < deleteCount; ++i) {
            Device.pressReleaseKeycode(KeyEvent.KEYCODE_DEL, Device.INJECT_MODE_WAIT_FOR_FINISH);
        }
        // Some of them (terminals) still accept from the keyboard the characters which do not exist as keys
        if (deleteCount == 0 || !pcKeyboard.edit(0, text)) {
            injectText(text);
        }
    }

    private boolean injectChar(char c) {
        String decomposed = KeyComposition.decompose(c);
        char[] chars = decomposed != null ? decomposed.toCharArray() : new char[]{c};
        KeyEvent[] events = charMap.getEvents(chars);
        if (events == null) {
            return false;
        }

        for (KeyEvent event : events) {
            if (!Device.injectEvent(event, Device.INJECT_MODE_ASYNC)) {
                return false;
            }
        }
        return true;
    }

    private int injectText(String text) {
        int successCount = 0;
        for (char c : text.toCharArray()) {
            if (!injectChar(c)) {
                Ln.w("Could not inject char u+" + String.format("%04x", (int) c));
                continue;
            }
            successCount++;
        }
        return successCount;
    }

    /**
     * Return the position on the device, or {@code null} if the event must be ignored.
     */
    private Point getEventPoint(Position position) {
        PositionMapper mapper = positionMapper;
        if (mapper == null) {
            // No screen stream, use the raw coordinates
            return position.getPoint();
        }

        Point point = mapper.map(position);
        if (point == null && Ln.isEnabled(Ln.Level.VERBOSE)) {
            Ln.v("Ignore positional event generated for size " + position.getScreenSize() + " (current size is " + mapper.getVideoSize() + ")");
        }
        return point;
    }

    private boolean injectTouch(int action, long pointerId, Position position, float pressure, int actionButton, int buttons) {
        long now = SystemClock.uptimeMillis();

        Point point = getEventPoint(position);
        if (point == null) {
            return false;
        }

        int pointerIndex = pointersState.getPointerIndex(pointerId);
        if (pointerIndex == -1) {
            Ln.w("Too many pointers for touch event");
            return false;
        }
        Pointer pointer = pointersState.get(pointerIndex);
        pointer.setPoint(point);
        pointer.setPressure(pressure);

        int source;
        boolean activeSecondaryButtons = ((actionButton | buttons) & ~MotionEvent.BUTTON_PRIMARY) != 0;
        if (pointerId == POINTER_ID_MOUSE && (action == MotionEvent.ACTION_HOVER_MOVE || activeSecondaryButtons)) {
            // real mouse event, or event incompatible with a finger
            pointerProperties[pointerIndex].toolType = MotionEvent.TOOL_TYPE_MOUSE;
            source = InputDevice.SOURCE_MOUSE;
            pointer.setUp(buttons == 0);
        } else {
            // POINTER_ID_GENERIC_FINGER, POINTER_ID_VIRTUAL_FINGER or real touch from device
            pointerProperties[pointerIndex].toolType = MotionEvent.TOOL_TYPE_FINGER;
            source = InputDevice.SOURCE_TOUCHSCREEN;
            // Buttons must not be set for touch events
            buttons = 0;
            pointer.setUp(action == MotionEvent.ACTION_UP);
        }

        int pointerCount = pointersState.update(pointerProperties, pointerCoords);
        if (pointerCount == 1) {
            if (action == MotionEvent.ACTION_DOWN) {
                lastTouchDown = now;
            }
        } else {
            // secondary pointers must use ACTION_POINTER_* ORed with the pointerIndex
            if (action == MotionEvent.ACTION_UP) {
                action = MotionEvent.ACTION_POINTER_UP | (pointerIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
            } else if (action == MotionEvent.ACTION_DOWN) {
                action = MotionEvent.ACTION_POINTER_DOWN | (pointerIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
            }
        }

        /* If the input device is a mouse:
         *   - the first button pressed must first generate ACTION_DOWN;
         *   - all button pressed (including the first one) must generate ACTION_BUTTON_PRESS;
         *   - all button released (including the last one) must generate ACTION_BUTTON_RELEASE;
         *   - the last button released must in addition generate ACTION_UP.
         *
         * Otherwise, Chrome does not work properly: <https://github.com/Genymobile/scrcpy/issues/3635>
         */
        if (source == InputDevice.SOURCE_MOUSE) {
            if (action == MotionEvent.ACTION_DOWN) {
                if (actionButton == buttons) {
                    // First button pressed: ACTION_DOWN
                    MotionEvent downEvent = MotionEvent.obtain(lastTouchDown, now, MotionEvent.ACTION_DOWN, pointerCount, pointerProperties,
                            pointerCoords, 0, buttons, 1f, 1f, DEFAULT_DEVICE_ID, 0, source, 0);
                    if (!Device.injectEvent(downEvent, Device.INJECT_MODE_ASYNC)) {
                        return false;
                    }
                }

                // Any button pressed: ACTION_BUTTON_PRESS
                MotionEvent pressEvent = MotionEvent.obtain(lastTouchDown, now, MotionEvent.ACTION_BUTTON_PRESS, pointerCount, pointerProperties,
                        pointerCoords, 0, buttons, 1f, 1f, DEFAULT_DEVICE_ID, 0, source, 0);
                if (!InputManager.setActionButton(pressEvent, actionButton)) {
                    return false;
                }
                if (!Device.injectEvent(pressEvent, Device.INJECT_MODE_ASYNC)) {
                    return false;
                }

                return true;
            }

            if (action == MotionEvent.ACTION_UP) {
                // Any button released: ACTION_BUTTON_RELEASE
                MotionEvent releaseEvent = MotionEvent.obtain(lastTouchDown, now, MotionEvent.ACTION_BUTTON_RELEASE, pointerCount, pointerProperties,
                        pointerCoords, 0, buttons, 1f, 1f, DEFAULT_DEVICE_ID, 0, source, 0);
                if (!InputManager.setActionButton(releaseEvent, actionButton)) {
                    return false;
                }
                if (!Device.injectEvent(releaseEvent, Device.INJECT_MODE_ASYNC)) {
                    return false;
                }

                if (buttons == 0) {
                    // Last button released: ACTION_UP
                    MotionEvent upEvent = MotionEvent.obtain(lastTouchDown, now, MotionEvent.ACTION_UP, pointerCount, pointerProperties,
                            pointerCoords, 0, buttons, 1f, 1f, DEFAULT_DEVICE_ID, 0, source, 0);
                    if (!Device.injectEvent(upEvent, Device.INJECT_MODE_ASYNC)) {
                        return false;
                    }
                }

                return true;
            }
        }

        MotionEvent event = MotionEvent.obtain(lastTouchDown, now, action, pointerCount, pointerProperties, pointerCoords, 0, buttons, 1f, 1f,
                DEFAULT_DEVICE_ID, 0, source, 0);
        return Device.injectEvent(event, Device.INJECT_MODE_ASYNC);
    }

    private boolean injectScroll(Position position, float hScroll, float vScroll, int buttons) {
        long now = SystemClock.uptimeMillis();

        Point point = getEventPoint(position);
        if (point == null) {
            return false;
        }

        MotionEvent.PointerProperties props = pointerProperties[0];
        props.id = 0;

        MotionEvent.PointerCoords coords = pointerCoords[0];
        coords.x = point.getX();
        coords.y = point.getY();
        coords.setAxisValue(MotionEvent.AXIS_HSCROLL, hScroll);
        coords.setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll);

        MotionEvent event = MotionEvent.obtain(lastTouchDown, now, MotionEvent.ACTION_SCROLL, 1, pointerProperties, pointerCoords, 0, buttons, 1f, 1f,
                DEFAULT_DEVICE_ID, 0, InputDevice.SOURCE_MOUSE, 0);
        return Device.injectEvent(event, Device.INJECT_MODE_ASYNC);
    }

    /**
     * Schedule a call to set display power to off after a small delay.
     */
    private static void scheduleDisplayPowerOff() {
        EXECUTOR.schedule(() -> {
            Ln.i("Forcing display off");
            Device.setDisplayPower(false);
        }, 200, TimeUnit.MILLISECONDS);
    }

    private boolean isOwnClipboardChange(String text) {
        // The listener is called asynchronously, possibly after several changes
        synchronized (clipboardLock) {
            return text.equals(lastSetClipboardText) && SystemClock.uptimeMillis() - lastSetClipboardTime < CLIPBOARD_ECHO_MS;
        }
    }

    private boolean setClipboard(String text, boolean paste, long sequence) {
        boolean ok;
        synchronized (clipboardLock) {
            lastSetClipboardText = text;
            lastSetClipboardTime = SystemClock.uptimeMillis();
            ok = Device.setClipboardText(text);
        }
        if (ok) {
            Ln.i("Device clipboard set");
        }

        // Also press the PASTE key if requested
        if (paste) {
            Device.pressReleaseKeycode(KeyEvent.KEYCODE_PASTE, Device.INJECT_MODE_ASYNC);
        }

        if (sequence != ControlMessage.SEQUENCE_INVALID) {
            // Acknowledgement requested
            DeviceMessage msg = DeviceMessage.createAckClipboard(sequence);
            sender.send(msg);
        }

        return ok;
    }

    private void setDisplayPower(boolean on) {
        if (on && Device.isPhysicallyFolded()) {
            Ln.i("Device is physically folded; skipping display power ON to protect folded panel");
            if (cleanUp != null) {
                cleanUp.setRestoreDisplayPower(false);
            }
            return;
        }
        boolean setDisplayPowerOk = Device.setDisplayPower(on);
        if (setDisplayPowerOk) {
            keepDisplayPowerOff = !on;
            Ln.i("Device display turned " + (on ? "on" : "off"));
            if (cleanUp != null) {
                boolean mustRestoreOnExit = !on;
                cleanUp.setRestoreDisplayPower(mustRestoreOnExit);
            }
        }
    }

    private void resetVideo() {
        SurfaceCapture capture = surfaceCapture;
        CaptureControl captureControl = capture != null ? capture.getCaptureControl() : null;
        if (captureControl != null) {
            Ln.i("Key frame requested");
            long token = captureControl.requestKeyFrame();
            EXECUTOR.schedule(() -> captureControl.resetIfNoKeyFrameSince(token), KEY_FRAME_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        }
    }
}
