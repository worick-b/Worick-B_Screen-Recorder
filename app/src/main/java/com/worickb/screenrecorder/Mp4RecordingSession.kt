package com.worickb.screenrecorder

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.*
import android.media.projection.MediaProjection
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import java.io.File
import java.nio.ByteBuffer

class Mp4RecordingSession(
    private val context: Context,
    private val projection: MediaProjection,
    private val outputFile: File,
    private val preferredMic: AudioDeviceInfo?
) {
    private var videoCodec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var compositor: GlVideoCompositor? = null
    private var cameraHelper: CameraHelper? = null
    private var audioEngine: AudioCaptureEngine? = null

    private val muxerLock = Any()
    private var videoTrack = -1
    private var expectedAudioTracks = 0
    private var addedAudioTracks = 0
    @Volatile private var muxerStarted = false
    @Volatile private var running = false
    private var drainThread: Thread? = null

    fun start() {
        val cfg = RecorderService.config
        val (w, h, dpi) = computeVideoDimensions(cfg.resIndex)
        val fps = when (cfg.fpsIndex) { 0 -> 24; 2 -> 60; else -> 30 }
        val bitrate = (cfg.bitrateMbps * 1_000_000f).toInt()

        expectedAudioTracks = when {
            cfg.captureGameAudio && cfg.captureMicAudio && cfg.separateAudioTracks -> 2
            cfg.captureGameAudio || cfg.captureMicAudio -> 1
            else -> 0
        }

        muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        val vFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        videoCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(vFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        val inputSurface: Surface = videoCodec!!.createInputSurface()
        videoCodec!!.start()

        running = true
        drainThread = Thread({ drainVideoLoop() }, "WorickVideoDrain").apply { start() }

        compositor = GlVideoCompositor(w, h, inputSurface).also { comp ->
            comp.start { screenSurf, camSurf ->
                virtualDisplay = projection.createVirtualDisplay(
                    "WorickScreen", w, h, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    screenSurf, null, comp.handler
                )
                if (cfg.camEnabled) {
                    cameraHelper = CameraHelper(context).apply {
                        start(cfg.camFacing == 0, cfg.camLockAEAF, camSurf)
                    }
                }
            }
        }

        if (expectedAudioTracks > 0) {
            audioEngine = AudioCaptureEngine(
                projection = projection,
                preferredMicDevice = preferredMic,
                onEncodedPacket = { track, buf, info -> writeSampleSafe(track, buf, info) },
                onFormatChanged = { _, fmt -> addTrackAndMaybeStart(fmt, isVideo = false) }
            ).apply { start() }
        }
    }

    private fun computeVideoDimensions(resIndex: Int): Triple<Int, Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        val rawW = dm.widthPixels
        val rawH = dm.heightPixels
        val isPortrait = rawH >= rawW
        val targetShort = when (resIndex) {
            0 -> 480
            1 -> 720
            2 -> 1080
            else -> minOf(rawW, rawH)
        }
        val scale = targetShort.toFloat() / minOf(rawW, rawH).toFloat()
        var w = ((rawW * scale).toInt() / 16) * 16
        var h = ((rawH * scale).toInt() / 16) * 16
        if (w < 16) w = if (isPortrait) 720 else 1280
        if (h < 16) h = if (isPortrait) 1280 else 720
        return Triple(w, h, dm.densityDpi)
    }

    private fun addTrackAndMaybeStart(format: MediaFormat, isVideo: Boolean): Int {
        synchronized(muxerLock) {
            val m = muxer ?: return -1
            val idx = m.addTrack(format)
            if (isVideo) videoTrack = idx else addedAudioTracks++
            if (!muxerStarted && videoTrack >= 0 && addedAudioTracks >= expectedAudioTracks) {
                m.start()
                muxerStarted = true
            }
            return idx
        }
    }

    private fun writeSampleSafe(track: Int, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        synchronized(muxerLock) {
            if (muxerStarted && track >= 0) {
                muxer?.writeSampleData(track, buf, info)
            }
        }
    }

    private fun drainVideoLoop() {
        val codec = videoCodec ?: return
        val info = MediaCodec.BufferInfo()
        while (running) {
            val outIdx = codec.dequeueOutputBuffer(info, 10_000)
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                addTrackAndMaybeStart(codec.outputFormat, isVideo = true)
            } else if (outIdx >= 0) {
                val outBuf = codec.getOutputBuffer(outIdx)
                if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    writeSampleSafe(videoTrack, outBuf, info)
                }
                codec.releaseOutputBuffer(outIdx, false)
            }
        }
    }

    fun stop() {
        running = false
        try { drainThread?.join(1500) } catch (_: Exception) {}
        audioEngine?.stop()
        cameraHelper?.stop()
        compositor?.release()
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { videoCodec?.stop(); videoCodec?.release() } catch (_: Exception) {}
        synchronized(muxerLock) {
            if (muxerStarted) {
                try { muxer?.stop() } catch (_: Exception) {}
            }
            try { muxer?.release() } catch (_: Exception) {}
            muxer = null
            muxerStarted = false
        }
        try { projection.stop() } catch (_: Exception) {}
    }
}
