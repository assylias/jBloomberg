package com.assylias.jbloomberg.api.impl;

import org.jspecify.annotations.Nullable;

/**
 * Whether a test run replays the recorded responses or asks Bloomberg for them again.
 * <p>
 * The choice is a build property, {@code ./gradlew test -Precord=missing} or {@code -Precord=all}, which the build
 * passes to the test JVM as the system property {@code jbloomberg.record}. No property means replay, so a clone with
 * no terminal runs the suite against the files that are committed.
 */
enum RecordingMode {

    /**
     * Replay only: a request with no recording fails.
     */
    REPLAY,

    /**
     * Replay the recordings that exist and record the requests that have none.
     */
    MISSING,

    /**
     * Record every request again, whether it has a recording or not.
     */
    ALL;

    static final String PROPERTY = "jbloomberg.record";

    /**
     * The mode this JVM was started in.
     */
    static RecordingMode current() {
        return of(System.getProperty(PROPERTY));
    }

    /**
     * @param property the value of {@code jbloomberg.record}, absent or empty for replay
     * @throws IllegalArgumentException if the property says anything else
     */
    static RecordingMode of(@Nullable String property) {
        if (property == null || property.isEmpty()) return REPLAY;
        return switch (property) {
            case "missing" -> MISSING;
            case "all" -> ALL;
            default -> throw new IllegalArgumentException(PROPERTY + " is " + property + "; it is either missing, to "
                    + "record the requests that have no recording, or all, to record every request again");
        };
    }
}
