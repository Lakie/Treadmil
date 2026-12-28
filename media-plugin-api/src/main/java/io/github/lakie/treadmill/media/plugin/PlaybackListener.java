// Copyright 2026 Treadmil contributors. Licensed under the Apache License, Version 2.0.
package io.github.lakie.treadmill.media.plugin;

/** Events from the plugin. The console treats a playing session with no progress for 10 s as hung. */
public interface PlaybackListener {
    /** {@link PluginContract}{@code .STATE_*}. */
    void onState(int state);

    /** At least once per second while playing; the console ignores calls more often than every 200 ms. */
    void onProgress(long positionMs, long durationMs);

    /** {@link PluginContract}{@code .ERROR_*}; message is shown to the user as is (cut to {@link PluginContract#MAX_TEXT}). */
    void onError(int code, String message);

    /**
     * Track details; null / 0 when unknown. Plain values only (no Bundle) so the console never
     * unparcels plugin-made objects. Strings are cut to {@link PluginContract#MAX_TEXT}.
     */
    void onMetadata(String title, String artist, int videoWidth, int videoHeight);
}
