package com.nouman.dubvault.quick

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Media plumbing for Quick Mode, framework-only (MediaExtractor /
 * MediaCodec / MediaMuxer — no FFmpeg on the phone).
 *
 * Phase 10 rewrite — STREAMING, disk-backed, bounded memory:
 * the v0.2.0 version decoded the whole clip into one FloatArray and
 * then made several more full-size copies (mix buffer, gain buffer,
 * encoder byte buffer). On a real phone file that is exactly how an
 * app dies mid-"Extracting the audio…" with no error anywhere. Now:
 *  - duration is probed BEFORE decoding (extractor + retriever);
 *  - decoding streams PCM to FILES on disk in small blocks, downmixing
 *    and resampling to 16 kHz mono on the fly for VAD/ASR;
 *  - a hard frame cap aborts an over-limit clip mid-decode with a
 *    polite message instead of an OOM;
 *  - decoder output encoding (PCM16 / PCM float / PCM 8-bit) is read
 *    from the codec's output format, not assumed;
 *  - mixing and muxing process the files in blocks, so peak RAM stays
 *    in the low megabytes no matter the clip length.
 */
object MediaTools {

    class MediaException(message: String) : Exception(message)

    class VideoInfo(
        val durationSec: Double,
        val hasAudio: Boolean,
        val hasVideo: Boolean,
        val audioMime: String = "",
        val sampleRate: Int = 0,
        val channels: Int = 0
    )

    /** Disk-backed decoded audio: native-rate interleaved float PCM +
     *  a 16 kHz mono float copy for VAD/ASR. */
    class PcmFiles(
        val origFile: File,
        val monoFile: File,
        val sampleRate: Int,
        val channels: Int,
        val frames: Long
    ) {
        val durationSec: Double get() = frames.toDouble() / sampleRate
        val monoSamples: Long get() = if (monoFile.exists()) monoFile.length() / 4 else 0
    }

    class DecodedAudio(val sampleRate: Int, val channels: Int, val samples: FloatArray) {
        val frames: Int get() = samples.size / channels
        val durationSec: Double get() = frames.toDouble() / sampleRate
    }

    // ---------------------------------------------------------------- probe

    fun probe(context: Context, uri: Uri): VideoInfo {
        val ex = MediaExtractor()
        var hasAudio = false
        var hasVideo = false
        var audioMime = ""
        var sr = 0
        var ch = 0
        var durUs = 0L
        try {
            ex.setDataSource(context, uri, null)
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    hasAudio = true
                    audioMime = mime
                    if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sr = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                }
                if (mime.startsWith("video/")) hasVideo = true
                if (f.containsKey(MediaFormat.KEY_DURATION)) {
                    durUs = maxOf(durUs, f.getLong(MediaFormat.KEY_DURATION))
                }
            }
        } finally {
            ex.release()
        }
        var durationSec = durUs / 1_000_000.0
        if (durationSec <= 0) {
            // Some containers (esp. screen-record / collage exports) carry
            // no per-track duration — ask the retriever before giving up.
            val ret = MediaMetadataRetriever()
            try {
                ret.setDataSource(context, uri)
                val ms = ret.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                if (ms != null && ms > 0) durationSec = ms / 1000.0
            } catch (e: Exception) {
                // duration stays 0 = "unknown"; the decode frame cap is the guard
            } finally {
                try { ret.release() } catch (e: Exception) {}
            }
        }
        return VideoInfo(durationSec, hasAudio, hasVideo, audioMime, sr, ch)
    }

    // ---------------------------------------------------------------- decode (streaming)

    /** Streaming resampler (mono, linear interpolation) with carry state.
     *  Output positions are tracked across chunks; a position that falls
     *  in the last input sample is deferred to the next chunk (where it
     *  interpolates prev->first). Used only for the 16 kHz VAD/ASR
     *  analysis copy — the dub itself uses the untouched native file. */
    private class StreamResampler(private val fromSr: Int, private val toSr: Int) {
        private var prev = 0f
        private var havePrev = false
        private var nextOut = 0.0 // next output position, local to the incoming chunk, in [-1, step)

        fun process(input: FloatArray, out: MutableList<Float>) {
            if (input.isEmpty()) return
            if (fromSr == toSr) {
                for (v in input) out.add(v)
                prev = input[input.size - 1]; havePrev = true
                return
            }
            val step = fromSr.toDouble() / toSr
            var pos = nextOut
            while (pos < input.size - 1) {
                val i0 = kotlin.math.floor(pos).toInt()
                val frac = (pos - i0).toFloat()
                val a = if (i0 < 0) prev else input[i0]
                val b = if (i0 < 0) input[0] else input[i0 + 1]
                out.add(a + (b - a) * frac)
                pos += step
            }
            nextOut = pos - input.size
            prev = input[input.size - 1]; havePrev = true
        }
    }

    /**
     * Decode the first audio track to disk-backed PCM files.
     * Aborts with [MediaException] if the decoded length passes
     * [maxSeconds] (the probe's duration can be missing/wrong on odd
     * files — this cap is the real guard).
     */
    fun decodeToFiles(
        context: Context, uri: Uri, workDir: File, maxSeconds: Double,
        onProgressSec: (Double) -> Unit = {}
    ): PcmFiles {
        workDir.mkdirs()
        val origFile = File(workDir, "orig.pcm")
        val monoFile = File(workDir, "mono16k.pcm")
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(context, uri, null)
            var track = -1
            var inFormat: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) { track = i; inFormat = f; break }
            }
            if (track < 0 || inFormat == null) throw MediaException("That video has no audio track to dub.")
            ex.selectTrack(track)
            val mime = inFormat.getString(MediaFormat.KEY_MIME)!!
            codec = try {
                MediaCodec.createDecoderByType(mime)
            } catch (e: Exception) {
                throw MediaException("This phone has no decoder for the audio format ($mime).")
            }
            codec.configure(inFormat, null, null, 0)
            codec.start()
            var sampleRate = if (inFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            var channels = if (inFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            var encoding = android.media.AudioFormat.ENCODING_PCM_16BIT

            val resampler = StreamResampler(sampleRate, 16_000)
            val origOut = BufferedOutputStream(FileOutputStream(origFile), 256 * 1024)
            val monoOut = BufferedOutputStream(FileOutputStream(monoFile), 256 * 1024)
            var frames = 0L
            val maxFrames = (maxSeconds * sampleRate).toLong()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var stall = 0
            var lastReportSec = -1.0
            val floatBlock = FloatArray(8192)
            val byteBlock = ByteArray(8192 * 4)
            fun writeFloats(target: BufferedOutputStream, data: FloatArray, count: Int) {
                var off = 0
                while (off < count) {
                    val n = min(floatBlock.size, count - off)
                    for (j in 0 until n) {
                        val v = data[off + j]
                        val bits = java.lang.Float.floatToRawIntBits(v)
                        byteBlock[j * 4] = (bits and 0xFF).toByte()
                        byteBlock[j * 4 + 1] = ((bits shr 8) and 0xFF).toByte()
                        byteBlock[j * 4 + 2] = ((bits shr 16) and 0xFF).toByte()
                        byteBlock[j * 4 + 3] = ((bits shr 24) and 0xFF).toByte()
                    }
                    target.write(byteBlock, 0, n * 4)
                    off += n
                }
            }
            try {
                while (!outputDone) {
                    var progressed = false
                    if (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            progressed = true
                            val buf = codec.getInputBuffer(inIdx)!!
                            val size = ex.readSampleData(buf, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, size, ex.sampleTime, 0)
                                ex.advance()
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                    when {
                        outIdx >= 0 -> {
                            progressed = true
                            if (info.size > 0) {
                                val buf = codec.getOutputBuffer(outIdx)!!
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                val floats = pcmToFloat(buf, encoding)
                                writeFloats(origOut, floats, floats.size)
                                // downmix + resample on the fly -> mono file
                                val chNow = maxOf(1, channels)
                                val framesNow = floats.size / chNow
                                val mono = FloatArray(framesNow)
                                if (chNow == 1) {
                                    floats.copyInto(mono, 0, 0, framesNow)
                                } else {
                                    for (fr in 0 until framesNow) {
                                        var s = 0f
                                        val base = fr * chNow
                                        for (c in 0 until chNow) s += floats[base + c]
                                        mono[fr] = s / chNow
                                    }
                                }
                                val outList = ArrayList<Float>(mono.size + 16)
                                resampler.process(mono, outList)
                                if (outList.isNotEmpty()) {
                                    val arr = FloatArray(outList.size) { outList[it] }
                                    writeFloats(monoOut, arr, arr.size)
                                }
                                frames += framesNow
                                if (frames > maxFrames) {
                                    throw MediaException(
                                        "This clip is longer than the Quick Mode limit " +
                                        "(${maxSeconds.toInt()}s) — the phone stopped the decode " +
                                        "instead of running out of memory. Longer videos belong " +
                                        "to Forge Link (PC).")
                                }
                                val sec = frames.toDouble() / sampleRate
                                if (sec - lastReportSec >= 1.0) { lastReportSec = sec; onProgressSec(sec) }
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            progressed = true
                            val f = codec.outputFormat
                            if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            // "encoding" is the MediaFormat key for the PCM
                            // encoding (AudioFormat.ENCODING_*); MediaFormat
                            // exposes no KEY_ENCODING constant.
                            if (f.containsKey("encoding")) encoding = f.getInteger("encoding")
                        }
                    }
                    if (!progressed) {
                        stall++
                        if (stall > 800) throw MediaException(
                            "The phone's audio decoder stalled on this file — it may use an " +
                            "unusual codec. Try another clip, or use Forge Link (PC) for this one.")
                    } else stall = 0
                }
            } finally {
                origOut.close()
                monoOut.close()
            }
            if (frames == 0L) throw MediaException("No audio could be decoded from this video.")
            return PcmFiles(origFile, monoFile, sampleRate, maxOf(1, channels), frames)
        } finally {
            try { codec?.stop() } catch (e: Exception) {}
            try { codec?.release() } catch (e: Exception) {}
            ex.release()
        }
    }

    /** Convert one decoder output buffer to float PCM using the codec's
     *  declared encoding — v0.2.0 assumed PCM16, which is wrong on
     *  devices whose AAC decoder emits PCM float. */
    private fun pcmToFloat(buf: ByteBuffer, encoding: Int): FloatArray {
        val b = buf.duplicate().order(ByteOrder.nativeOrder())
        return when (encoding) {
            android.media.AudioFormat.ENCODING_PCM_FLOAT -> {
                val n = b.remaining() / 4
                FloatArray(n) { b.getFloat(it * 4) }
            }
            android.media.AudioFormat.ENCODING_PCM_8BIT -> {
                val n = b.remaining()
                FloatArray(n) { (b.get(it).toInt() and 0xFF - 128) / 128f }
            }
            else -> { // ENCODING_PCM_16BIT and anything else sane
                val n = b.remaining() / 2
                FloatArray(n) { b.getShort(it * 2) / 32768f }
            }
        }
    }

    // ---------------------------------------------------------------- file PCM helpers

    fun readMonoRange(monoFile: File, startSample: Long, count: Int): FloatArray {
        val out = FloatArray(count)
        RandomAccessFile(monoFile, "r").use { raf ->
            raf.seek(startSample * 4)
            val bytes = ByteArray(count * 4)
            var read = 0
            while (read < bytes.size) {
                val n = raf.read(bytes, read, bytes.size - read)
                if (n < 0) break
                read += n
            }
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            var i = 0
            while (i < count && (i + 1) * 4 <= read) { out[i] = bb.getFloat(i * 4); i++ }
        }
        return out
    }

    fun readBlock(raf: RandomAccessFile, frameStart: Long, frames: Int, channels: Int): FloatArray {
        val count = frames * channels
        val out = FloatArray(count)
        raf.seek(frameStart * channels * 4)
        val bytes = ByteArray(count * 4)
        var read = 0
        while (read < bytes.size) {
            val n = raf.read(bytes, read, bytes.size - read)
            if (n < 0) break
            read += n
        }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var i = 0
        while (i < count && (i + 1) * 4 <= read) { out[i] = bb.getFloat(i * 4); i++ }
        return out
    }

    fun writeBlock(raf: RandomAccessFile, frameStart: Long, data: FloatArray, channels: Int) {
        raf.seek(frameStart * channels * 4)
        val bytes = ByteArray(data.size * 4)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in data.indices) bb.putFloat(i * 4, data[i])
        raf.write(bytes)
    }

    fun copyFileStreaming(src: File, dst: File) {
        src.inputStream().use { input ->
            BufferedOutputStream(FileOutputStream(dst), 256 * 1024).use { out ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
        }
    }

    // ---------------------------------------------------------------- small-array helpers (segments only)

    /** Linear-interpolation resampler (mono), whole-array — used for
     *  TTS segment audio only (a few seconds at a time). */
    fun resampleMono(x: FloatArray, fromSr: Int, toSr: Int): FloatArray {
        if (fromSr == toSr) return x
        val outLen = (x.size.toDouble() * toSr / fromSr).toInt()
        val out = FloatArray(outLen)
        val step = fromSr.toDouble() / toSr
        for (i in 0 until outLen) {
            val pos = i * step
            val i0 = pos.toInt()
            val frac = (pos - i0).toFloat()
            val a = x[min(i0, x.size - 1)]
            val b = x[min(i0 + 1, x.size - 1)]
            out[i] = a + (b - a) * frac
        }
        return out
    }

    /**
     * WSOLA time-stretch (mono). rate > 1 shortens, rate < 1 lengthens.
     * Same algorithm as v0.2.0 (validated: within 0.2% of target at
     * rates 0.85–1.30). Applied per dubbed segment only.
     */
    fun wsola(x: FloatArray, rate: Double, sampleRate: Int): FloatArray {
        if (rate in 0.995..1.005 || x.isEmpty()) return x
        val win = (sampleRate * 0.020).toInt()
        val synHop = win / 2
        val anaHop = maxOf(1, (synHop * rate).roundToInt())
        val tol = win / 2
        val estLen = (x.size / rate).toInt() + win * 2
        val y = FloatArray(estLen + win)
        val wsum = FloatArray(y.size)
        val window = FloatArray(win) { (0.5 - 0.5 * kotlin.math.cos(2.0 * Math.PI * it / (win - 1))).toFloat() }
        var anaPos = 0
        var synPos = 0
        while (synPos + win < y.size && anaPos + win < x.size) {
            val lo = maxOf(0, anaPos - tol)
            val hi = min(x.size - win, anaPos + tol)
            if (hi <= lo) break
            var bestOff = anaPos.coerceIn(lo, hi)
            var bestCorr = Double.NEGATIVE_INFINITY
            var c = lo
            while (c <= hi) {
                var corr = 0.0
                val refBase = synPos
                var j = 0
                while (j < synHop) {
                    corr += y[refBase + j] * x[c + j]
                    j++
                }
                if (corr > bestCorr) { bestCorr = corr; bestOff = c }
                c += 4
            }
            var j = 0
            while (j < win) {
                val w = window[j]
                y[synPos + j] += x[bestOff + j] * w
                wsum[synPos + j] += w
                j++
            }
            anaPos = bestOff + anaHop
            synPos += synHop
            if (anaPos >= x.size - win) break
        }
        val outLen = min(y.size, synPos + win)
        val out = FloatArray(outLen)
        for (i in 0 until outLen) {
            out[i] = if (wsum[i] > 1e-6f) y[i] / wsum[i] else 0f
        }
        return out
    }

    // ---------------------------------------------------------------- mux (streaming)

    /**
     * Encode the mixed PCM FILE as AAC (read in blocks — never whole)
     * and mux it with the source video track (copied untouched).
     */
    fun muxFromFile(context: Context, srcUri: Uri, pcmFile: File, sampleRate: Int, channels: Int, totalFrames: Long, outFile: File) {
        val extractor = MediaExtractor()
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, srcUri, null)
            var videoTrack = -1
            var videoFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("video/")) { videoTrack = i; videoFormat = f; break }
            }
            require(videoTrack >= 0 && videoFormat != null) { "Source has no video track" }
            val muxVideoTrack = muxer.addTrack(videoFormat)

            val aacFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_AAC_PROFILE, 2)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(aacFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()

            var muxAudioTrack = -1
            var muxerStarted = false
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var framesFed = 0L
            val bytesPerFrame = 2 * channels
            val raf = RandomAccessFile(pcmFile, "r")

            fun drainEncoder(endOfStream: Boolean) {
                while (true) {
                    val outIdx = codec!!.dequeueOutputBuffer(info, if (endOfStream) 50_000 else 0)
                    when {
                        outIdx >= 0 -> {
                            val buf = codec.getOutputBuffer(outIdx)!!
                            if (info.size > 0 && muxerStarted) {
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                muxer.writeSampleData(muxAudioTrack, buf, info)
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (muxAudioTrack < 0) {
                                muxAudioTrack = muxer.addTrack(codec.outputFormat)
                                muxer.start()
                                muxerStarted = true
                            }
                        }
                        else -> return
                    }
                    if (outputDone) return
                }
            }

            val chunkFrames = 8192
            val floatBuf = FloatArray(chunkFrames * channels)
            val byteBuf = ByteArray(chunkFrames * channels * 2)
            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        if (framesFed >= totalFrames) {
                            codec.queueInputBuffer(inIdx, 0, 0, totalDurationUs(framesFed, sampleRate), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val want = min(chunkFrames.toLong(), totalFrames - framesFed).toInt()
                            val data = readBlock(raf, framesFed, want, channels)
                            val bb = ByteBuffer.wrap(byteBuf).order(ByteOrder.LITTLE_ENDIAN)
                            var nBytes = 0
                            for (s in data) {
                                val v = (s.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                                bb.putShort(nBytes, v); nBytes += 2
                            }
                            val n = min(buf.capacity(), nBytes)
                            buf.clear()
                            buf.put(byteBuf, 0, n)
                            val frames = n / bytesPerFrame
                            codec.queueInputBuffer(inIdx, 0, n, totalDurationUs(framesFed, sampleRate), 0)
                            framesFed += frames
                        }
                    }
                }
                drainEncoder(inputDone)
                if (inputDone && !outputDone) drainEncoder(true)
            }
            raf.close()
            check(muxerStarted && muxAudioTrack >= 0) { "AAC encoder never produced an output format" }

            extractor.selectTrack(videoTrack)
            extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            val vInfo = MediaCodec.BufferInfo()
            var vBufSize = if (videoFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE))
                videoFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 2_000_000
            var vBuf = ByteBuffer.allocate(vBufSize)
            while (true) {
                val read = try {
                    extractor.readSampleData(vBuf, 0)
                } catch (e: Exception) {
                    vBufSize *= 2
                    vBuf = ByteBuffer.allocate(vBufSize)
                    continue
                }
                if (read < 0) break
                vInfo.offset = 0
                vInfo.size = read
                vInfo.presentationTimeUs = extractor.sampleTime
                vInfo.flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                    MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                muxer.writeSampleData(muxVideoTrack, vBuf, vInfo)
                extractor.advance()
            }
        } finally {
            try { codec?.stop() } catch (e: Exception) {}
            try { codec?.release() } catch (e: Exception) {}
            try { muxer.stop() } catch (e: Exception) {}
            muxer.release()
            extractor.release()
        }
    }

    private fun totalDurationUs(frames: Long, sampleRate: Int): Long =
        frames * 1_000_000L / sampleRate
}
