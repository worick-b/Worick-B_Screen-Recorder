package com.worickb.screenrecorder

import android.annotation.SuppressLint
import android.media.*
import android.media.projection.MediaProjection
import android.os.Build
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow
import kotlin.math.tanh

class AudioCaptureEngine(
    private val projection: MediaProjection,
    private val preferredMicDevice: AudioDeviceInfo?,
    private val onEncodedPacket: (trackIndex: Int, buffer: ByteBuffer, info: MediaCodec.BufferInfo) -> Unit,
    private val onFormatChanged: (isMicTrack: Boolean, format: MediaFormat) -> Int
) {
    private val sampleRate = 48000
    private val frameSamples = 1024
    @Volatile private var running = false
    private var workerThread: Thread? = null

    fun start() {
        running = true
        workerThread = Thread({ runCaptureLoop() }, "WorickAudioEngine").apply { start() }
    }

    fun stop() {
        running = false
        try { workerThread?.join(1500) } catch (_: Exception) {}
        workerThread = null
    }

    @SuppressLint("MissingPermission")
    private fun runCaptureLoop() {
        val cfg = RecorderService.config
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufSize = maxOf(minBuf * 2, frameSamples * 4)

        var micRec: AudioRecord? = null
        if (cfg.captureMicAudio) {
            micRec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize)
            if (preferredMicDevice != null) micRec.preferredDevice = preferredMicDevice
            if (micRec.state == AudioRecord.STATE_INITIALIZED) micRec.startRecording() else micRec = null
        }

        var gameRec: AudioRecord? = null
        if (cfg.captureGameAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pbCfg = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .build()
            val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
            gameRec = AudioRecord.Builder().setAudioFormat(fmt).setBufferSizeInBytes(bufSize).setAudioPlaybackCaptureConfig(pbCfg).build()
            if (gameRec.state == AudioRecord.STATE_INITIALIZED) gameRec.startRecording() else gameRec = null
        }

        if (micRec == null && gameRec == null) return

        val separate = cfg.separateAudioTracks && micRec != null && gameRec != null
        val encMain = createAacEncoder()
        val encMic = if (separate) createAacEncoder() else null
        var mainTrack = -1
        var micTrack = -1

        val micShort = ShortArray(frameSamples)
        val gameShort = ShortArray(frameSamples)
        val outShort = ShortArray(frameSamples)
        val info = MediaCodec.BufferInfo()
        val startNs = System.nanoTime()
        var totalSamples = 0L

        while (running) {
            val ptsUs = (startNs / 1000L) + (totalSamples * 1_000_000L / sampleRate)
            totalSamples += frameSamples

            val mRead = micRec?.read(micShort, 0, frameSamples) ?: 0
            val gRead = gameRec?.read(gameShort, 0, frameSamples) ?: 0

            val micGain = 10f.pow(RecorderService.config.micGainDb / 20f)
            val gameGain = 10f.pow(RecorderService.config.gameGainDb / 20f)

            if (separate) {
                for (i in 0 until frameSamples) {
                    val g = if (i < gRead) (gameShort[i] / 32768f) * gameGain else 0f
                    outShort[i] = (tanh(g) * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                }
                feedEncoder(encMain, outShort, ptsUs)
                mainTrack = drainEncoder(encMain, info, mainTrack, false)

                for (i in 0 until frameSamples) {
                    val m = if (i < mRead) (micShort[i] / 32768f) * micGain else 0f
                    outShort[i] = (tanh(m) * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                }
                feedEncoder(encMic!!, outShort, ptsUs)
                micTrack = drainEncoder(encMic, info, micTrack, true)
            } else {
                for (i in 0 until frameSamples) {
                    val g = if (i < gRead) (gameShort[i] / 32768f) * gameGain else 0f
                    val m = if (i < mRead) (micShort[i] / 32768f) * micGain else 0f
                    outShort[i] = (tanh(g + m) * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                }
                feedEncoder(encMain, outShort, ptsUs)
                mainTrack = drainEncoder(encMain, info, mainTrack, false)
            }
        }

        try { micRec?.stop(); micRec?.release() } catch (_: Exception) {}
        try { gameRec?.stop(); gameRec?.release() } catch (_: Exception) {}
        try { encMain.stop(); encMain.release() } catch (_: Exception) {}
        try { encMic?.stop(); encMic?.release() } catch (_: Exception) {}
    }

    private fun createAacEncoder(): MediaCodec {
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, frameSamples * 4)
        }
        return MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
    }

    private fun feedEncoder(codec: MediaCodec, pcm: ShortArray, ptsUs: Long) {
        val idx = codec.dequeueInputBuffer(5000)
        if (idx >= 0) {
            val buf = codec.getInputBuffer(idx) ?: return
            buf.clear()
            buf.order(ByteOrder.LITTLE_ENDIAN)
            for (s in pcm) buf.putShort(s)
            codec.queueInputBuffer(idx, 0, pcm.size * 2, ptsUs, 0)
        }
    }

    private fun drainEncoder(codec: MediaCodec, info: MediaCodec.BufferInfo, trackIdx: Int, isMic: Boolean): Int {
        var curTrack = trackIdx
        while (true) {
            val outIdx = codec.dequeueOutputBuffer(info, 0)
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (curTrack < 0) curTrack = onFormatChanged(isMic, codec.outputFormat)
            } else if (outIdx >= 0) {
                val outBuf = codec.getOutputBuffer(outIdx)
                if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && curTrack >= 0) {
                    onEncodedPacket(curTrack, outBuf, info)
                }
                codec.releaseOutputBuffer(outIdx, false)
            } else break
        }
        return curTrack
    }
}
