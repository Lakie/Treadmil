// Copyright 2026 Treadmil contributors. Licensed under the Apache License, Version 2.0.
package io.github.lakie.treadmill.media.plugin;

/**
 * Events from the isolated plugin process to the console. Plain types only: no Bundle or
 * Parcelable, so nothing made by plugin code is unparcelled in the console process.
 */
oneway interface IPluginCallback {
    void onState(int session, int state);

    void onProgress(int session, long positionMs, long durationMs);

    void onError(int session, int code, String message);

    void onMetadata(int session, String title, String artist, int videoWidth, int videoHeight);
}
