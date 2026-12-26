package com.qroadscan.nazacam;

/** One shift. Times are monotonic milliseconds, distance in meters, speed in m/s. */
final class TripMeter {
    static final int REJECT = -1, HOLD = 0, REBASE = 1, ADVANCE = 2;
    static final double METERS_PER_MILE = 1609.344;
    double meters;
    int gaps;
    int fixes;
    long lastFix = -1;
    private long anchor = -1;
    private long start = Long.MAX_VALUE;

    void resume(long now) {
        start = now;
        lastFix = anchor = -1;
    }

    void pause() {
        start = Long.MAX_VALUE;
        lastFix = anchor = -1;
    }

    int accept(long now, long time, double accuracy, double speed, double distance) {
        if (time < start || time <= lastFix || time > now || now - time > 10000 ||
            !(accuracy > 0 && accuracy <= 25) || !Double.isFinite(speed) || speed > 70 ||
            !Double.isFinite(distance) || distance < 0) return REJECT;
        boolean gap = lastFix >= 0 && time - lastFix > 30000;
        if (gap) gaps++;
        if (anchor < 0 || gap) {
            lastFix = anchor = time;
            fixes++;
            return REBASE;
        }
        // Outliers must never become the next reference point.
        if (distance > (time - anchor) * 0.070 + accuracy) return REJECT;
        lastFix = time;
        fixes++;
        if (speed >= 0 && speed < 0.8) {
            anchor = time;
            return REBASE;
        }
        double threshold = Math.max(4, accuracy * (speed < 0 ? 1.5 : 0.8));
        if (distance < threshold) return HOLD;
        meters += distance;
        anchor = time;
        return ADVANCE;
    }
}
