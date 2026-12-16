package com.example.xszvideo

import android.content.Context
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil

class VideoInfo(
    val width: Int, val height: Int, val fps: Float, val durationUs: Long, val rotation: Int,
    val mime: String, val hdrSource: Boolean, val hasAudio: Boolean,
)

object Probe {
    fun read(context: Context, uri: Uri): VideoInfo {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(context, uri, null)
            var video: MediaFormat? = null
            var audio = false
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
                if (video == null && mime.startsWith("video/")) video = f
                if (mime.startsWith("audio/")) audio = true
            }
            video ?: error("в файле нет видеодорожки")
            var fps = if (video.containsKey(MediaFormat.KEY_FRAME_RATE)) video.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() else 0f
            val duration = if (video.containsKey(MediaFormat.KEY_DURATION)) video.getLong(MediaFormat.KEY_DURATION) else 0L
            if (fps <= 1f) {
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(context, uri)
                    val frames = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toFloatOrNull()
                    if (frames != null && duration > 0) fps = frames * 1_000_000f / duration
                } finally { r.release() }
            }
            if (fps <= 1f) fps = 30f
            val transfer = if (video.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) video.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else 0
            return VideoInfo(
                video.getInteger(MediaFormat.KEY_WIDTH), video.getInteger(MediaFormat.KEY_HEIGHT), fps, duration,
                if (video.containsKey(MediaFormat.KEY_ROTATION)) video.getInteger(MediaFormat.KEY_ROTATION) else 0,
                video.getString(MediaFormat.KEY_MIME)!!,
                transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG, audio,
            )
        } finally { ex.release() }
    }

    /** Подходящие кодеры HEVC: сначала аппаратные. */
    fun encoders(mime: String): List<MediaCodecInfo> =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && mime in it.supportedTypes }
            .sortedBy { if (it.isHardwareAccelerated) 0 else 1 }

    /** null, если какой-то HEVC-кодер берёт такой размер (и 10 бит для HDR); иначе подробное объяснение. */
    fun encoderCheck(width: Int, height: Int, hdr: Boolean): String? {
        val lines = ArrayList<String>()
        for (info in encoders(MediaFormat.MIMETYPE_VIDEO_HEVC)) {
            try {
                val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                val v = caps.videoCapabilities
                val size = v.isSizeSupported(width, height)
                val main10 = caps.profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                    it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 }
                if (size) return null
                lines.add("${info.name}: размер ${width}x$height " + (if (size) "берёт" else
                    "не берёт (от ${v.supportedWidths.lower}x${v.supportedHeights.lower} до ${v.supportedWidths.upper}x${v.supportedHeights.upper}, шаг ${v.widthAlignment}x${v.heightAlignment})") +
                    (if (hdr) ", 10 бит " + (if (main10) "есть" else "нет") else ""))
            } catch (e: Throwable) { lines.add("${info.name}: ${e.message}") }
        }
        return if (lines.isEmpty()) "На телефоне нет кодера HEVC" else lines.joinToString("\n")
    }

    const val COLOR_P010 = 54 // MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010
}

/** Покадровое чтение видео: кадр в RGB и его время. */
class Decoder(private val context: Context, private val uri: Uri, private val limitUs: Long) : AutoCloseable {
    private val extractor = MediaExtractor()
    private val codec: MediaCodec
    private val info = MediaCodec.BufferInfo()
    private var inputDone = false
    private var outputDone = false
    var width = 0; private set
    var height = 0; private set
    private var left = 0
    private var top = 0
    private var matrix = Convert.Matrix(MediaFormat.COLOR_STANDARD_BT709, false)
    private var matrixKnown = false

    init {
        extractor.setDataSource(context, uri, null)
        var index = -1
        for (i in 0 until extractor.trackCount) {
            if (extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/")) { index = i; break }
        }
        require(index >= 0) { "в файле нет видеодорожки" }
        extractor.selectTrack(index)
        val format = extractor.getTrackFormat(index)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()
        width = format.getInteger(MediaFormat.KEY_WIDTH)
        height = format.getInteger(MediaFormat.KEY_HEIGHT)
        readMatrix(format)
    }

    private fun readMatrix(f: MediaFormat) {
        val full = f.containsKey(MediaFormat.KEY_COLOR_RANGE) && f.getInteger(MediaFormat.KEY_COLOR_RANGE) == MediaFormat.COLOR_RANGE_FULL
        val std = if (f.containsKey(MediaFormat.KEY_COLOR_STANDARD)) f.getInteger(MediaFormat.KEY_COLOR_STANDARD) else 0
        if (std != 0) {
            matrix = Convert.Matrix(std, full)
            matrixKnown = true
        } else if (!matrixKnown) {
            // стандарт не указан: по умолчанию HD это BT.709, SD это BT.601
            matrix = Convert.Matrix(if (height >= 720) MediaFormat.COLOR_STANDARD_BT709 else MediaFormat.COLOR_STANDARD_BT601_PAL, full)
        }
    }

    /** Следующий кадр или null в конце. alloc получает размер и отдаёт буфер. */
    fun next(alloc: (Int, Int) -> RgbImage): Pair<RgbImage, Long>? {
        while (!outputDone) {
            if (!inputDone) {
                val i = codec.dequeueInputBuffer(0)
                if (i >= 0) {
                    val n = extractor.readSampleData(codec.getInputBuffer(i)!!, 0)
                    val t = extractor.sampleTime
                    if (n < 0 || (limitUs > 0 && t > limitUs)) {
                        codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(i, 0, n, t, 0)
                        extractor.advance()
                    }
                }
            }
            val o = codec.dequeueOutputBuffer(info, 10_000)
            when {
                o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = codec.outputFormat
                    if (f.containsKey("crop-left") && f.containsKey("crop-right")) {
                        left = f.getInteger("crop-left"); top = f.getInteger("crop-top")
                        width = f.getInteger("crop-right") - left + 1
                        height = f.getInteger("crop-bottom") - top + 1
                    } else {
                        width = f.getInteger(MediaFormat.KEY_WIDTH); height = f.getInteger(MediaFormat.KEY_HEIGHT)
                    }
                    readMatrix(f)
                }
                o >= 0 -> {
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    var result: Pair<RgbImage, Long>? = null
                    if (info.size > 0) {
                        val image = codec.getOutputImage(o)
                        if (image != null) {
                            try {
                                val rgb = alloc(width, height)
                                Convert.yuvToRgb(image, left, top, width, height, matrix, rgb)
                                result = rgb to info.presentationTimeUs
                            } finally { image.close() }
                        }
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (eos) outputDone = true
                    if (result != null) return result
                }
            }
        }
        return null
    }

    override fun close() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { extractor.release() }
    }
}

/** Контейнер MP4: видео от кодера и звук как есть из исходника. */
class Mux(fd: FileDescriptor, rotation: Int, private val audioFormat: MediaFormat?) {
    private val muxer = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private var video = -1
    private var audio = -1
    var started = false; private set

    init { if (rotation != 0) muxer.setOrientationHint(rotation) }

    fun start(videoFormat: MediaFormat) {
        video = muxer.addTrack(videoFormat)
        if (audioFormat != null) audio = try { muxer.addTrack(audioFormat) } catch (e: Throwable) { -1 }
        muxer.start()
        started = true
    }

    fun writeVideo(buf: ByteBuffer, info: MediaCodec.BufferInfo) = muxer.writeSampleData(video, buf, info)

    /** Звук копируется целиком, без пережатия; обрезается по limitUs. */
    fun copyAudio(context: Context, uri: Uri, limitUs: Long) {
        if (audio < 0) return
        val ex = MediaExtractor()
        try {
            ex.setDataSource(context, uri, null)
            var track = -1
            for (i in 0 until ex.trackCount) if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")) { track = i; break }
            if (track < 0) return
            ex.selectTrack(track)
            val buf = ByteBuffer.allocate(1 shl 20)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val n = ex.readSampleData(buf, 0)
                val t = ex.sampleTime
                if (n < 0 || (limitUs > 0 && t > limitUs)) break
                info.set(0, n, t, if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                muxer.writeSampleData(audio, buf, info)
                ex.advance()
            }
        } finally { ex.release() }
    }

    fun finish() {
        if (started) runCatching { muxer.stop() }
        runCatching { muxer.release() }
    }
}

/** HEVC-кодер, в который кадры подаются как YUV. 10 бит и HDR10, если hdr. */
class Encoder(private val width: Int, private val height: Int, fps: Float, private val hdr: Boolean, private val mux: Mux) {
    private val codec: MediaCodec
    private val info = MediaCodec.BufferInfo()
    val name: String
    /** true, если кодер взял настоящие 10 бит; иначе HDR идёт в 8 бит. */
    val tenBit: Boolean
    private var finished = false

    init {
        val mime = MediaFormat.MIMETYPE_VIDEO_HEVC
        val flexible = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        var made: MediaCodec? = null
        var made_name = ""
        var made_ten = false
        var last: Throwable? = null
        for (candidate in Probe.encoders(mime)) {
            val caps = try { candidate.getCapabilitiesForType(mime) } catch (e: Throwable) { continue }
            if (!caps.videoCapabilities.isSizeSupported(width, height)) continue
            // (формат входа, профиль, 10 бит). Для HDR сначала настоящие 10 бит, потом запасной вариант в 8 бит.
            val attempts = if (!hdr) listOf(Triple(flexible, 0, false)) else {
                val ten = (if (Probe.COLOR_P010 in caps.colorFormats) listOf(Probe.COLOR_P010) else emptyList()) + flexible
                ten.flatMap { c -> listOf(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10,
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10).map { Triple(c, it, true) } } +
                    Triple(flexible, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain, false)
            }
            for ((color, profile, ten) in attempts) {
                var c: MediaCodec? = null
                try {
                    val bitrate = (width.toLong() * height * ceil(fps) * (if (hdr) 0.12 else 0.10)).toLong()
                        .coerceIn(8_000_000L, caps.videoCapabilities.bitrateRange.upper.toLong()).toInt()
                    val f = MediaFormat.createVideoFormat(mime, width, height)
                    f.setInteger(MediaFormat.KEY_COLOR_FORMAT, color)
                    f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    f.setInteger(MediaFormat.KEY_FRAME_RATE, ceil(fps).toInt())
                    f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                    f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                    if (hdr) {
                        f.setInteger(MediaFormat.KEY_PROFILE, profile)
                        f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                        f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
                        f.setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, hdr10Info())
                    } else {
                        f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                        f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                    }
                    c = MediaCodec.createByCodecName(candidate.name)
                    c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    c.start()
                    made = c
                    made_name = candidate.name
                    made_ten = ten
                    break
                } catch (e: Throwable) {
                    last = e
                    runCatching { c?.release() }
                }
            }
            if (made != null) break
        }
        codec = made ?: throw IllegalStateException(
            "кодер HEVC не открылся для ${width}x$height" + (if (hdr) " в 10 бит" else "") + (last?.let { ": ${it.message}" } ?: ""))
        name = made_name
        tenBit = made_ten
    }

    /** Статические метаданные HDR10: примари BT.2020, яркость до 1000 нит. */
    private fun hdr10Info(): ByteBuffer {
        val b = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN)
        b.put(0)
        for (v in intArrayOf(35400, 14600, 8500, 39850, 6550, 2300, 15635, 16450, 1000, 50, 1000, 400)) b.putShort(v.toShort())
        b.flip()
        return b
    }

    /** Подаёт кадр: fill заполняет плоскости изображения. */
    fun frame(ptsUs: Long, fill: (Image) -> Unit) {
        var i = codec.dequeueInputBuffer(10_000)
        while (i < 0) {
            drain()
            i = codec.dequeueInputBuffer(10_000)
        }
        val image = codec.getInputImage(i) ?: throw IllegalStateException("кодер $name не принимает кадры как изображение")
        try {
            check((image.format == Probe.COLOR_P010) == tenBit) { "кодер $name принял настройки, но формат входа ${image.format} не совпал с ожидаемым" }
            fill(image)
        } finally { image.close() }
        codec.queueInputBuffer(i, 0, codec.getInputBuffer(i)!!.capacity(), ptsUs, 0)
        drain()
    }

    private fun drain(untilEnd: Boolean = false) {
        var idle = 0
        while (true) {
            val o = codec.dequeueOutputBuffer(info, if (untilEnd) 100_000 else 0)
            when {
                o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> mux.start(codec.outputFormat)
                o >= 0 -> {
                    val buf = codec.getOutputBuffer(o)!!
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (info.size > 0 && !config && mux.started) {
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        mux.writeVideo(buf, info)
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { finished = true; return }
                }
                o == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!untilEnd) return
                    // кодер молчит больше минуты: считаем, что он завис
                    if (++idle > 600) throw IllegalStateException("кодер $name не отвечает")
                }
            }
        }
    }

    fun finish() {
        var i = codec.dequeueInputBuffer(10_000)
        while (i < 0) { drain(); i = codec.dequeueInputBuffer(10_000) }
        codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        drain(untilEnd = true)
    }

    fun release() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }
}
