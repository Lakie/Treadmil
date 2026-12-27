// Copyright 2026 Treadmil contributors. Licensed under the Apache License, Version 2.0.
package io.github.lakie.treadmill.plugin.sample;

import android.content.Context;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.view.Surface;

import io.github.lakie.treadmill.media.plugin.PlaybackEngine;
import io.github.lakie.treadmill.media.plugin.PlaybackListener;
import io.github.lakie.treadmill.media.plugin.PlaybackSession;
import io.github.lakie.treadmill.media.plugin.PluginContract;

/**
 * Sample player plugin: Android MediaPlayer behind the plugin contract. Runs in the console's
 * isolated process; gets only a read-only descriptor of one file and (for video) a Surface.
 */
public final class SampleEngine implements PlaybackEngine {
    private HandlerThread thread;

    @Override
    public void init(Context context, String nativeLibDir) {
        thread = new HandlerThread("sample-plugin");
        thread.start();
    }

    @Override
    public PlaybackSession open(ParcelFileDescriptor media, String mimeType, Surface surface, Bundle options, PlaybackListener listener) {
        return new Session(new Handler(thread.getLooper()), media, surface, listener);
    }

    private static final class Session implements PlaybackSession {
        private final Handler handler;
        private final ParcelFileDescriptor media;
        private final PlaybackListener listener;
        private MediaPlayer player;
        private boolean prepared;
        private boolean released;

        private final Runnable progress = new Runnable() {
            @Override
            public void run() {
                if (released || player == null || !prepared) return;
                try {
                    listener.onProgress(player.getCurrentPosition(), Math.max(0, player.getDuration()));
                    if (player.isPlaying()) handler.postDelayed(this, 500);
                } catch (IllegalStateException ignored) {
                    // player gone
                }
            }
        };

        Session(Handler handler, ParcelFileDescriptor media, Surface surface, PlaybackListener listener) {
            this.handler = handler;
            this.media = media;
            this.listener = listener;
            handler.post(() -> {
                // MediaPlayer callbacks need a Looper: everything happens on the plugin's thread.
                player = new MediaPlayer();
                player.setOnPreparedListener(mp -> {
                    prepared = true;
                    listener.onState(PluginContract.STATE_READY);
                    listener.onProgress(0, Math.max(0, mp.getDuration()));
                });
                player.setOnCompletionListener(mp -> listener.onState(PluginContract.STATE_COMPLETED));
                player.setOnErrorListener((mp, what, extra) -> {
                    listener.onError(PluginContract.ERROR_UNSUPPORTED, "MediaPlayer " + what + "/" + extra);
                    return true;
                });
                try {
                    player.setDataSource(media.getFileDescriptor());
                    player.setSurface(surface);
                    listener.onState(PluginContract.STATE_PREPARING);
                    player.prepareAsync();
                } catch (Exception e) {
                    listener.onError(PluginContract.ERROR_IO, e.getClass().getSimpleName());
                }
            });
        }

        @Override
        public void play() {
            handler.post(() -> {
                if (released || !prepared) return;
                player.start();
                listener.onState(PluginContract.STATE_PLAYING);
                handler.removeCallbacks(progress);
                handler.post(progress);
            });
        }

        @Override
        public void pause() {
            handler.post(() -> {
                if (released || !prepared) return;
                player.pause();
                listener.onState(PluginContract.STATE_PAUSED);
            });
        }

        @Override
        public void seekTo(long positionMs) {
            handler.post(() -> {
                if (!released && prepared) player.seekTo((int) positionMs);
            });
        }

        @Override
        public void setVolume(float volume) {
            handler.post(() -> {
                if (!released && player != null) player.setVolume(volume, volume);
            });
        }

        @Override
        public void setSurface(Surface surface) {
            handler.post(() -> {
                if (!released && player != null) player.setSurface(surface);
            });
        }

        @Override
        public void release() {
            handler.post(() -> {
                if (released) return;
                released = true;
                handler.removeCallbacks(progress);
                if (player != null) {
                    player.reset();
                    player.release();
                    player = null;
                }
                try {
                    media.close();
                } catch (java.io.IOException ignored) {
                    // already closed
                }
            });
        }
    }
}
