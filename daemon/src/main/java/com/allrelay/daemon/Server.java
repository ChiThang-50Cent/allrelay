/*
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 *
 * This file comes from scrcpy 5.2 <https://github.com/Genymobile/scrcpy>, and has been modified for AllRelay.
 * Licensed under the Apache License, Version 2.0 (see daemon/LICENSE).
 */
package com.allrelay.daemon;

import com.allrelay.daemon.audio.AudioCapture;
import com.allrelay.daemon.audio.AudioDirectCapture;
import com.allrelay.daemon.audio.AudioReversePlayback;
import com.allrelay.daemon.audio.WifiAudioEncoder;
import com.allrelay.daemon.control.ControlChannel;
import com.allrelay.daemon.control.Controller;
import com.allrelay.daemon.device.FoldManager;
import com.allrelay.daemon.device.WifiLowLatency;
import com.allrelay.daemon.device.WifiStreamer;
import com.allrelay.daemon.model.Codec;
import com.allrelay.daemon.model.StreamId;
import com.allrelay.daemon.util.Ln;
import com.allrelay.daemon.util.Settings;
import com.allrelay.daemon.video.CameraCapture;
import com.allrelay.daemon.video.ScreenCapture;
import com.allrelay.daemon.video.ScreenControlBridge;
import com.allrelay.daemon.video.WifiSurfaceEncoder;

import android.os.Build;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructTimeval;

import java.io.FileDescriptor;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Locale;

public final class Server {

    // Offsets from the base port
    private static final int PORT_OFFSET_SCREEN = 0;
    private static final int PORT_OFFSET_CAMERA = 1;
    private static final int PORT_OFFSET_MIC = 2;
    private static final int PORT_OFFSET_SPEAKER = 3;
    private static final int PORT_OFFSET_CONTROL = 4;

    private static final int HANDSHAKE_BYTE = 0xAB;
    private static final int RETRY_DELAY_MS = 500;

    // Close a connection when the PC did not answer for that time. It may take longer if the phone sleeps, because the timers of the kernel are
    // suspended.
    private static final int PEER_TIMEOUT_MS = 10_000;
    // When there is nothing to send, check that the PC still answers
    private static final int KEEPALIVE_INTERVAL_S = 5;
    // From <linux/tcp.h>, missing in OsConstants
    private static final int TCP_KEEPIDLE = 4;
    private static final int TCP_KEEPINTVL = 5;

    // Limit the frames queued by the kernel when the Wi-Fi is slow: beyond that, the encoder must skip frames instead of increasing the latency
    private static final int SCREEN_SEND_BUFFER_SIZE = 256 * 1024;

    private static final ScreenControlBridge SCREEN_CONTROL_BRIDGE = new ScreenControlBridge();

    private interface ClientHandler {
        void handle(Socket socket) throws Exception;
    }

    private Server() {
        // not instantiable
    }

    /**
     * Listen on one port per enabled stream. Each one accepts its clients on its own thread, so a failing stream never stops the others.
     */
    private static void startStreams(Options options, CleanUp cleanUp) {
        int port = options.getWifiPort();
        Ln.i("Streams: screen=" + options.getVideo() + " camera=" + options.isCameraEnabled() + " mic=" + options.getAudio() + " speaker="
                + options.isSpeakerEnabled() + " control=" + options.getControl() + " port=" + port);

        // Let the PC discover this phone
        startUdpResponder(port);

        if (options.getVideo()) {
            listen("Screen", port + PORT_OFFSET_SCREEN, socket -> runScreenStream(socket, options, cleanUp));
        }
        if (options.isCameraEnabled()) {
            listen("Camera", port + PORT_OFFSET_CAMERA, socket -> runCameraStream(socket, options));
        }
        if (options.getAudio()) {
            listen("Mic", port + PORT_OFFSET_MIC, socket -> runMicStream(socket, options));
        }
        if (options.isSpeakerEnabled()) {
            listen("Speaker", port + PORT_OFFSET_SPEAKER, Server::runSpeakerStream);
        }
        if (options.getControl()) {
            listen("Control", port + PORT_OFFSET_CONTROL, socket -> runControlStream(socket, options, cleanUp));
        }
    }

    /**
     * Serve the clients of a port, one at a time, on a new background thread.
     */
    private static void listen(String name, int port, ClientHandler handler) {
        Thread thread = new Thread(() -> {
            while (true) {
                try (ServerSocket serverSocket = new ServerSocket()) {
                    serverSocket.setReuseAddress(true);
                    serverSocket.bind(new InetSocketAddress(port));
                    Ln.i(name + " daemon listening on port " + port);
                    while (true) {
                        serveClient(name, serverSocket, handler);
                    }
                } catch (IOException e) {
                    Ln.e(name + " daemon bind failed: " + e.getMessage(), e);
                    SystemClock.sleep(RETRY_DELAY_MS);
                }
            }
        }, name.toLowerCase(Locale.ENGLISH) + "-daemon");
        thread.setDaemon(true);
        thread.start();
    }

    private static void serveClient(String name, ServerSocket serverSocket, ClientHandler handler) {
        try (Socket socket = serverSocket.accept()) {
            socket.setTcpNoDelay(true);
            setTimeouts(socket);
            Ln.i(name + " client connected from " + socket.getRemoteSocketAddress());
            handler.handle(socket);
            Ln.i(name + " stream ended, accepting next connection...");
        } catch (Exception e) {
            Ln.e(name + " daemon stream error: " + e.getMessage(), e);
            SystemClock.sleep(RETRY_DELAY_MS);
        }
    }

    /**
     * If the PC disappears without closing the connection (the Wi-Fi is lost for example), writing would block for many minutes and reading forever,
     * during which the port could not serve any other client.
     */
    private static void setTimeouts(Socket socket) throws IOException, ErrnoException {
        // A timeout for reading would not be correct: the PC sends nothing on the control stream while the user does nothing
        socket.setKeepAlive(true);
        try (ParcelFileDescriptor pfd = ParcelFileDescriptor.fromSocket(socket)) {
            FileDescriptor fd = pfd.getFileDescriptor();
            Os.setsockoptTimeval(fd, OsConstants.SOL_SOCKET, OsConstants.SO_SNDTIMEO, StructTimeval.fromMillis(PEER_TIMEOUT_MS));
            Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPIDLE, KEEPALIVE_INTERVAL_S);
            Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPINTVL, KEEPALIVE_INTERVAL_S);
            Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, OsConstants.TCP_USER_TIMEOUT, PEER_TIMEOUT_MS);
        }
    }

    /**
     * Tell the client that the stream is ready.
     */
    private static void sendHandshake(Socket socket) throws IOException {
        OutputStream outputStream = socket.getOutputStream();
        outputStream.write(HANDSHAKE_BYTE);
        outputStream.flush();
    }

    public static void main(String... args) {
        int status = 0;
        try {
            internalMain(args);
        } catch (Throwable t) {
            Ln.e(t.getMessage(), t);
            status = 1;
        } finally {
            // By default, the Java process exits when all non-daemon threads are terminated.
            // The Android SDK might start some non-daemon threads internally, preventing the daemon to exit.
            // So force the process to exit explicitly.
            System.exit(status);
        }
    }

    @SuppressWarnings("deprecation")
    private static void internalMain(String... args) {
        Thread.UncaughtExceptionHandler defaultHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            Ln.e("Exception on thread " + t, e);
            if (defaultHandler != null) {
                defaultHandler.uncaughtException(t, e);
            }
        });

        WifiLowLatency.startHelper();
        dropRootPrivileges();

        Looper.prepareMainLooper();

        Options options = Options.parse(args);

        Ln.disableSystemStreams();
        Ln.initLogLevel(options.getLogLevel());

        Ln.i("Device: [" + Build.MANUFACTURER + "] " + Build.BRAND + " " + Build.MODEL + " (Android " + Build.VERSION.RELEASE + ")");

        CleanUp cleanUp = CleanUp.start();
        Workarounds.apply();
        startStreams(options, cleanUp);

        // Required by system callbacks, for example clipboard changes
        Looper.loop();
    }

    @SuppressWarnings("deprecation")
    private static void dropRootPrivileges() {
        try {
            if (Os.getuid() == 0) {
                // Copy-paste does not work with root user
                // <https://github.com/Genymobile/scrcpy/issues/6224>
                Os.setuid(2000);
            }
        } catch (Exception e) {
            Ln.w("Cannot set UID", e);
        }
    }

    private static final String DISCOVERY_QUERY = "\"query\":\"allrelay\"";

    /** Return the name the user gave to the phone, as displayed for Bluetooth or hotspot. */
    private static String getPhoneName() {
        try {
            String name = Settings.getValue(Settings.TABLE_GLOBAL, "device_name");
            if (name != null && !name.trim().isEmpty()) {
                return name.trim();
            }
        } catch (Exception e) {
            Ln.w("Discovery: could not read the phone name", e);
        }
        return android.os.Build.MODEL;
    }

    /** UDP discovery responder — listens for queries, responds with phone info. */
    private static void startUdpResponder(int port) {
        new Thread(() -> {
            java.net.DatagramSocket socket = null;
            try {
                socket = new java.net.DatagramSocket(null);
                socket.setReuseAddress(true);
                socket.setBroadcast(true);
                socket.bind(new java.net.InetSocketAddress(5009));
                byte[] buf = new byte[256];
                byte[] data = new org.json.JSONObject().put("name", getPhoneName()).put("port", port).toString()
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                Ln.i("Discovery: UDP responder on port 5009");
                while (true) {
                    try {
                        java.net.DatagramPacket packet = new java.net.DatagramPacket(buf, buf.length);
                        socket.receive(packet);
                        // Validate that this is an AllRelay discovery query before
                        // replying, so random port scanners don't trigger beacons.
                        String req = new String(packet.getData(), 0, packet.getLength(), java.nio.charset.StandardCharsets.UTF_8);
                        if (req.indexOf(DISCOVERY_QUERY) < 0) {
                            continue;
                        }
                        java.net.DatagramPacket reply = new java.net.DatagramPacket(
                            data, data.length, packet.getAddress(), packet.getPort());
                        socket.send(reply);
                    } catch (java.io.IOException e) {
                        Ln.w("Discovery: UDP receive/send error", e);
                    }
                }
            } catch (Exception e) {
                Ln.w("Discovery: UDP failed", e);
            } finally {
                if (socket != null) {
                    socket.close();
                }
            }
        }, "udp-responder").start();
    }

    private static void runStream(Socket socket, AsyncProcessor processor, Runnable captureStop, String streamName) throws Exception {
        WifiLowLatency.acquire();
        try {
            runProcessor(socket, processor, captureStop, streamName);
        } finally {
            WifiLowLatency.release();
        }
    }

    private static void runProcessor(Socket socket, AsyncProcessor processor, Runnable captureStop, String streamName) throws Exception {
        final boolean[] fatal = {false};
        try {
            processor.start((fatalError) -> fatal[0] = fatalError);
            try {
                processor.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                Ln.w(streamName + " stream interrupted waiting for completion", e);
            }
            if (fatal[0]) {
                Ln.w(streamName + " stream completed with fatal error");
            } else {
                Ln.i(streamName + " stream completed");
            }
        } finally {
            try {
                try {
                    socket.close();
                } catch (IOException e) {
                    Ln.w(streamName + " socket close error: " + e.getMessage());
                }
                processor.stop();
                try {
                    processor.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    Ln.w(streamName + " interrupted joining processor", e);
                }
            } finally {
                if (captureStop != null) {
                    try {
                        captureStop.run();
                    } catch (Exception e) {
                        Ln.w(streamName + " capture stop error: " + e.getMessage(), e);
                    }
                }
                Ln.i(streamName + " stream cleanup done");
            }
        }
    }

    private static void runScreenStream(Socket socket, Options options, CleanUp cleanUp) throws Exception {
        socket.setSendBufferSize(SCREEN_SEND_BUFFER_SIZE);

        FoldManager foldManager = FoldManager.getInstance();
        try (FoldManager.FoldSession foldSession = foldManager.prepareScreenSession(cleanUp)) {
            // Only once the display is ready
            sendHandshake(socket);

            ScreenCapture screenCapture = new ScreenCapture(SCREEN_CONTROL_BRIDGE);
            WifiStreamer streamer = new WifiStreamer(socket.getOutputStream(), Codec.H264, StreamId.SCREEN);
            WifiSurfaceEncoder encoder = new WifiSurfaceEncoder(screenCapture, streamer, options.getScreenVideoBitRate(), options.getMaxFps());

            SCREEN_CONTROL_BRIDGE.attachCapture(screenCapture);
            try {
                runStream(socket, encoder, null, "Screen");
            } finally {
                SCREEN_CONTROL_BRIDGE.detachCapture(screenCapture);
            }
        }
    }

    private static void runCameraStream(Socket socket, Options options) throws Exception {
        sendHandshake(socket);

        CameraCapture cameraCapture = new CameraCapture(options.getCameraSize(), options.getCameraFps());
        WifiStreamer streamer = new WifiStreamer(socket.getOutputStream(), Codec.H264, StreamId.CAMERA);
        WifiSurfaceEncoder encoder = new WifiSurfaceEncoder(cameraCapture, streamer, options.getVideoBitRate(), options.getMaxFps());

        runStream(socket, encoder, cameraCapture::stop, "Camera");
    }

    private static void runMicStream(Socket socket, Options options) throws Exception {
        sendHandshake(socket);

        boolean enableVoiceProcessing = options.isSpeakerEnabled() || AudioReversePlayback.isPlaybackActive();
        if (enableVoiceProcessing) {
            Ln.i("Mic preprocessing requested (speaker enabled or active)");
        }
        AudioCapture audioCapture = new AudioDirectCapture(enableVoiceProcessing);
        WifiStreamer streamer = new WifiStreamer(socket.getOutputStream(), Codec.OPUS, StreamId.MIC);
        WifiAudioEncoder encoder = new WifiAudioEncoder(audioCapture, streamer);

        runStream(socket, encoder, audioCapture::stop, "Mic");
    }

    private static void runSpeakerStream(Socket socket) throws Exception {
        sendHandshake(socket);

        // It only needs the Wi-Fi low-latency mode while the PC sends audio
        runProcessor(socket, new AudioReversePlayback(socket.getInputStream()), null, "Speaker");
    }

    private static void runControlStream(Socket socket, Options options, CleanUp cleanUp) throws Exception {
        sendHandshake(socket);

        ControlChannel controlChannel = new ControlChannel(socket.getInputStream(), socket.getOutputStream());
        Controller controller = new Controller(controlChannel, cleanUp, options);

        SCREEN_CONTROL_BRIDGE.attachController(controller);
        try {
            runStream(socket, controller, null, "Control");
        } finally {
            SCREEN_CONTROL_BRIDGE.detachController(controller);
        }
    }
}
