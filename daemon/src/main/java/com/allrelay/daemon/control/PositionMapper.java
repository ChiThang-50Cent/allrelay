/*
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 *
 * This file comes from scrcpy 5.2 <https://github.com/Genymobile/scrcpy>, and has been modified for AllRelay.
 * Licensed under the Apache License, Version 2.0 (see daemon/LICENSE).
 */
package com.allrelay.daemon.control;

import com.allrelay.daemon.model.Point;
import com.allrelay.daemon.model.Position;
import com.allrelay.daemon.model.Size;

/**
 * Convert the positions in the video to positions on the device.
 */
public final class PositionMapper {

    private final Size videoSize;
    private final Size deviceSize;

    public PositionMapper(Size videoSize, Size deviceSize) {
        this.videoSize = videoSize;
        this.deviceSize = deviceSize;
    }

    public Size getVideoSize() {
        return videoSize;
    }

    public Point map(Position position) {
        Size clientVideoSize = position.getScreenSize();
        if (!videoSize.equals(clientVideoSize)) {
            // The client sends a click relative to a video with wrong dimensions,
            // the device may have been rotated since the event was generated, so ignore the event
            return null;
        }

        Point point = position.getPoint();
        int x = point.getX() * deviceSize.getWidth() / videoSize.getWidth();
        int y = point.getY() * deviceSize.getHeight() / videoSize.getHeight();
        return new Point(x, y);
    }
}
