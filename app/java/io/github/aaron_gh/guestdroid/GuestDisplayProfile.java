package io.github.aaron_gh.guestdroid;

/** Pure display-profile calculations shared by the app and host-JVM regression tests. */
final class GuestDisplayProfile {
    static final String PREFERENCES = "guest_display_settings";
    static final String SCALE_KEY = "guest_resolution_percent";
    static final int DEFAULT_SCALE_PERCENT = 67;
    static final int[] SUPPORTED_SCALES = { 50, 67, 83, 100 };

    private GuestDisplayProfile() {
    }

    static int normaliseScalePercent(int value) {
        for (int supported : SUPPORTED_SCALES) {
            if (supported == value) return value;
        }
        return DEFAULT_SCALE_PERCENT;
    }

    /** Scale one pixel dimension to the nearest pixel, then round down to an even framebuffer value. */
    static int scaleDimension(int dimension, int percentage) {
        if (dimension <= 0) return dimension;
        long scaled = ((long) dimension * normaliseScalePercent(percentage) + 50L) / 100L;
        int even = (int) (scaled & ~1L);
        return Math.max(2, even);
    }
}
