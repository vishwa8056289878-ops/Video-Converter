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

/** Hardware-first transcoding using Android MediaCodec via Media3 Transformer. */
public final class HardwareTranscoder {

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
            stopPolling();
            try {
                String videoMime = "hevc".equalsIgnoreCase(videoCodec)
                        ? MimeTypes.VIDEO_H265 : MimeTypes.VIDEO_H264;

                DefaultEncoderFactory encoderFactory = new DefaultEncoderFactory.Builder(context)
                        .setRequestedVideoEncoderSettings(
                                new VideoEncoderSettings.Builder().setBitrate(bitrateBps).build())
                        .setEnableFallback(false)
                        .setEnableFormatFallback(false)
                        .build();

                Transformer.Listener listener = new Transformer.Listener() {
                    @Override
                    public void onCompleted(@NonNull Composition composition,
                                            @NonNull ExportResult exportResult) {
                        stopPolling();
                        activeTransformer = null;
                        callback.onProgress(100, 0.0, 0);
                        callback.onSuccess(outputPath);
                    }

                    @Override
                    public void onError(@NonNull Composition composition,
                                        @NonNull ExportResult exportResult,
                                        @NonNull ExportException exportException) {
                        stopPolling();
                        activeTransformer = null;
                        String message = exportException.getMessage();
                        callback.onError(message != null ? message : "MediaCodec hardware export failed");
                    }
                };

                activeTransformer = new Transformer.Builder(context)
                        .setVideoMimeType(videoMime)
                        .setAudioMimeType(MimeTypes.AUDIO_AAC)
                        .setEncoderFactory(encoderFactory)
                        .addListener(listener)
                        .build();

                List<Effect> videoEffects = new ArrayList<>(1);
                if (targetHeight > 0) videoEffects.add(Presentation.createForHeight(targetHeight));

                EditedMediaItem.Builder itemBuilder = new EditedMediaItem.Builder(MediaItem.fromUri(inputUri))
                        .setEffects(new Effects(Collections.emptyList(), videoEffects));
                if (targetFps > 0) itemBuilder.setFrameRate(targetFps);

                startTimeMs = System.currentTimeMillis();
                activeTransformer.start(itemBuilder.build(), outputPath);
                startPolling(durationMs, callback);
            } catch (Exception e) {
                stopPolling();
                activeTransformer = null;
                callback.onError(e.getMessage() != null ? e.getMessage() : "Media3 initialization failed");
            }
        });
    }

    private void startPolling(long durationMs, Callback callback) {
        ProgressHolder holder = new ProgressHolder();
        progressPoller = new Runnable() {
            @Override
            public void run() {
                Transformer transformer = activeTransformer;
                if (transformer == null) return;
                int state = transformer.getProgress(holder);
                if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                    int percent = Math.max(0, Math.min(99, holder.progress));
                    long elapsedMs = Math.max(1, System.currentTimeMillis() - startTimeMs);
                    double speed = 0.0;
                    long etaSeconds = 0;
                    if (durationMs > 0 && percent > 0) {
                        double processedMs = (durationMs * percent) / 100.0;
                        speed = processedMs / elapsedMs;
                        if (speed > 0.01) {
                            etaSeconds = (long) (((durationMs - processedMs) / speed) / 1000.0);
                        }
                    }
                    callback.onProgress(percent, speed, etaSeconds);
                }
                if (activeTransformer != null) mainHandler.postDelayed(this, 500);
            }
        };
        mainHandler.postDelayed(progressPoller, 500);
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
            Transformer transformer = activeTransformer;
            activeTransformer = null;
            if (transformer != null) transformer.cancel();
        });
    }
}
