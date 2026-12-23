/*
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 *
 * This file comes from scrcpy 5.2 <https://github.com/Genymobile/scrcpy>, and has been modified for AllRelay.
 * Licensed under the Apache License, Version 2.0 (see daemon/LICENSE).
 */
package com.allrelay.daemon.model;

import com.allrelay.daemon.util.BinarySearch;
import com.allrelay.daemon.util.Ln;
import com.allrelay.daemon.video.VideoConstraints;

import android.graphics.Rect;
import android.media.MediaCodecInfo;
import android.util.Range;

import java.util.Objects;

public final class Size {
    private final int width;
    private final int height;

    public Size(int width, int height) {
        this.width = width;
        this.height = height;
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    public Size constrain(VideoConstraints constraints) {
        int maxSize = constraints.getMaxSize();
        int alignment = constraints.getAlignment();
        MediaCodecInfo.VideoCapabilities caps = constraints.getEncoderCapabilities();

        assert maxSize >= 0 : "Max size may not be negative";
        assert alignment > 0 : "Alignment must be positive";
        assert (alignment & (alignment - 1)) == 0 : "Alignment must be a power-of-two";

        if (caps == null) {
            int w, h;
            if (maxSize > 0 && (width > maxSize || height > maxSize)) {
                if (width > height) {
                    w = maxSize;
                    h = height * maxSize / width;
                } else {
                    w = width * maxSize / height;
                    h = maxSize;
                }
            } else {
                // No constraints
                w = width;
                h = height;
            }

            w = Math.max(align(w, alignment), alignment);
            h = Math.max(align(h, alignment), alignment);

            return new Size(w, h);
        }

        boolean landscape = width >= height;
        int major = landscape ? width : height;
        int minor = landscape ? height : width;

        Range<Integer> majorRange = landscape ? caps.getSupportedWidths() : caps.getSupportedHeights();
        int minMajor = majorRange.getLower();
        int maxMajor = majorRange.getUpper();
        if (maxMajor > major) {
            // Never increase the size
            maxMajor = major;
        }
        if (maxSize > 0 && maxMajor > maxSize) {
            maxMajor = maxSize;
        }

        int minBlock = (minMajor + alignment - 1) / alignment;
        int maxBlock = maxMajor / alignment;

        int bestBlock = BinarySearch.findHighestTrue(
                minBlock, maxBlock, block -> {
                    int pixels = block * alignment;
                    int w = align(width * pixels / major, alignment);
                    int h = align(height * pixels / major, alignment);
                    return caps.isSizeSupported(w, h);
                });

        if (bestBlock < minBlock) {
            Ln.d("No matching size found, ignore encoder size validation");
            bestBlock = maxBlock;
        }

        int bestMajor = bestBlock * alignment;
        int bestMinor = align(minor * bestMajor / major, alignment);

        minMajor = alignUp(minMajor, alignment);
        if (bestMajor < minMajor) {
            bestMajor = minMajor;
        }

        int minMinor = landscape ? caps.getSupportedHeights().getLower() : caps.getSupportedWidths().getLower();
        minMinor = alignUp(minMinor, alignment);
        if (bestMinor < minMinor) {
            bestMinor = minMinor;
        }

        int w = landscape ? bestMajor : bestMinor;
        int h = landscape ? bestMinor : bestMajor;

        assert w % alignment == 0 : "The width must be a multiple of alignment";
        assert h % alignment == 0 : "The height must be a multiple of alignment";

        return new Size(w, h);
    }

    public Size align(int alignment) {
        return new Size(align(width, alignment), align(height, alignment));
    }

    private static int align(int value, int alignment) {
        return value / alignment * alignment;
    }

    private static int alignUp(int value, int alignment) {
        return (value + alignment - 1) / alignment * alignment;
    }

    public Rect toRect() {
        return new Rect(0, 0, width, height);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        Size size = (Size) o;
        return width == size.width && height == size.height;
    }

    @Override
    public int hashCode() {
        return Objects.hash(width, height);
    }

    @Override
    public String toString() {
        return width + "x" + height;
    }
}
