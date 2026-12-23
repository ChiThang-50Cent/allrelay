/*
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 *
 * This file comes from scrcpy 5.2 <https://github.com/Genymobile/scrcpy>, and has been modified for AllRelay.
 * Licensed under the Apache License, Version 2.0 (see daemon/LICENSE).
 */
package com.allrelay.daemon.display;

import com.allrelay.daemon.model.Size;

import java.util.Objects;

public final class DisplayProperties {
    private final Size size;
    private final int rotation;

    public DisplayProperties(Size size, int rotation) {
        assert size != null;
        assert rotation >= 0 && rotation < 4;
        this.size = size;
        this.rotation = rotation;
    }

    @Override
    public boolean equals(Object o) {
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        DisplayProperties that = (DisplayProperties) o;
        return rotation == that.rotation && Objects.equals(size, that.size);
    }

    @Override
    public int hashCode() {
        return Objects.hash(size, rotation);
    }

    @Override
    public String toString() {
        return size + " [rotation=" + rotation + "]";
    }
}
