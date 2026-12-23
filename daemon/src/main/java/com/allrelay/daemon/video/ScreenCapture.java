/*
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 *
 * This file comes from scrcpy 5.2 <https://github.com/Genymobile/scrcpy>, and has been modified for AllRelay.
 * Licensed under the Apache License, Version 2.0 (see daemon/LICENSE).
 */
package com.allrelay.daemon.video;

import com.allrelay.daemon.control.PositionMapper;
import com.allrelay.daemon.device.Device;
import com.allrelay.daemon.display.DisplayInfo;
import com.allrelay.daemon.display.DisplayMonitor;
import com.allrelay.daemon.display.DisplayProperties;
import com.allrelay.daemon.model.ConfigurationException;
import com.allrelay.daemon.model.Size;
import com.allrelay.daemon.util.Ln;
import com.allrelay.daemon.wrappers.ServiceManager;
import com.allrelay.daemon.wrappers.SurfaceControl;

import android.graphics.Rect;
import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.os.IBinder;
import android.view.Surface;

import java.util.Locale;

/**
 * Capture the main display.
 */
public class ScreenCapture extends SurfaceCapture {

    private static final String DISPLAY_NAME = "allrelay";

    private final ScreenControlBridge controlBridge;

    private VideoConstraints videoConstraints;

    private DisplayInfo displayInfo;
    private Size videoSize;

    private final DisplayMonitor displayMonitor = new DisplayMonitor();

    private IBinder display;
    private VirtualDisplay virtualDisplay;

    public ScreenCapture(ScreenControlBridge controlBridge) {
        this.controlBridge = controlBridge;
    }

    @Override
    public void init(VideoConstraints videoConstraints) {
        this.videoConstraints = videoConstraints;
        displayMonitor.start(Device.MAIN_DISPLAY_ID, props -> getCaptureControl().reset(CaptureControl.RESET_REASON_DISPLAY_PROPERTIES_CHANGED));
    }

    @Override
    public void prepare() throws ConfigurationException {
        displayInfo = ServiceManager.getDisplayManager().getDisplayInfo(Device.MAIN_DISPLAY_ID);
        if (displayInfo == null) {
            Ln.e("Main display not found");
            throw new ConfigurationException("Main display not found");
        }

        if ((displayInfo.getFlags() & DisplayInfo.FLAG_SUPPORTS_PROTECTED_BUFFERS) == 0) {
            Ln.w("Display doesn't have FLAG_SUPPORTS_PROTECTED_BUFFERS flag, mirroring can be restricted");
        }

        Size displaySize = displayInfo.getSize();
        displayMonitor.setSessionDisplayProperties(new DisplayProperties(displaySize, displayInfo.getRotation()));

        videoSize = displaySize.constrain(videoConstraints);
    }

    @Override
    public void start(Surface surface) {
        releaseDisplay();

        Size deviceSize = displayInfo.getSize();
        try {
            virtualDisplay = ServiceManager.getDisplayManager()
                    .createVirtualDisplay(DISPLAY_NAME, videoSize.getWidth(), videoSize.getHeight(), Device.MAIN_DISPLAY_ID, surface);
            Ln.d("Display: using DisplayManager API");
        } catch (Exception displayManagerException) {
            // Search for "quest " (with a space) to match "quest 2" and "quest 3", but not "quest"
            if (Build.BRAND.equalsIgnoreCase("oculus") && Build.MODEL.toLowerCase(Locale.ROOT).startsWith("quest ")) {
                // Workaround for buggy createVirtualDisplay on Quest
                try {
                    virtualDisplay = (VirtualDisplay) VirtualDisplay.class.getDeclaredConstructors()[0].newInstance(null, null, null, surface);
                } catch (ReflectiveOperationException e) {
                    Ln.e("Could not create VirtualDisplay", e);
                }
            } else {
                try {
                    // Since Android 12, secure displays could not be created with shell permissions anymore
                    display = SurfaceControl.createDisplay(DISPLAY_NAME, false);
                    setDisplaySurface(display, surface, deviceSize.toRect(), videoSize.toRect(), displayInfo.getLayerStack());
                    Ln.d("Display: using SurfaceControl API");
                } catch (Exception surfaceControlException) {
                    Ln.e("Could not create display using DisplayManager", displayManagerException);
                    Ln.e("Could not create display using SurfaceControl", surfaceControlException);
                    throw new AssertionError("Could not create display");
                }
            }
        }

        controlBridge.setPositionMapper(new PositionMapper(videoSize, deviceSize));
    }

    @Override
    public void release() {
        displayMonitor.stopAndRelease();
        releaseDisplay();
    }

    private void releaseDisplay() {
        if (display != null) {
            SurfaceControl.destroyDisplay(display);
            display = null;
        }
        if (virtualDisplay != null) {
            virtualDisplay.release();
            virtualDisplay = null;
        }
    }

    @Override
    public Size getSize() {
        return videoSize;
    }

    @Override
    protected boolean applyNewVideoConstraints(VideoConstraints videoConstraints) {
        this.videoConstraints = videoConstraints;
        return true;
    }

    private static void setDisplaySurface(IBinder display, Surface surface, Rect deviceRect, Rect displayRect, int layerStack) {
        SurfaceControl.openTransaction();
        try {
            SurfaceControl.setDisplaySurface(display, surface);
            SurfaceControl.setDisplayProjection(display, 0, deviceRect, displayRect);
            SurfaceControl.setDisplayLayerStack(display, layerStack);
        } finally {
            SurfaceControl.closeTransaction();
        }
    }
}
