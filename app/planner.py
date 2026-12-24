import json

SW_VIDEO_MAP = {
    "h264": "libx264",
    "hevc": "libx265",
    "vp9": "libvpx-vp9",
    "av1": "libaom-av1",
    "mpeg4": "mpeg4",
    "prores": "prores_ks",
}

HW_VIDEO_MAP = {
    "h264": "h264_mediacodec",
    "hevc": "hevc_mediacodec",
    "vp9": "vp9_mediacodec",
    "av1": "av1_mediacodec",
}

AUDIO_MAP = {
    "aac": "aac",
    "opus": "libopus",
    "mp3": "libmp3lame",
    "flac": "flac",
    "ac3": "ac3",
    "vorbis": "libvorbis",
    "copy": "copy",
}

RES_HEIGHT = {
    "original": 0,
    "4k": 2160,
    "1080p": 1080,
    "720p": 720,
    "480p": 480,
}

MIME_MAP = {
    "mp4": "video/mp4",
    "mkv": "video/x-matroska",
    "webm": "video/webm",
    "avi": "video/x-msvideo",
    "mov": "video/quicktime",
    "flv": "video/x-flv",
    "ts": "video/mp2t",
    "3gp": "video/3gpp",
    "m4v": "video/x-m4v",
}


def build_plan(config_json: str, hw_caps_json: str, force_software: bool = False) -> str:
    cfg = json.loads(config_json)
    hw = json.loads(hw_caps_json)

    fmt = cfg.get("format", "mp4").lower()
    vcodec = cfg.get("videoCodec", "h264").lower()
    acodec = cfg.get("audioCodec", "aac").lower()
    engine_pref = cfg.get("engine", "auto").lower()
    resolution = cfg.get("resolution", "original").lower()
    fps = cfg.get("fps", "original").lower()
    rate_mode = cfg.get("rateMode", "bitrate").lower()
    bitrate_kbps = int(cfg.get("bitrateKbps", 4000))
    crf = int(cfg.get("crf", 23))
    audio_kbps = int(cfg.get("audioBitrateKbps", 128))
    remux_only = bool(cfg.get("remuxOnly", False))

    target_height = RES_HEIGHT.get(resolution, 0)
    target_fps = 0 if fps == "original" else int(fps)
    mime = MIME_MAP.get(fmt, "video/mp4")

    # 1. Instant Remux (Direct Stream Copy)
    if remux_only:
        args = ["-y", "-i", "{INPUT}", "-map", "0", "-c", "copy"]
        if fmt in ("mp4", "mov", "m4v"):
            args += ["-movflags", "+faststart"]
        args.append("{OUTPUT}")
        return json.dumps({
            "engine": "remux",
            "mimeType": mime,
            "extension": fmt,
            "ffmpegArgs": args,
            "label": "Direct Stream Copy (Remux)"
        })

    # Container sanity adjustments
    if fmt == "webm" and vcodec not in ("vp9", "av1"):
        vcodec = "vp9"
    if fmt == "webm" and acodec not in ("opus", "vorbis", "copy"):
        acodec = "opus"

    hw_ok = bool(hw.get(vcodec, False)) and not force_software

    # 2. Prefer AndroidX Media3 Transformer for MP4 + HW H.264/HEVC + AAC
    if (
        engine_pref in ("auto", "hardware")
        and hw_ok
        and fmt == "mp4"
        and vcodec in ("h264", "hevc")
        and acodec in ("aac", "copy")
        and rate_mode == "bitrate"
    ):
        return json.dumps({
            "engine": "media3",
            "mimeType": mime,
            "extension": fmt,
            "videoCodec": vcodec,
            "audioCodec": "aac",
            "targetHeight": target_height,
            "targetFps": target_fps,
            "bitrateBps": bitrate_kbps * 1000,
            "label": f"Media3 Hardware ({vcodec.upper()})"
        })

    # 3. FFmpeg Hardware or Multi-threaded Software
    use_hw_ffmpeg = (engine_pref in ("auto", "hardware")) and hw_ok and (vcodec in HW_VIDEO_MAP)
    ff_vcodec = HW_VIDEO_MAP[vcodec] if use_hw_ffmpeg else SW_VIDEO_MAP.get(vcodec, "libx264")
    ff_acodec = AUDIO_MAP.get(acodec, "aac")

    args = ["-y", "-threads", "0", "-i", "{INPUT}"]

    # Video filters
    vfilters = []
    if target_height > 0:
        vfilters.append(f"scale=-2:{target_height}")
    if target_fps > 0:
        vfilters.append(f"fps={target_fps}")
    if vfilters:
        args += ["-vf", ",".join(vfilters)]

    args += ["-c:v", ff_vcodec]

    if use_hw_ffmpeg:
        args += ["-b:v", f"{bitrate_kbps}k"]
    else:
        if ff_vcodec in ("libx264", "libx265"):
            args += ["-preset", "veryfast"]
            if rate_mode == "crf":
                args += ["-crf", str(crf)]
            else:
                args += ["-b:v", f"{bitrate_kbps}k"]
        elif ff_vcodec == "libvpx-vp9":
            args += ["-deadline", "realtime", "-cpu-used", "6", "-row-mt", "1"]
            if rate_mode == "crf":
                args += ["-crf", str(crf), "-b:v", "0"]
            else:
                args += ["-b:v", f"{bitrate_kbps}k"]
        elif ff_vcodec == "libaom-av1":
            args += ["-cpu-used", "8", "-row-mt", "1"]
            if rate_mode == "crf":
                args += ["-crf", str(crf), "-b:v", "0"]
            else:
                args += ["-b:v", f"{bitrate_kbps}k"]
        elif ff_vcodec == "prores_ks":
            args += ["-profile:v", "2"]
        else:
            args += ["-b:v", f"{bitrate_kbps}k"]

    args += ["-pix_fmt", "yuv420p"]

    # Audio settings
    args += ["-c:a", ff_acodec]
    if ff_acodec != "copy" and ff_acodec != "flac":
        args += ["-b:a", f"{audio_kbps}k"]

    if fmt in ("mp4", "mov", "m4v"):
        args += ["-movflags", "+faststart"]

    args.append("{OUTPUT}")

    return json.dumps({
        "engine": "ffmpeg_hw" if use_hw_ffmpeg else "ffmpeg_sw",
        "mimeType": mime,
        "extension": fmt,
        "ffmpegArgs": args,
        "label": f"FFmpeg {'Hardware' if use_hw_ffmpeg else 'Software'} ({ff_vcodec})"
    })
