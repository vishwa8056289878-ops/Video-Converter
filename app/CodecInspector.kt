package com.fastmedia.converter

import android.content.Context
import android.media.MediaCodecList
import android.net.Uri
import android.os.Build
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFprobeKit
import org.json.JSONObject
import java.util.Locale

object CodecInspector {

    @JvmStatic
    fun getHardwareCapabilitiesJson(): String {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        // Only report codecs consumed by the Media3 hardware-transcode path.
        val codecs = mapOf(
            "h264" to "video/avc",
            "hevc" to "video/hevc"
        )
        val result = JSONObject()
        for ((key, mime) in codecs) {
            var hwSupported = false
            for (info in list.codecInfos) {
                if (!info.isEncoder) continue
                val isHardware = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    !info.isSoftwareOnly && (info.isHardwareAccelerated || info.isVendor)
                } else {
                    val name = info.name.lowercase(Locale.ROOT)
                    !name.startsWith("omx.google.") && !name.startsWith("c2.android.")
                }
                if (!isHardware) continue
                if (info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) {
                    hwSupported = true
                    break
                }
            }
            result.put(key, hwSupported)
        }
        return result.toString()
    }

    @JvmStatic
    fun probeMediaJson(context: Context, uri: Uri, displayName: String): String {
        val out = JSONObject()
        out.put("uri", uri.toString())
        out.put("name", displayName)
        try {
            val safPath = FFmpegKitConfig.getSafParameterForRead(context, uri)
            val session = FFprobeKit.getMediaInformation(safPath)
            val info = session.mediaInformation
            val durationSec = info?.duration?.toDoubleOrNull() ?: 0.0
            val bitrateKbps = (info?.bitrate?.toLongOrNull() ?: 0L) / 1000L

            var width = 0
            var height = 0
            var vCodec = "unknown"
            var aCodec = "none"
            var fps = "0"

            val streams = info?.streams
            if (streams != null) {
                for (stream in streams) {
                    when (stream.type) {
                        "video" -> {
                            if (vCodec == "unknown") {
                                vCodec = stream.codec ?: "unknown"
                                width = stream.width?.toInt() ?: 0
                                height = stream.height?.toInt() ?: 0
                                fps = parseFps(stream.averageFrameRate ?: stream.realFrameRate)
                            }
                        }
                        "audio" -> {
                            if (aCodec == "none") {
                                aCodec = stream.codec ?: "unknown"
                            }
                        }
                    }
                }
            }

            out.put("resolution", if (width > 0 && height > 0) "${width}x${height}" else "Unknown")
            out.put("width", width)
            out.put("height", height)
            out.put("videoCodec", vCodec)
            out.put("audioCodec", aCodec)
            out.put("fps", fps)
            out.put("bitrateKbps", bitrateKbps)
            out.put("durationMs", (durationSec * 1000.0).toLong())
        } catch (e: Exception) {
            out.put("error", e.message ?: "Probe failed")
        }
        return out.toString()
    }

    private fun parseFps(raw: String?): String {
        if (raw.isNullOrBlank()) return "0"
        return if (raw.contains("/")) {
            val parts = raw.split("/")
            val num = parts.getOrNull(0)?.toDoubleOrNull() ?: 0.0
            val den = parts.getOrNull(1)?.toDoubleOrNull() ?: 1.0
            if (den > 0) String.format(Locale.US, "%.2f", num / den) else "0"
        } else {
            raw
        }
    }
}
