// Copyright 2026 Treadmil contributors. Licensed under the Apache License, Version 2.0.
package io.github.lakie.treadmill.media.plugin;

import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.view.Surface;
import io.github.lakie.treadmill.media.plugin.IPluginCallback;

/**
 * Wire protocol between the console and its isolated plugin process (internal to the console;
 * plugins implement PlaybackEngine, not this). Only load() is synchronous, and the console calls it
 * with a timeout off the main thread; everything else is oneway.
 */
interface IPluginHost {
    /** Loads the plugin dex. Returns null on success or a short error ("incompatible: …"). */
    String load(String pluginId, String dexPath, String nativeLibDir, String entryClass, int contractVersion);

    oneway void open(int session, String pluginId, in ParcelFileDescriptor media, String mimeType, in Surface surface, in Bundle options, IPluginCallback callback);

    oneway void setSurface(int session, in Surface surface);

    oneway void play(int session);

    oneway void pause(int session);

    oneway void seekTo(int session, long positionMs);

    oneway void setVolume(int session, float volume);

    oneway void close(int session);

    /**
     * Playback rate (virtual routes). Added within contract 1, at the end, so the transaction codes
     * above stay the same. Sessions that do not implement PlaybackRateControl ignore it.
     */
    oneway void setRate(int session, float rate);
}
