// Copyright 2026 Treadmil contributors. Licensed under the Apache License, Version 2.0.
package io.github.lakie.treadmill.media.plugin;

/**
 * Optional extension of {@link PlaybackSession} (contract 1, additive): playback speed.
 *
 * <p>A session that can change the playback rate also implements this interface. The console
 * uses it for virtual routes: the video follows the runner's pace. A plugin built before this
 * interface existed keeps working unchanged; the console then falls back to discrete pause and
 * seek (docs/dev/virtual-routes.md).
 *
 * <p>The call comes from the same binder thread as the other session calls. A rate change must
 * not start a paused session.
 */
public interface PlaybackRateControl {
    /**
     * @param rate 0.5 … 2.0, 1.0 is normal speed. Values outside are clamped by the console.
     * @return true if the rate was applied; false if this file or decoder cannot change it.
     */
    boolean setRate(float rate);
}
