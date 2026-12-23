/*
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 *
 * This file comes from scrcpy 5.2 <https://github.com/Genymobile/scrcpy>, and has been modified for AllRelay.
 * Licensed under the Apache License, Version 2.0 (see daemon/LICENSE).
 */
package com.allrelay.daemon;

import com.allrelay.daemon.model.Size;
import com.allrelay.daemon.util.Ln;

import java.util.Locale;

/**
 * Options passed by the Android app (see RootDaemonManager) as {@code key=value} arguments.
 */
public class Options {

    private Ln.Level logLevel = Ln.Level.DEBUG;
    private int wifiPort = 5000; // TCP for the streams, UDP for the discovery

    private boolean video = true; // screen
    private boolean cameraEnabled = false;
    private boolean audio = true; // microphone
    private boolean speakerEnabled = true;
    private boolean control = false;

    private int videoBitRate = 8000000; // camera
    private int screenVideoBitRate = 8000000;
    private float maxFps;
    private Size cameraSize = new Size(640, 480);
    private int cameraFps;

    private boolean powerOn = true;
    private boolean keepActive;

    public Ln.Level getLogLevel() {
        return logLevel;
    }

    public int getWifiPort() {
        return wifiPort;
    }

    public boolean getVideo() {
        return video;
    }

    public boolean isCameraEnabled() {
        return cameraEnabled;
    }

    public boolean getAudio() {
        return audio;
    }

    public boolean isSpeakerEnabled() {
        return speakerEnabled;
    }

    public boolean getControl() {
        return control;
    }

    public int getVideoBitRate() {
        return videoBitRate;
    }

    public int getScreenVideoBitRate() {
        return screenVideoBitRate;
    }

    public float getMaxFps() {
        return maxFps;
    }

    public Size getCameraSize() {
        return cameraSize;
    }

    public int getCameraFps() {
        return cameraFps;
    }

    public boolean getPowerOn() {
        return powerOn;
    }

    public boolean getKeepActive() {
        return keepActive;
    }

    public static Options parse(String... args) {
        Options options = new Options();

        for (String arg : args) {
            int equalIndex = arg.indexOf('=');
            if (equalIndex == -1) {
                throw new IllegalArgumentException("Invalid key=value pair: \"" + arg + "\"");
            }
            String key = arg.substring(0, equalIndex);
            String value = arg.substring(equalIndex + 1);
            switch (key) {
                case "log_level":
                    options.logLevel = Ln.Level.valueOf(value.toUpperCase(Locale.ENGLISH));
                    break;
                case "wifi_port":
                    options.wifiPort = Integer.parseInt(value);
                    break;
                case "video":
                    options.video = Boolean.parseBoolean(value);
                    break;
                case "camera_enabled":
                    options.cameraEnabled = Boolean.parseBoolean(value);
                    break;
                case "audio":
                    options.audio = Boolean.parseBoolean(value);
                    break;
                case "speaker_enabled":
                    options.speakerEnabled = Boolean.parseBoolean(value);
                    break;
                case "control":
                    options.control = Boolean.parseBoolean(value);
                    break;
                case "video_bit_rate":
                    options.videoBitRate = Integer.parseInt(value);
                    break;
                case "screen_video_bit_rate":
                    options.screenVideoBitRate = Integer.parseInt(value);
                    break;
                case "max_fps":
                    options.maxFps = Float.parseFloat(value);
                    break;
                case "camera_size":
                    options.cameraSize = parseSize(value);
                    break;
                case "camera_fps":
                    options.cameraFps = Integer.parseInt(value);
                    break;
                case "power_on":
                    options.powerOn = Boolean.parseBoolean(value);
                    break;
                case "keep_active":
                    options.keepActive = Boolean.parseBoolean(value);
                    break;
                default:
                    Ln.w("Unknown server option: " + key);
                    break;
            }
        }

        return options;
    }

    private static Size parseSize(String size) {
        // input format: "<width>x<height>"
        String[] tokens = size.split("x");
        if (tokens.length != 2) {
            throw new IllegalArgumentException("Invalid size format (expected <width>x<height>): \"" + size + "\"");
        }
        int width = Integer.parseInt(tokens[0]);
        int height = Integer.parseInt(tokens[1]);
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Invalid non-positive size dimension: \"" + size + "\"");
        }
        return new Size(width, height);
    }
}
