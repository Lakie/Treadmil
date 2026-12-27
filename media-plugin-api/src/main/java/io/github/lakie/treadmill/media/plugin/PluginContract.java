// Copyright 2026 Treadmil contributors. Licensed under the Apache License, Version 2.0.
package io.github.lakie.treadmill.media.plugin;

/**
 * Constants of the file plugin format ({@code .tplug}) and of the playback contract
 * (docs/dev/media-plugins.md).
 */
public final class PluginContract {
    private PluginContract() {
    }

    public static final int CONTRACT_VERSION = 1;

    /** File extension of a plugin archive (a zip). */
    public static final String ARCHIVE_EXTENSION = "tplug";
    /** Manifest inside the archive (JSON, UTF-8). */
    public static final String MANIFEST = "plugin.json";
    /** Base64 DER ECDSA P-256 / SHA-256 signature of the exact bytes of {@link #MANIFEST}. */
    public static final String SIGNATURE = "plugin.sig";
    /** Base64 X.509 SubjectPublicKeyInfo of the signing key (EC P-256). */
    public static final String PUBLIC_KEY = "plugin.pub";

    // --- onState ---
    public static final int STATE_IDLE = 0;
    public static final int STATE_PREPARING = 1;
    public static final int STATE_READY = 2;
    public static final int STATE_PLAYING = 3;
    public static final int STATE_PAUSED = 4;
    public static final int STATE_COMPLETED = 5;
    public static final int STATE_ERROR = 6;

    // --- onError ---
    public static final int ERROR_UNSUPPORTED = 1;
    public static final int ERROR_IO = 2;
    public static final int ERROR_MALFORMED = 3;
    public static final int ERROR_INTERNAL = 4;

    // --- onMetadata keys ---
    public static final String META_TITLE = "title";
    public static final String META_ARTIST = "artist";
    public static final String META_DURATION_MS = "durationMs";
    public static final String META_VIDEO_WIDTH = "videoWidth";
    public static final String META_VIDEO_HEIGHT = "videoHeight";

    // --- open() options ---
    public static final String OPTION_TITLE = "title";
    public static final String OPTION_START_MS = "startMs";
}
