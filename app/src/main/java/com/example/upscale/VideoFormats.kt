package com.example.upscale

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder

/** Формат съёмки, который система отдаёт приложению. high: только через высокоскоростной режим. */
data class VideoFormat(val width: Int, val height: Int, val fps: Int, val high: Boolean = false) {
    val key get() = "${width}x${height}x$fps"
    val size get() = "${width}x$height"
    val sizeName get() = when {
        width == 3840 && height == 2160 -> "4K"
        width * 9 == height * 16 -> "${height}p"
        else -> "$width×$height"
    }

    companion object {
        fun list(info: CameraCharacteristics): List<VideoFormat> {
            val map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
            val ranges = info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
            val result = mutableListOf<VideoFormat>()
            for (size in map.getOutputSizes(MediaRecorder::class.java).orEmpty()) {
                if (size.width < 640 || size.height < 480 || size.width > 3840 || size.height > 2160) continue
                val duration = map.getOutputMinFrameDuration(MediaRecorder::class.java, size)
                val max = if (duration > 0) 1e9 / duration else 30.0
                for (fps in listOf(24, 30, 60)) {
                    if (fps <= max + 0.5 && ranges.any { it.upper == fps }) result.add(VideoFormat(size.width, size.height, fps))
                }
            }
            val fast = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO) == true
            if (fast) for (size in map.highSpeedVideoSizes) {
                for (range in map.getHighSpeedVideoFpsRangesFor(size)) {
                    val format = VideoFormat(size.width, size.height, range.upper, true)
                    if (range.upper >= 90 && format !in result) result.add(format)
                }
            }
            val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            return result.filter { f ->
                // то, что не сможет записать кодировщик, не предлагаем
                codecs.codecInfos.any { codec ->
                    codec.isEncoder && codec.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) } &&
                        codec.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC).videoCapabilities
                            .isSizeSupported(f.width, f.height)
                }
            }.sortedWith(compareByDescending<VideoFormat> { it.width.toLong() * it.height }.thenBy { it.fps })
        }
    }
}
