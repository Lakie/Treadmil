// Copyright 2026 Treadmil contributors. Licensed under the Apache License, Version 2.0.
package io.github.lakie.treadmill.media.plugin;

import android.os.Bundle;

/** Events from the isolated plugin process to the console. */
oneway interface IPluginCallback {
    void onState(int session, int state);

    void onProgress(int session, long positionMs, long durationMs);

    void onError(int session, int code, String message);

    void onMetadata(int session, in Bundle metadata);
}
