package com.nouman.dubvault.quick

import android.content.Context
import android.net.Uri
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.io.FileOutputStream

/**
 * FFmpeg-backed media handling for Quick Mode (Phase 11).
 *
 * Why this exists: v0.2.0/v0.3.0 extracted audio with the phone's
 * MediaExtractor/MediaCodec. On the owner's phone a social-download
 * MP4 killed the whole app process at "Extracting the audio…" — no
 * exception, no error card, i.e. a native-level death inside the
 * device codec stack (or an LMK kill the codec churn provoked).
 * Patching MediaCodec usage could not fix a crash that happens
 * below the JVM, so extraction and muxing moved to FFmpeg — the
 * maintained fork `dev.ffmpegkit-maintained:ffmpeg-kit-full`
 * (drop-in continuation of the retired arthenica FFmpegKit; same
 * `com.arthenica.ffmpegkit` API, LGPL, SDK 35, 16 KB pages) —
 * whose software decoders handle the odd files social apps produce
 * (HEVC/AV1 video, Opus-in-MP4, VFR, 96 kHz audio, giant metadata)
 * without touching the device codec stack at all.
 *
 * Everything here runs inside the :dub process (see
 * QuickDubService), so even a native FFmpeg death cannot take the
 * UI down — the UI notices the stale heartbeat and offers Resume.
 */
object FfmpegMedia {

    class FfmpegException(message: String, val logTail: String = "") : Exception(message)

    /** True if the FFmpeg native library loads at all on this device
     *  (it ships arm64-v8a + x86_64; on anything else the caller
     *  falls back to the legacy MediaCodec path, still inside the
     *  :dub process where a death is survivable). */
    fun available(): Boolean = try {
        FFmpegKit.listSessions()
        true
    } catch (t: Throwable) {
        false
    }

    /** Copy a picked content URI to a plain cache file FFmpeg can
     *  open. Streamed in 256 KB blocks — never whole-file in RAM. */
    fun copyUriToFile(context: Context, uri: Uri, dest: File): File {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, dest.name + ".part")
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(tmp).use { out -> input.copyTo(out, 256 * 1024) }
        } ?: throw FfmpegException("Could not open the picked video.")
        if (tmp.length() == 0L) {
            tmp.delete()
            throw FfmpegException("The picked video came through empty.")
        }
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) throw FfmpegException("Could not stage the video for processing.")
        return dest
    }

    fun probe(file: File): ExtractLogic.Probe {
        val session = try {
            FFprobeKit.getMediaInformation(file.absolutePath, 10_000)
        } catch (t: Throwable) {
            throw FfmpegException("FFprobe could not start: ${t.message}")
        }
        val mi = session.mediaInformation
            ?: throw FfmpegException(
                "FFprobe could not read this file.",
                tailOf(session.output ?: ""))
        var hasAudio = false
        var hasVideo = false
        var audioCodec = ""
        var videoCodec = ""
        var sampleRate = 0
        var channels = 0
        for (s in mi.streams ?: emptyList()) {
            when (s.type) {
                "audio" -> {
                    hasAudio = true
                    audioCodec = s.codec ?: ""
                    sampleRate = s.sampleRate?.toIntOrNull() ?: 0
                    channels = s.getNumberProperty("channels")?.toInt()
                        ?: when (s.channelLayout) {
                            "mono" -> 1
                            "stereo" -> 2
                            else -> 0
                        }
                }
                "video" -> {
                    // FFmpeg lists attached pictures (cover art) as
                    // video streams too — they are not the movie.
                    val disposition = try { s.getProperty("disposition") } catch (e: Exception) { null }
                    val attached = disposition?.optInt("attached_pic", 0) ?: 0
                    if (attached == 0) {
                        hasVideo = true
                        videoCodec = s.codec ?: ""
                    }
                }
            }
        }
        val duration = mi.duration?.toDoubleOrNull() ?: 0.0
        return ExtractLogic.Probe(duration, hasAudio, hasVideo, audioCodec, videoCodec, sampleRate, channels)
    }

    /**
     * Extract both PCM files (native-rate + mono 16 kHz) via
     * [ExtractLogic.extractArgs]. Returns PcmFiles in the exact
     * shape the rest of the pipeline already consumes.
     */
    fun extract(file: File, workDir: File, probe: ExtractLogic.Probe, maxSec: Double): MediaTools.PcmFiles {
        workDir.mkdirs()
        val origPcm = File(workDir, "orig.pcm")
        val monoPcm = File(workDir, "mono16k.pcm")
        val args = ExtractLogic.extractArgs(
            file.absolutePath, origPcm.absolutePath, monoPcm.absolutePath, maxSec)
        val session = try {
            FFmpegKit.executeWithArguments(args)
        } catch (t: Throwable) {
            throw FfmpegException("The audio extractor could not start: ${t.message}")
        }
        val rc = session.returnCode
        if (rc == null || !ReturnCode.isSuccess(rc)) {
            throw FfmpegException(
                "FFmpeg could not extract audio from this file (code ${rc?.value ?: "?"}).",
                tailOf(session.output ?: session.failStackTrace ?: ""))
        }
        val sr = if (probe.sampleRate > 0) probe.sampleRate else 44100
        val ch = if (probe.channels > 0) probe.channels else 2
        if (!origPcm.exists() || origPcm.length() == 0L) {
            throw FfmpegException("No audio could be decoded from this video.")
        }
        val frames = origPcm.length() / (4L * ch)
        if (frames == 0L) throw FfmpegException("No audio could be decoded from this video.")
        if (!monoPcm.exists() || monoPcm.length() == 0L) {
            throw FfmpegException("The analysis copy of the audio came out empty.")
        }
        return MediaTools.PcmFiles(origPcm, monoPcm, sr, ch, frames)
    }

    /**
     * Find the silence intervals in the mono analysis copy via
     * FFmpeg's `silencedetect` filter (Phase 13 — replaces the
     * sherpa-onnx Silero VAD, whose constructor killed the :dub
     * process on the owner's phone). Returns (startSec, endSec)
     * pairs; a silence still open at end-of-stream comes back with
     * end = +∞ and [SpeechChunks] clips it. FFmpeg writes the
     * filter's lines to its log, which FFmpegKit exposes as the
     * session output.
     */
    fun detectSilences(monoFile: File): List<Pair<Double, Double>> {
        val args = ExtractLogic.silenceDetectArgs(monoFile.absolutePath)
        val session = try {
            FFmpegKit.executeWithArguments(args)
        } catch (t: Throwable) {
            throw FfmpegException("The speech finder could not start: ${t.message}")
        }
        val rc = session.returnCode
        if (rc == null || !ReturnCode.isSuccess(rc)) {
            throw FfmpegException(
                "FFmpeg could not scan this audio for speech (code ${rc?.value ?: "?"}).",
                tailOf(session.output ?: session.failStackTrace ?: ""))
        }
        return SilenceParse.parse(session.output ?: "")
    }

    /** Mux the mixed PCM over a stream-copied video track. */
    fun mux(videoFile: File, mixedPcm: File, sampleRate: Int, channels: Int, outFile: File) {
        val args = ExtractLogic.muxArgs(
            videoFile.absolutePath, mixedPcm.absolutePath, sampleRate, channels, outFile.absolutePath)
        val session = try {
            FFmpegKit.executeWithArguments(args)
        } catch (t: Throwable) {
            throw FfmpegException("The video builder could not start: ${t.message}")
        }
        val rc = session.returnCode
        if (rc == null || !ReturnCode.isSuccess(rc) || !outFile.exists() || outFile.length() == 0L) {
            throw FfmpegException(
                "FFmpeg could not build the finished video (code ${rc?.value ?: "?"}).",
                tailOf(session.output ?: session.failStackTrace ?: ""))
        }
    }

    /** Last ~1500 chars of an FFmpeg log — the part that names the
     *  actual problem, small enough for an error card / state file. */
    fun tailOf(text: String, max: Int = 1500): String =
        if (text.length <= max) text.trim() else text.takeLast(max).trim()
}
