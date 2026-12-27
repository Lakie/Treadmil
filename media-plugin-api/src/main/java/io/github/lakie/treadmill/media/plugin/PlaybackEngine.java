// Copyright 2026 Treadmil contributors. Licensed under the Apache License, Version 2.0.
package io.github.lakie.treadmill.media.plugin;

import android.content.Context;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.view.Surface;

/**
 * What a player plugin implements (contract version {@link PluginContract#CONTRACT_VERSION}).
 *
 * <p>The class named by {@code "entry"} in {@code plugin.json} must implement this interface and
 * have a public no-argument constructor. It runs inside the console's isolated process
 * ({@code android:isolatedProcess="true"}): no permissions, no network, no access to the console's
 * data or to treadmill commands. Everything it gets is passed in here.
 */
public interface PlaybackEngine {
    /**
     * Called once after loading.
     *
     * @param context      context of the isolated service (no permissions)
     * @param nativeLibDir directory with the plugin's {@code .so} files for this device ABI
     *                     (use {@code System.load(nativeLibDir + "/libfoo.so")}), or null
     */
    void init(Context context, String nativeLibDir) throws Exception;

    /**
     * Opens a media file. Do not start playback until {@link PlaybackSession#play()}.
     *
     * @param media    read-only descriptor of exactly this file (the plugin never sees the drive);
     *                 owned by the plugin from now on, close it in {@link PlaybackSession#release()}
     * @param mimeType best-effort MIME type, may be null
     * @param surface  where to render video; null for audio-only sessions
     * @param options  {@link PluginContract#OPTION_TITLE}, {@link PluginContract#OPTION_START_MS}
     * @param listener events back to the console; may be called from any thread
     */
    PlaybackSession open(ParcelFileDescriptor media, String mimeType, Surface surface, Bundle options, PlaybackListener listener)
        throws Exception;
}
