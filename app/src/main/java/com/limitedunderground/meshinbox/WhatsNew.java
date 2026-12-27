package com.limitedunderground.meshinbox;

import java.util.List;

/**
 * Release notes for the What's new window (D-207), newest first. Add a line for each release;
 * the window shows the releases in the current series (for 0.2.x every 0.2 release).
 */
final class WhatsNew {
    record Release(String version, int text) {}

    static final List<Release> RELEASES = List.of(
            new Release("0.3.0", R.string.whats_new_0_3_0),
            new Release("0.2.10", R.string.whats_new_0_2_10),
            new Release("0.2.9", R.string.whats_new_0_2_9),
            new Release("0.2.8", R.string.whats_new_0_2_8),
            new Release("0.2.7", R.string.whats_new_0_2_7),
            new Release("0.2.6", R.string.whats_new_0_2_6),
            new Release("0.2.5", R.string.whats_new_0_2_5),
            new Release("0.2.4", R.string.whats_new_0_2_4),
            new Release("0.2.3", R.string.whats_new_0_2_3),
            new Release("0.2.2", R.string.whats_new_0_2_2),
            new Release("0.2.1", R.string.whats_new_0_2_1),
            new Release("0.2.0", R.string.whats_new_0_2_0));

    private WhatsNew() {}
}
