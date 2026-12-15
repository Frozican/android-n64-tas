package de.frozican.n64tas

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Renders movie playback to MP4 (H.264 + AAC) with MediaCodec/MediaMuxer.
 * Frames are captured from the core at 60 fps and scaled nearest-neighbor
 * to 960x720. Must run on a background thread; the core must not be used
 * concurrently (UI playback paused). Cancel via [cancelled].
 */
class VideoExporter(
    private val movie: Movie,
    private val outFile: File,
    private val onProgress: (done: Int, total: Int) -> Unit,
) {
    val cancelled = AtomicBoolean(false)

    companion object {
        const val OUT_W = 960
        const val OUT_H = 720
        const val FPS = 60
        const val AUDIO_RATE = 44100
    }

    fun export(): Boolean {
        val total = movie.inputs.size
        if (total == 0) return false
        val vFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, OUT_W, OUT_H).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar)
            setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        val vCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        vCodec.configure(vFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val aFormat = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_RATE, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        aCodec.configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)

        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var vTrack = -1; var aTrack = -1; var muxerStarted = false
        fun maybeStart() {
            if (!muxerStarted && vTrack >= 0 && aTrack >= 0) { muxer.start(); muxerStarted = true }
        }
        val pending = mutableListOf<Triple<Int, ByteArray, MediaCodec.BufferInfo>>()
        fun drain(codec: MediaCodec, isVideo: Boolean, end: Boolean) {
            val info = MediaCodec.BufferInfo()
            while (true) {
                val idx = codec.dequeueOutputBuffer(info, if (end) 10_000 else 0)
                when {
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val t = muxer.addTrack(codec.outputFormat)
                        if (isVideo) vTrack = t else aTrack = t
                        maybeStart()
                        if (muxerStarted) {
                            pending.forEach { (track, bytes, bi) ->
                                muxer.writeSampleData(track, ByteBuffer.wrap(bytes), bi)
                            }
                            pending.clear()
                        }
                    }
                    idx >= 0 -> {
                        val buf = codec.getOutputBuffer(idx)
                        if (buf != null && info.size > 0 &&
                            info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            buf.position(info.offset); buf.limit(info.offset + info.size)
                            val track = if (isVideo) vTrack else aTrack
                            if (muxerStarted && track >= 0) {
                                muxer.writeSampleData(track, buf, info)
                            } else if (track >= 0) {
                                val bytes = ByteArray(info.size); buf.get(bytes)
                                val bi = MediaCodec.BufferInfo().apply {
                                    set(0, info.size, info.presentationTimeUs, info.flags)
                                }
                                pending.add(Triple(track, bytes, bi))
                            }
                        }
                        codec.releaseOutputBuffer(idx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    }
                    else -> return
                }
            }
        }

        vCodec.start(); aCodec.start()
        try {
            val srcRate = Native.audioRate().takeIf { it > 0 } ?: 32040
            var audioPtsUs = 0L
            val resampler = Resampler(srcRate, AUDIO_RATE)
            for (f in 0 until total) {
                if (cancelled.get()) return false
                Native.runFrame(movie.buttons(f), movie.stickX(f), movie.stickY(f))
                val infoArr = Native.frameInfo(); val sw = infoArr[0]; val sh = infoArr[1]
                val pixels = Native.getFrame()
                val yuv = argbToI420(pixels, sw, sh)
                // queue video
                val vIdx = vCodec.dequeueInputBuffer(10_000)
                if (vIdx >= 0) {
                    val buf = vCodec.getInputBuffer(vIdx)!!
                    buf.clear(); buf.put(yuv)
                    vCodec.queueInputBuffer(vIdx, 0, yuv.size,
                        f * 1_000_000L / FPS, 0)
                }
                // queue audio (resampled to 44.1 kHz)
                val pcm = resampler.process(Native.getAudio())
                if (pcm.isNotEmpty()) {
                    var off = 0
                    while (off < pcm.size) {
                        val aIdx = aCodec.dequeueInputBuffer(10_000)
                        if (aIdx < 0) break
                        val buf = aCodec.getInputBuffer(aIdx)!!
                        val chunk = minOf(buf.capacity(), pcm.size - off)
                        buf.clear(); buf.put(pcm, off, chunk)
                        aCodec.queueInputBuffer(aIdx, 0, chunk, audioPtsUs, 0)
                        audioPtsUs += chunk / 4 * 1_000_000L / AUDIO_RATE // stereo s16 = 4 B/frame
                        off += chunk
                    }
                }
                drain(vCodec, true, false); drain(aCodec, false, false)
                if (f % 30 == 0 || f == total - 1) onProgress(f + 1, total)
            }
            // end of stream
            val vIdx = vCodec.dequeueInputBuffer(10_000)
            if (vIdx >= 0) vCodec.queueInputBuffer(vIdx, 0, 0,
                total * 1_000_000L / FPS, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            val aIdx = aCodec.dequeueInputBuffer(10_000)
            if (aIdx >= 0) aCodec.queueInputBuffer(aIdx, 0, 0,
                audioPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(vCodec, true, true); drain(aCodec, false, true)
            return muxerStarted && !cancelled.get()
        } finally {
            runCatching { vCodec.stop() }; vCodec.release()
            runCatching { aCodec.stop() }; aCodec.release()
            if (muxerStarted) runCatching { muxer.stop() }
            muxer.release()
        }
    }

    /** Scale ARGB source to OUT_W x OUT_H (nearest) and convert to I420. */
    private fun argbToI420(pixels: IntArray, sw: Int, sh: Int): ByteArray {
        val ySize = OUT_W * OUT_H
        val out = ByteArray(ySize * 3 / 2)
        if (sw <= 0 || sh <= 0 || pixels.size < sw * sh) return out
        for (y in 0 until OUT_H) {
            val sy = y * sh / OUT_H
            for (x in 0 until OUT_W) {
                val sx = x * sw / OUT_W
                val c = pixels[sy * sw + sx]
                val r = c shr 16 and 0xFF; val g = c shr 8 and 0xFF; val b = c and 0xFF
                val yy = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                out[y * OUT_W + x] = yy.coerceIn(0, 255).toByte()
                if (x % 2 == 0 && y % 2 == 0) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    val ci = ySize + (y / 2) * (OUT_W / 2) + x / 2
                    out[ci] = u.coerceIn(0, 255).toByte()
                    out[ci + ySize / 4] = v.coerceIn(0, 255).toByte()
                }
            }
        }
        return out
    }

    /** Linear stereo s16 resampler. */
    private class Resampler(private val srcRate: Int, private val dstRate: Int) {
        private var pos = 0.0
        private var prevL = 0; private var prevR = 0; private var havePrev = false
        fun process(input: ShortArray): ByteArray {
            if (input.isEmpty()) return ByteArray(0)
            val frames = input.size / 2
            val outFrames = ((frames - pos) * dstRate / srcRate).toInt().coerceAtLeast(0)
            val out = ByteArray(outFrames * 4)
            var o = 0
            while (o < outFrames) {
                val i = pos.toInt()
                val frac = pos - i
                fun sample(ch: Int): Int {
                    val a = if (i - 1 < 0) (if (havePrev) (if (ch == 0) prevL else prevR) else input[ch].toInt())
                            else input[(i - 1) * 2 + ch].toInt()
                    val b = if (i < frames) input[i * 2 + ch].toInt() else a
                    return (a + (b - a) * (frac + 1) / 2).toInt().coerceIn(-32768, 32767)
                }
                // simpler: interpolate between frame i-1..i shifted; good enough for export
                val l = sample(0); val r = sample(1)
                out[o * 4] = (l and 0xFF).toByte(); out[o * 4 + 1] = (l shr 8 and 0xFF).toByte()
                out[o * 4 + 2] = (r and 0xFF).toByte(); out[o * 4 + 3] = (r shr 8 and 0xFF).toByte()
                pos += srcRate.toDouble() / dstRate
                o++
            }
            pos -= frames
            if (frames > 0) {
                prevL = input[(frames - 1) * 2].toInt(); prevR = input[(frames - 1) * 2 + 1].toInt()
                havePrev = true
            }
            return out
        }
    }
}
