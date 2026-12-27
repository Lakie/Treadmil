// Copyright 2026 Treadmil contributors. Licensed under the Apache License, Version 2.0.
package io.github.lakie.treadmill.media.plugin;

import android.os.Bundle;

/** Events from the plugin. The console treats a playing session with no progress for 10 s as hung. */
public interface PlaybackListener {
    /** {@link PluginContract}{@code .STATE_*}. */
    void onState(int state);

    /** At least once per second while playing. */
    void onProgress(long positionMs, long durationMs);

    /** {@link PluginContract}{@code .ERROR_*}; message is shown to the user as is (keep it short). */
    void onError(int code, String message);

    /** {@link PluginContract}{@code .META_*} keys. */
    void onMetadata(Bundle metadata);
}
