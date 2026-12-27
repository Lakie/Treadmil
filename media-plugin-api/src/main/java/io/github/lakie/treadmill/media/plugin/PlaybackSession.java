// Copyright 2026 Treadmil contributors. Licensed under the Apache License, Version 2.0.
package io.github.lakie.treadmill.media.plugin;

import android.view.Surface;

/** One opened file. Calls come from a single binder thread of the isolated process. */
public interface PlaybackSession {
    void play();

    void pause();

    void seekTo(long positionMs);

    /** 0.0 … 1.0, relative to the system music volume. */
    void setVolume(float volume);

    /** New surface, or null when the console window is gone. */
    void setSurface(Surface surface);

    /** Release everything, including the media descriptor. No events after this. */
    void release();
}
