package com.fastmedia.converter;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.media3.common.Effect;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.effect.Presentation;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.DefaultEncoderFactory;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.Effects;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.ProgressHolder;
import androidx.media3.transformer.Transformer;
import androidx.media3.transformer.VideoEncoderSettings;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class HardwareTranscoder {

    public interface Callback {
        void onProgress(int percent, double speed, long etaSeconds);
        void onSuccess(String outputPath);
        void onError(String message);
    }

    private final Context context;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Transformer activeTransformer;
    private Runnable progressPoller;
    private long startTimeMs;

    public HardwareTranscoder(Context context) {
        this.context = context.getApplicationContext();
    }

    public void start(
            Uri inputUri,
            String outputPath,
            String videoCodec,
            int targetHeight,
            int targetFps,
            int bitrateBps,
            long durationMs,
            Callback callback
    ) {
        mainHandler.post(() -> {
            try {
                String videoMime = "hevc".equalsIgnoreCase(videoCodec)
                        ? MimeTypes.VIDEO_H265
                        : MimeTypes.VIDEO_H264;

                DefaultEncoderFactory encoderFactory = new DefaultEncoderFactory.Builder(context)
                        .setRequestedVideoEncoderSettings(
                                new VideoEncoderSettings.Builder()
                                        .setBitrate(bitrateBps)
                                        .build()
                        )
                        .build();

                Transformer.Listener listener = new Transformer.Listener() {
                    @Override
                    public void onCompleted(@NonNull Composition composition, @NonNull ExportResult exportResult) {
                        stopPolling();
                        callback.onProgress(100, 0.0, 0);
                        callback.onSuccess(outputPath);
                    }

                    @Override
                    public void onError(@NonNull Composition composition, @NonNull ExportResult exportResult, @NonNull ExportException exportException) {
                        stopPolling();
                        callback.onError(exportException.getMessage() != null ? exportException.getMessage() : "Media3 export failed");
                    }
                };

                activeTransformer = new Transformer.Builder(context)
                        .setVideoMimeType(videoMime)
                        .setAudioMimeType(MimeTypes.AUDIO_AAC)
                        .setEncoderFactory(encoderFactory)
                        .addListener(listener)
                        .build();

                List<Effect> videoEffects = new ArrayList<>();
                if (targetHeight > 0) {
                    videoEffects.add(Presentation.createForHeight(targetHeight));
                }

                EditedMediaItem.Builder itemBuilder = new EditedMediaItem.Builder(MediaItem.fromUri(inputUri))
                        .setEffects(new Effects(Collections.emptyList(), videoEffects));

                if (targetFps > 0) {
                    itemBuilder.setFrameRate(targetFps);
                }

                startTimeMs = System.currentTimeMillis();
                activeTransformer.start(itemBuilder.build(), outputPath);
                startPolling(durationMs, callback);
            } catch (Exception e) {
                callback.onError(e.getMessage() != null ? e.getMessage() : "Media3 init error");
            }
        });
    }

    private void startPolling(long durationMs, Callback callback) {
        ProgressHolder holder = new ProgressHolder();
        progressPoller = new Runnable() {
            @Override
            public void run() {
                if (activeTransformer == null) return;
                int state = activeTransformer.getProgress(holder);
                if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                    int pct = Math.max(0, Math.min(99, holder.progress));
                    long elapsedMs = Math.max(1, System.currentTimeMillis() - startTimeMs);
                    double speed = 0.0;
                    long etaSec = 0;
                    if (durationMs > 0 && pct > 0) {
                        double processedMs = (durationMs * pct) / 100.0;
                        speed = processedMs / elapsedMs;
                        if (speed > 0.01) {
                            etaSec = (long) (((durationMs - processedMs) / speed) / 1000.0);
                        }
                    }
                    callback.onProgress(pct, speed, etaSec);
                }
                mainHandler.postDelayed(this, 400);
            }
        };
        mainHandler.postDelayed(progressPoller, 400);
    }

    private void stopPolling() {
        if (progressPoller != null) {
            mainHandler.removeCallbacks(progressPoller);
            progressPoller = null;
        }
    }

    public void cancel() {
        mainHandler.post(() -> {
            stopPolling();
            if (activeTransformer != null) {
                activeTransformer.cancel();
                activeTransformer = null;
            }
        });
    }
}
