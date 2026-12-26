package com.qroadscan.nazacam;

public final class TripMeterTest {
    private static void check(boolean value) {
        if (!value) throw new AssertionError();
    }

    public static void main(String[] args) {
        TripMeter meter = new TripMeter();
        meter.resume(1000);
        check(meter.accept(1000, 999, 3, 10, 0) == TripMeter.REJECT);
        check(meter.accept(1000, 1000, 5, 10, 0) == TripMeter.REBASE);
        check(meter.accept(2000, 2000, 4, 0, 5) == TripMeter.REBASE);
        check(meter.accept(3000, 3000, 5, -1, 2) == TripMeter.HOLD);
        check(meter.accept(4000, 4000, 5, 10, 10) == TripMeter.ADVANCE);
        check(meter.accept(4100, 4000, 5, 10, 10) == TripMeter.REJECT);
        check(meter.accept(5000, 5000, 5, 10, 2000) == TripMeter.REJECT);
        check(meter.accept(6000, 6000, 60, 10, 20) == TripMeter.REJECT);
        check(meter.accept(14000, 11000, 4, 10, 70) == TripMeter.ADVANCE);
        check(meter.meters == 80);
        meter.pause();
        check(meter.accept(16000, 16000, 5, 10, 110) == TripMeter.REJECT);
        meter.resume(25000);
        check(meter.accept(25000, 24999, 5, 10, 110) == TripMeter.REJECT);
        check(meter.accept(26000, 26000, 5, 10, 300) == TripMeter.REBASE);
        check(meter.accept(67000, 67000, 5, 10, 700) == TripMeter.REBASE);
        check(meter.gaps == 1 && meter.meters == 80);
        check(meter.accept(80000, 68000, 5, 10, 10) == TripMeter.REJECT);
        check(meter.accept(81000, 81000, 5, 10, 140) == TripMeter.ADVANCE);
        check(meter.meters == 220);
        check(Math.abs(1609.344 / TripMeter.METERS_PER_MILE - 1) < 1e-12);
        System.out.println("Mileage, pause, stale fixes, jitter, jumps and signal gaps passed");
    }
}
