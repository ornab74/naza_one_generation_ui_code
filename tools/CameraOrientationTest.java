package com.qroadscan.nazacam;

/** Pure JVM regression checks for both landscape mounts and camera facing directions. */
public final class CameraOrientationTest {
    private static void expect(int actual, int expected) {
        if (actual != expected) {
            throw new AssertionError("Expected " + expected + " degrees, got " + actual);
        }
    }

    public static void main(String[] args) {
        CameraOrientation rear = new CameraOrientation(90, false, -1);
        CameraOrientation front = new CameraOrientation(270, true, -1);
        expect(rear.videoDegrees(90), 0);
        expect(front.videoDegrees(90), 0);
        expect(rear.videoDegrees(270), 180);
        expect(front.videoDegrees(270), 180);
        expect(new CameraOrientation(270, false, -1).videoDegrees(90), 180);
        expect(new CameraOrientation(90, true, -1).videoDegrees(90), 180);

        int cases = 0;
        for (boolean mirrored : new boolean[]{false, true}) {
            for (int sensor = 0; sensor < 360; sensor += 90) {
                for (int display = 0; display < 360; display += 90) {
                    for (int manual : new int[]{-1, 0, 90, 180, 270}) {
                        CameraOrientation o = new CameraOrientation(sensor, mirrored, manual);
                        int video = o.videoDegrees(display);
                        int preview = o.previewDegrees(display);
                        if (manual >= 0) {
                            expect(video, manual);
                        } else {
                            expect(preview, (360 - display) % 360);
                        }
                        // Compose the texture transform and the screen-space mirror correction.
                        expect((sensor + (mirrored ? -preview : preview) + 360) % 360, video);
                        cases++;
                    }
                }
            }
        }
        System.out.println(cases + " camera orientation combinations passed");
    }
}
