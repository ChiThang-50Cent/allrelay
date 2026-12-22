package com.genymobile.scrcpy.video;

import com.genymobile.scrcpy.control.Controller;
import com.genymobile.scrcpy.control.PositionMapper;

/**
 * Connect the screen and control streams, which are opened and closed independently in Wi-Fi mode.
 * <p>
 * The controller needs the current capture (to request key frames) and its position mapper (to convert video coordinates to display coordinates).
 */
public final class ScreenControlBridge implements VirtualDisplayListener {

    private SurfaceCapture capture;
    private Controller controller;

    private int displayId;
    private PositionMapper positionMapper;

    public synchronized void attachCapture(SurfaceCapture newCapture) {
        capture = newCapture;
        positionMapper = null;
        if (controller != null) {
            controller.setSurfaceCapture(newCapture);
        }
    }

    public synchronized void detachCapture(SurfaceCapture oldCapture) {
        if (capture == oldCapture) {
            attachCapture(null);
        }
    }

    public synchronized void attachController(Controller newController) {
        controller = newController;
        newController.setSurfaceCapture(capture);
        if (positionMapper != null) {
            newController.onNewVirtualDisplay(displayId, positionMapper);
        }
    }

    public synchronized void detachController(Controller oldController) {
        if (controller == oldController) {
            controller = null;
        }
    }

    @Override
    public synchronized void onNewVirtualDisplay(int newDisplayId, PositionMapper newPositionMapper) {
        displayId = newDisplayId;
        positionMapper = newPositionMapper;
        if (controller != null) {
            controller.onNewVirtualDisplay(newDisplayId, newPositionMapper);
        }
    }
}
