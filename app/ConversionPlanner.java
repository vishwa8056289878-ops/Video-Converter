package com.fastmedia.converter;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Builds conversion plans locally; no Python runtime or network access is required. */
public final class ConversionPlanner {
    private static final Set<String> FORMATS = new HashSet<>(Arrays.asList(
            "mp4", "mkv", "webm", "avi", "mov", "flv", "ts", "3gp", "m4v"));

    private ConversionPlanner() {}

    public static JSONObject buildPlan(String configJson, String hwCapsJson, boolean forceSoftware,
                                       int sourceHeight, double sourceFps) throws Exception {
        JSONObject cfg = new JSONObject(configJson);
        JSONObject hw = new JSONObject(hwCapsJson);

        String format = cfg.optString("format", "mp4").toLowerCase();
        if (!FORMATS.contains(format)) format = "mp4";
        String videoCodec = cfg.optString("videoCodec", "h264").toLowerCase();
        String audioCodec = cfg.optString("audioCodec", "aac").toLowerCase();
        String enginePref = cfg.optString("engine", "auto").toLowerCase();
        String resolution = cfg.optString("resolution", "original").toLowerCase();
        String fpsSetting = cfg.optString("fps", "original").toLowerCase();
        String rateMode = cfg.optString("rateMode", "bitrate").toLowerCase();

        int bitrateKbps = clamp(cfg.optInt("bitrateKbps", 4500), 256, 50000);
        int crf = clamp(cfg.optInt("crf", 23), 16, 36);
        int audioKbps = clamp(cfg.optInt("audioBitrateKbps", 128), 64, 320);
        int targetHeight = heightFor(resolution);
        // Do not spend time upscaling or manufacturing duplicate frames.
        if (targetHeight > 0 && sourceHeight > 0) targetHeight = Math.min(targetHeight, sourceHeight);
        int targetFps = fpsSetting.equals("original") ? 0 : parseBoundedInt(fpsSetting, 0, 1, 120);
        if (targetFps > 0 && sourceFps > 0.0) targetFps = Math.min(targetFps, (int) Math.round(sourceFps));
        String mime = mimeFor(format);

        if (cfg.optBoolean("remuxOnly", false)) {
            JSONArray args = new JSONArray();
            add(args, "-hide_banner", "-nostdin", "-y", "-i", "{INPUT}",
                    "-map", "0:v?", "-map", "0:a?", "-map_metadata", "0",
                    "-sn", "-dn", "-c", "copy");
            if (format.equals("mp4") || format.equals("mov") || format.equals("m4v")) {
                add(args, "-movflags", "+faststart");
            }
            args.put("{OUTPUT}");
            return new JSONObject()
                    .put("engine", "remux")
                    .put("mimeType", mime)
                    .put("extension", format)
                    .put("ffmpegArgs", args)
                    .put("label", "Instant remux (no re-encoding)");
        }

        // Keep WebM output compatible with its supported video/audio codec families.
        if (format.equals("webm")) {
            if (!videoCodec.equals("vp9") && !videoCodec.equals("av1")) videoCodec = "vp9";
            if (!audioCodec.equals("opus") && !audioCodec.equals("vorbis")
                    && !audioCodec.equals("copy")) audioCodec = "opus";
        }

        boolean hasHardwareEncoder = hw.optBoolean(videoCodec, false) && !forceSoftware;
        boolean canUseMedia3 = hasHardwareEncoder
                && format.equals("mp4")
                && (videoCodec.equals("h264") || videoCodec.equals("hevc"))
                && audioCodec.equals("aac")
                && rateMode.equals("bitrate");

        if (enginePref.equals("hardware") && !canUseMedia3) {
            return new JSONObject()
                    .put("engine", "unsupported")
                    .put("mimeType", mime)
                    .put("extension", format)
                    .put("error", "Hardware-only mode on this device supports MP4 with hardware H.264/HEVC and AAC. Select Auto or Software for this combination.")
                    .put("label", "Unsupported hardware-only combination");
        }

        // Media3 uses Android MediaCodec directly. Do not route through FFmpeg's
        // *_mediacodec encoders: their availability is build-dependent and cannot
        // be inferred reliably from Android's MediaCodec list.
        if ((enginePref.equals("auto") || enginePref.equals("hardware")) && canUseMedia3) {
            return new JSONObject()
                    .put("engine", "media3")
                    .put("mimeType", mime)
                    .put("extension", format)
                    .put("videoCodec", videoCodec)
                    .put("audioCodec", "aac")
                    .put("targetHeight", targetHeight)
                    .put("targetFps", targetFps)
                    .put("bitrateBps", bitrateKbps * 1000)
                    .put("label", "Android hardware encoder (" + videoCodec.toUpperCase() + ")");
        }

        // Software fallback: deliberately use a fast encoder preset and bounded
        // worker count to reduce CPU contention and thermal throttling on phones.
        String ffVideoCodec = softwareVideoCodec(videoCodec);
        String ffAudioCodec = softwareAudioCodec(audioCodec);
        JSONArray args = new JSONArray();
        add(args, "-hide_banner", "-nostdin", "-y", "-i", "{INPUT}",
                "-map", "0:v:0?", "-map", "0:a:0?", "-map_metadata", "0", "-sn", "-dn",
                "-max_muxing_queue_size", "2048", "-c:v", ffVideoCodec);

        JSONArray filters = new JSONArray();
        if (targetHeight > 0) filters.put("scale=-2:" + targetHeight);
        if (targetFps > 0) filters.put("fps=" + targetFps);
        if (filters.length() > 0) {
            StringBuilder filter = new StringBuilder();
            for (int i = 0; i < filters.length(); i++) {
                if (i > 0) filter.append(',');
                filter.append(filters.getString(i));
            }
            add(args, "-vf", filter.toString());
        }

        if (ffVideoCodec.equals("libx264") || ffVideoCodec.equals("libx265")) {
            add(args, "-preset", "ultrafast", "-threads:v", "4");
            if (rateMode.equals("crf")) {
                add(args, "-crf", String.valueOf(crf));
            } else {
                add(args, "-b:v", bitrateKbps + "k");
            }
        } else if (ffVideoCodec.equals("libvpx-vp9")) {
            add(args, "-deadline", "realtime", "-cpu-used", "8", "-row-mt", "1", "-threads", "4");
            if (rateMode.equals("crf")) add(args, "-crf", String.valueOf(crf), "-b:v", "0");
            else add(args, "-b:v", bitrateKbps + "k");
        } else if (ffVideoCodec.equals("libaom-av1")) {
            add(args, "-cpu-used", "8", "-row-mt", "1", "-threads", "4");
            if (rateMode.equals("crf")) add(args, "-crf", String.valueOf(crf), "-b:v", "0");
            else add(args, "-b:v", bitrateKbps + "k");
        } else if (ffVideoCodec.equals("prores_ks")) {
            add(args, "-profile:v", "2", "-pix_fmt", "yuv422p10le");
        } else {
            add(args, "-threads:v", "4", "-b:v", bitrateKbps + "k");
        }

        if (!ffVideoCodec.equals("prores_ks")) add(args, "-pix_fmt", "yuv420p");
        add(args, "-c:a", ffAudioCodec);
        if (!ffAudioCodec.equals("copy") && !ffAudioCodec.equals("flac")) {
            add(args, "-b:a", audioKbps + "k");
        }
        if (format.equals("mp4") || format.equals("mov") || format.equals("m4v")) {
            add(args, "-movflags", "+faststart");
        }
        args.put("{OUTPUT}");

        return new JSONObject()
                .put("engine", "ffmpeg_sw")
                .put("mimeType", mime)
                .put("extension", format)
                .put("ffmpegArgs", args)
                .put("label", "FFmpeg software (" + ffVideoCodec + ", fast preset)");
    }

    private static String softwareVideoCodec(String codec) {
        switch (codec) {
            case "hevc": return "libx265";
            case "vp9": return "libvpx-vp9";
            case "av1": return "libaom-av1";
            case "mpeg4": return "mpeg4";
            case "prores": return "prores_ks";
            case "h264":
            default: return "libx264";
        }
    }

    private static String softwareAudioCodec(String codec) {
        switch (codec) {
            case "opus": return "libopus";
            case "mp3": return "libmp3lame";
            case "flac": return "flac";
            case "ac3": return "ac3";
            case "vorbis": return "libvorbis";
            case "copy": return "copy";
            case "aac":
            default: return "aac";
        }
    }

    private static int heightFor(String resolution) {
        switch (resolution) {
            case "4k": return 2160;
            case "1080p": return 1080;
            case "720p": return 720;
            case "480p": return 480;
            default: return 0;
        }
    }

    private static int parseBoundedInt(String value, int fallback, int min, int max) {
        try { return clamp(Integer.parseInt(value), min, max); }
        catch (NumberFormatException ignored) { return fallback; }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static String mimeFor(String format) {
        switch (format) {
            case "mkv": return "video/x-matroska";
            case "webm": return "video/webm";
            case "avi": return "video/x-msvideo";
            case "mov": return "video/quicktime";
            case "flv": return "video/x-flv";
            case "ts": return "video/mp2t";
            case "3gp": return "video/3gpp";
            case "m4v": return "video/x-m4v";
            case "mp4":
            default: return "video/mp4";
        }
    }

    private static void add(JSONArray array, String... values) {
        for (String value : values) array.put(value);
    }
}
