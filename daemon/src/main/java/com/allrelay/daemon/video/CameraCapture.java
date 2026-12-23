/*
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 *
 * This file comes from scrcpy 5.2 <https://github.com/Genymobile/scrcpy>, and has been modified for AllRelay.
 * Licensed under the Apache License, Version 2.0 (see daemon/LICENSE).
 */
package com.allrelay.daemon.video;

import com.allrelay.daemon.model.ConfigurationException;
import com.allrelay.daemon.model.Size;
import com.allrelay.daemon.util.HandlerExecutor;
import com.allrelay.daemon.util.Ln;
import com.allrelay.daemon.wrappers.ServiceManager;

import android.annotation.SuppressLint;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Range;
import android.view.Surface;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Capture the first camera of the device.
 */
public class CameraCapture extends SurfaceCapture {

    private final Size captureSize;
    private final int fps;

    private VideoConstraints videoConstraints;

    private Size videoSize;

    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private CameraDevice cameraDevice;
    private Executor cameraExecutor;

    private final AtomicBoolean disconnected = new AtomicBoolean();

    // The following fields must be accessed only from the camera thread
    private boolean started;
    private CameraCaptureSession currentSession;

    /**
     * @param fps the frame rate, or 0 for the default one
     */
    public CameraCapture(Size captureSize, int fps) {
        this.captureSize = captureSize;
        this.fps = fps;
    }

    @Override
    protected void init(VideoConstraints videoConstraints) throws ConfigurationException, IOException {
        this.videoConstraints = videoConstraints;

        cameraThread = new HandlerThread("camera");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
        cameraExecutor = new HandlerExecutor(cameraHandler);

        boolean initialized = false;
        try {
            String[] cameraIds = ServiceManager.getCameraManager().getCameraIdList();
            if (cameraIds.length == 0) {
                throw new ConfigurationException("No camera found");
            }

            Ln.i("Using camera '" + cameraIds[0] + "'");
            cameraDevice = openCamera(cameraIds[0]);
            initialized = true;
        } catch (CameraAccessException | InterruptedException e) {
            throw new IOException(e);
        } finally {
            if (!initialized) {
                // release() is not called if init fails
                cameraThread.quitSafely();
            }
        }
    }

    @Override
    public void prepare() {
        // The size is supported by the camera, so only respect the alignment required by the encoder
        videoSize = captureSize.align(videoConstraints.getAlignment());
    }

    @Override
    public void start(Surface surface) throws IOException {
        cameraHandler.post(() -> {
            assertCameraThread();
            started = true;
        });

        List<OutputConfiguration> outputs = Collections.singletonList(new OutputConfiguration(surface));
        SessionConfiguration sessionConfig = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, cameraExecutor,
                new CameraCaptureSession.StateCallback() {
            @Override
            public void onConfigured(CameraCaptureSession session) {
                assertCameraThread();
                if (!started) {
                    // Stopped on the encoder thread between the call to start() and this callback
                    return;
                }

                try {
                    CaptureRequest.Builder requestBuilder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                    requestBuilder.addTarget(surface);

                    if (fps > 0) {
                        requestBuilder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(fps, fps));
                    }

                    setRepeatingRequest(session, requestBuilder.build());
                    currentSession = session;
                } catch (CameraAccessException e) {
                    Ln.e("Camera error", e);
                    disconnected.set(true);
                    getCaptureControl().reset(CaptureControl.RESET_REASON_TERMINATED);
                }
            }

            @Override
            public void onConfigureFailed(CameraCaptureSession session) {
                Ln.e("Camera configuration error");
                disconnected.set(true);
                getCaptureControl().reset(CaptureControl.RESET_REASON_TERMINATED);
            }
        });

        try {
            cameraDevice.createCaptureSession(sessionConfig);
        } catch (CameraAccessException e) {
            stop();
            throw new IOException(e);
        }
    }

    @Override
    public void stop() {
        cameraHandler.post(() -> {
            assertCameraThread();
            if (currentSession != null) {
                try {
                    currentSession.stopRepeating();
                } catch (CameraAccessException | IllegalStateException e) {
                    // The session may already be closed (for example if the camera has been disconnected)
                    Ln.d("Could not stop repeating capture request: " + e.getMessage());
                }
            }
            currentSession = null;
            started = false;
        });
    }

    @Override
    public void release() {
        if (cameraDevice != null) {
            cameraDevice.close();
        }
        if (cameraThread != null) {
            cameraThread.quitSafely();
        }
    }

    @Override
    public Size getSize() {
        return videoSize;
    }

    @Override
    protected boolean applyNewVideoConstraints(VideoConstraints videoConstraints) {
        // The capture size is explicit
        return false;
    }

    @SuppressLint("MissingPermission")
    private CameraDevice openCamera(String id) throws CameraAccessException, InterruptedException {
        CompletableFuture<CameraDevice> future = new CompletableFuture<>();
        ServiceManager.getCameraManager().openCamera(id, new CameraDevice.StateCallback() {
            @Override
            public void onOpened(CameraDevice camera) {
                Ln.d("Camera opened successfully");
                future.complete(camera);
            }

            @Override
            public void onDisconnected(CameraDevice camera) {
                Ln.w("Camera disconnected");
                disconnected.set(true);
                getCaptureControl().reset(CaptureControl.RESET_REASON_TERMINATED);
                if (future.completeExceptionally(new CameraAccessException(CameraAccessException.CAMERA_DISCONNECTED))) {
                    // The camera device was not returned to the caller, close it here
                    camera.close();
                }
            }

            @Override
            public void onError(CameraDevice camera, int error) {
                int cameraAccessExceptionErrorCode;
                switch (error) {
                    case CameraDevice.StateCallback.ERROR_CAMERA_IN_USE:
                        cameraAccessExceptionErrorCode = CameraAccessException.CAMERA_IN_USE;
                        break;
                    case CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE:
                        cameraAccessExceptionErrorCode = CameraAccessException.MAX_CAMERAS_IN_USE;
                        break;
                    case CameraDevice.StateCallback.ERROR_CAMERA_DISABLED:
                        cameraAccessExceptionErrorCode = CameraAccessException.CAMERA_DISABLED;
                        break;
                    case CameraDevice.StateCallback.ERROR_CAMERA_DEVICE:
                    case CameraDevice.StateCallback.ERROR_CAMERA_SERVICE:
                    default:
                        cameraAccessExceptionErrorCode = CameraAccessException.CAMERA_ERROR;
                        break;
                }

                Ln.e("Camera error: " + error);
                disconnected.set(true);
                getCaptureControl().reset(CaptureControl.RESET_REASON_TERMINATED);
                if (future.completeExceptionally(new CameraAccessException(cameraAccessExceptionErrorCode))) {
                    // The camera device was not returned to the caller, close it here
                    camera.close();
                }
            }
        }, cameraHandler);

        try {
            return future.get();
        } catch (ExecutionException e) {
            throw (CameraAccessException) e.getCause();
        }
    }

    private void setRepeatingRequest(CameraCaptureSession session, CaptureRequest request) throws CameraAccessException {
        CameraCaptureSession.CaptureCallback callback = new CameraCaptureSession.CaptureCallback() {
            @Override
            public void onCaptureFailed(CameraCaptureSession session, CaptureRequest request, CaptureFailure failure) {
                Ln.w("Camera capture failed: frame " + failure.getFrameNumber());
            }
        };

        session.setRepeatingRequest(request, callback, cameraHandler);
    }

    @Override
    public boolean isClosed() {
        return disconnected.get();
    }

    private void assertCameraThread() {
        assert Thread.currentThread() == cameraThread;
    }
}
