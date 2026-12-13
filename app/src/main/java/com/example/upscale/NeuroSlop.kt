package com.example.upscale

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.*
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * «Нейрослоп»: пишем крошечное видео 15 fps, а потом каждый кадр дорисовывает нейросеть.
 * mode 1: 240p → 480p лёгкой моделью, mode 2: 120p → 240p тяжёлой.
 */
class NeuroSlop(private val activity: Activity, private val mode: Int, private val rotation: Int,
    private val microphone: MediaRecorder?) {
    val width = if (mode == 1) 240 else 120
    val height = if (mode == 1) 426 else 214
    val limit = if (mode == 1) 20 else 10
    private val model = if (mode == 1) "general-dn50.onnx" else "nomosweb.onnx"

    private val dir = File(activity.cacheDir, "slop/${System.currentTimeMillis()}").apply { mkdirs() }
    private val sound = File(dir, "sound.m4a")
    private val writer = Executors.newSingleThreadExecutor()
    private var count = 0

    fun start() {
        microphone?.apply {
            setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setAudioEncodingBitRate(128_000)
            setAudioSamplingRate(48_000)
            setOutputFile(sound.absolutePath)
            prepare()
            start()
        }
    }

    /** Из потока GlPipe. */
    fun add(frame: Bitmap) {
        val index = count++
        writer.execute {
            File(dir, "$index.jpg").outputStream().use { frame.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            frame.recycle()
        }
    }

    /** Конец записи: обработка встаёт в общую очередь. */
    fun finish() {
        var audio = false
        microphone?.let {
            audio = try { it.stop(); true } catch (e: RuntimeException) { false }
            it.release()
        }
        writer.shutdown()
        writer.awaitTermination(3, TimeUnit.SECONDS)
        val frames = count
        if (frames == 0) { dir.deleteRecursively(); return }
        Processor.background(activity, "Нейрослоп не получился") { upscaler, progress ->
            try {
                val started = System.currentTimeMillis()
                val uri = encode(upscaler, frames, audio) { done ->
                    val left = (System.currentTimeMillis() - started) / done * (frames - done) / 1000
                    progress(done * 100 / frames, "Нейрослоп: кадр $done из $frames, ещё ~${left / 60}:${"%02d".format(left % 60)}")
                }
                uri to "Нейрослоп готов за ${(System.currentTimeMillis() - started) / 1000} с · ${upscaler.used}"
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    private fun encode(upscaler: Upscaler, frames: Int, audio: Boolean, step: (Int) -> Unit): Uri {
        val outWidth = width * 2
        val outHeight = if (mode == 1) 854 else 428
        val out = VideoFile(activity, "_AISLOP")
        var ok = false
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val muxer = MediaMuxer(out.file.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val extractor = MediaExtractor()
        try {
            codec.configure(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outWidth, outHeight).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, if (mode == 1) 3_000_000 else 1_200_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer.setOrientationHint(rotation)
            var soundFormat: MediaFormat? = null
            if (audio) {
                extractor.setDataSource(sound.absolutePath)
                if (extractor.trackCount > 0) {
                    soundFormat = extractor.getTrackFormat(0)
                    extractor.selectTrack(0)
                }
            }
            var videoTrack = -1
            var soundTrack = -1
            val info = MediaCodec.BufferInfo()

            fun drain(untilEnd: Boolean) {
                while (true) {
                    val i = codec.dequeueOutputBuffer(info, if (untilEnd) 100_000 else 0)
                    if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        videoTrack = muxer.addTrack(codec.outputFormat)
                        soundFormat?.let { soundTrack = muxer.addTrack(it) }
                        muxer.start()
                    } else if (i >= 0) {
                        val data = codec.getOutputBuffer(i)!!
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            muxer.writeSampleData(videoTrack, data, info)
                        }
                        codec.releaseOutputBuffer(i, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    } else if (!untilEnd) return
                }
            }

            fun input(): Int {
                while (true) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) return i
                    drain(false)
                }
            }

            val pixels = IntArray(outWidth * outHeight)
            for (n in 0 until frames) {
                val small = BitmapFactory.decodeFile(File(dir, "$n.jpg").absolutePath) ?: continue
                val big = upscaler.run(small, model) {}
                val frame = Bitmap.createScaledBitmap(big, outWidth, outHeight, true)
                frame.getPixels(pixels, 0, outWidth, 0, 0, outWidth, outHeight)
                val i = input()
                write(codec.getInputImage(i)!!, pixels, outWidth, outHeight)
                codec.queueInputBuffer(i, 0, outWidth * outHeight * 3 / 2, n * 1_000_000L / FPS, 0)
                if (frame !== big) frame.recycle()
                big.recycle()
                small.recycle()
                drain(false)
                step(n + 1)
            }
            codec.queueInputBuffer(input(), 0, 0, frames * 1_000_000L / FPS, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(true)
            if (soundTrack >= 0) {
                val buffer = ByteBuffer.allocate(256 * 1024)
                val end = frames * 1_000_000L / FPS
                while (true) {
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0 || extractor.sampleTime > end) break
                    info.set(0, size, extractor.sampleTime, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    muxer.writeSampleData(soundTrack, buffer, info)
                    extractor.advance()
                }
            }
            muxer.stop()
            ok = true
        } finally {
            extractor.release()
            codec.release()
            try { muxer.release() } catch (_: Exception) {}
            out.finish(ok)
        }
        return out.uri
    }

    /** ARGB → YUV 4:2:0 (BT.601, ограниченный диапазон). */
    private fun write(image: Image, pixels: IntArray, w: Int, h: Int) {
        val (py, pu, pv) = image.planes
        for (j in 0 until h) for (i in 0 until w) {
            val p = pixels[j * w + i]
            val r = p shr 16 and 255
            val g = p shr 8 and 255
            val b = p and 255
            py.buffer.put(j * py.rowStride + i * py.pixelStride, (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte())
            if (i % 2 == 0 && j % 2 == 0) {
                pu.buffer.put(j / 2 * pu.rowStride + i / 2 * pu.pixelStride, (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).toByte())
                pv.buffer.put(j / 2 * pv.rowStride + i / 2 * pv.pixelStride, (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).toByte())
            }
        }
    }

    companion object { const val FPS = 15 }
}
