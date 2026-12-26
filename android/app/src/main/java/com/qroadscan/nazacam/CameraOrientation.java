package com.qroadscan.nazacam;

/** Clockwise rotations, with the display angle supplied by Display.getRotation(). */
final class CameraOrientation {
    final int sensor;
    final boolean front;
    private final int manual;

    CameraOrientation(int sensor, boolean front, int manual) {
        this.sensor = sensor;
        this.front = front;
        this.manual = manual;
    }

    // MediaCodec receives sensor-native, unmirrored frames.
    int videoDegrees(int displayDegrees) {
        if (manual >= 0) return manual;
        return (sensor + (front ? displayDegrees : -displayDegrees) + 360) % 360;
    }

    // Flutter's SurfaceTexture already applies the Camera2 sensor transform.
    // A front texture also has a horizontal reflection, reversing the remaining
    // turn. The Flutter view applies the final mirror preference in screen axes.
    int previewDegrees(int displayDegrees) {
        int delta = videoDegrees(displayDegrees) - sensor;
        return ((front ? -delta : delta) + 360) % 360;
    }
}
