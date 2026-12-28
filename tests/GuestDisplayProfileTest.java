package io.github.aaron_gh.guestdroid;

/** Host-JVM tests for display scaling; no Android SDK or JUnit required. */
public final class GuestDisplayProfileTest {
    private GuestDisplayProfileTest() {
    }

    public static void main(String[] args) {
        check(GuestDisplayProfile.normaliseScalePercent(50) == 50, "50 percent option not retained");
        check(GuestDisplayProfile.normaliseScalePercent(67) == 67, "67 percent option not retained");
        check(GuestDisplayProfile.normaliseScalePercent(83) == 83, "83 percent option not retained");
        check(GuestDisplayProfile.normaliseScalePercent(100) == 100, "100 percent option not retained");
        check(GuestDisplayProfile.normaliseScalePercent(42) == 67, "unknown option did not fall back to balanced");
        check(GuestDisplayProfile.scaleDimension(1080, 50) == 540, "performance width is wrong");
        check(GuestDisplayProfile.scaleDimension(2400, 50) == 1200, "performance height is wrong");
        check(GuestDisplayProfile.scaleDimension(1080, 67) == 724, "balanced width is wrong");
        check(GuestDisplayProfile.scaleDimension(2400, 67) == 1608, "balanced height is wrong");
        check(GuestDisplayProfile.scaleDimension(1080, 83) == 896, "detail width is wrong");
        check(GuestDisplayProfile.scaleDimension(2400, 83) == 1992, "detail height is wrong");
        check(GuestDisplayProfile.scaleDimension(1080, 100) == 1080, "full width changed");
        check(GuestDisplayProfile.scaleDimension(2400, 100) == 2400, "full height changed");
        check(GuestDisplayProfile.scaleDimension(0, 50) == 0, "zero dimension changed");
        check((GuestDisplayProfile.scaleDimension(1081, 67) & 1) == 0, "scaled dimension is not even");
        System.out.println("GuestDisplayProfile: 15 tests passed");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
