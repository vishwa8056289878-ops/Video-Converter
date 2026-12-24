package com.fastmedia.converter;

import android.content.Context;
import android.net.Uri;

import com.arthenica.ffmpegkit.FFmpegKit;
import com.arthenica.ffmpegkit.FFmpegKitConfig;
import com.arthenica.ffmpegkit.FFmpegSession;
import com.arthenica.ffmpegkit.ReturnCode;

import java.util.List;

public class FfmpegEngine {

    public interface Callback {
        void onProgress(int percent, double speed, long etaSeconds);
        void onSuccess(String outputPath);
        void onError(String message, boolean wasCancelled);
    }

    private final Context context;
    private volatile long activeSessionId = -1L;

    public FfmpegEngine(Context context) {
        this.context = context.getApplicationContext();
    }

    public void run(Uri inputUri, String outputPath, List<String> templateArgs, long durationMs, Callback callback) {
        String safInput = FFmpegKitConfig.getSafParameterForRead(context, inputUri);
        String[] cmd = new String[templateArgs.size()];
        for (int i = 0; i < templateArgs.size(); i++) {
            String arg = templateArgs.get(i);
            if ("{INPUT}".equals(arg)) {
                cmd[i] = safInput;
            } else if ("{OUTPUT}".equals(arg)) {
                cmd[i] = outputPath;
            } else {
                cmd[i] = arg;
            }
        }

        FFmpegSession session = FFmpegKit.executeWithArgumentsAsync(
                cmd,
                completedSession -> {
                    activeSessionId = -1L;
                    ReturnCode rc = completedSession.getReturnCode();
                    if (ReturnCode.isSuccess(rc)) {
                        callback.onProgress(100, 0.0, 0);
                        callback.onSuccess(outputPath);
                    } else if (ReturnCode.isCancel(rc)) {
                        callback.onError("Cancelled by user", true);
                    } else {
                        String failLog = completedSession.getFailStackTrace();
                        if (failLog == null || failLog.isEmpty()) {
                            failLog = "FFmpeg exited with code " + rc;
                        }
                        callback.onError(failLog, false);
                    }
                },
                log -> { /* Optional log hook */ },
                stats -> {
                    if (durationMs > 0) {
                        double timeMs = stats.getTime();
                        int pct = (int) Math.max(0, Math.min(99, (timeMs / durationMs) * 100.0));
                        double speed = stats.getSpeed();
                        long etaSec = 0;
                        if (speed > 0.01) {
                            etaSec = (long) (((durationMs - timeMs) / speed) / 1000.0);
                        }
                        callback.onProgress(pct, speed, etaSec);
                    }
                }
        );
        activeSessionId = session.getSessionId();
    }

    public void cancel() {
        long id = activeSessionId;
        if (id != -1L) {
            FFmpegKit.cancel(id);
            activeSessionId = -1L;
        } else {
            FFmpegKit.cancel();
        }
    }
}
