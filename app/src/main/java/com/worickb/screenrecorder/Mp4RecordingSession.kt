package com.worickb.screenrecorder

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicBoolean

class Mp4RecordingSession(
    private val context: Context,
    private val projection: MediaProjection,
    private val outputPfd: ParcelFileDescriptor,
    private val onProjectionStopped: () -> Unit
) {
    private external fun nativeStart(fd: Int, width: Int, height: Int, fps: Int, bitrateBps: Int): Boolean
    private external fun nativeGetScreenTexId(): Int
    private external fun nativeGetCamTexId(): Int
    private external fun nativeRenderFrame(
        ptsNs: Long,
        screenMat: FloatArray,
        camMat: FloatArray,
        camEnabled: Boolean,
        camMirror: Boolean,
        camX: Float, camY: Float, camW: Float, camH: Float,
        camTiltX: Float, camTiltY: Float,
        camRotateDeg: Float, camZoom: Float, cornerRadius: Float
    )
    private external fun nativeStop()

    private val renderThread = HandlerThread("WorickNativeGLThread").apply { start() }
    private val renderHandler = Handler(renderThread.looper)

    private var virtualDisplay: VirtualDisplay? = null
    private var cameraHelper: CameraHelper? = null

    private var screenSt: SurfaceTexture? = null
    private var camSt: SurfaceTexture? = null
    private var screenSurface: Surface? = null
    private var camSurface: Surface? = null

    private val screenFrameReady = AtomicBoolean(false)
    private val camFrameReady = AtomicBoolean(false)
    private val screenMat = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val camMat = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }

    @Volatile private var running = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            onProjectionStopped()
        }
    }

    fun start(): Boolean {
        val cfg = RecorderService.config
        val (w, h, dpi) = computeVideoDimensions(cfg.resIndex)
        val fps = when (cfg.fpsIndex) { 0 -> 24; 2 -> 60; else -> 30 }
        val bitrate = (cfg.bitrateMbps * 1_000_000f).toInt()

        projection.registerCallback(projectionCallback, renderHandler)

        val initDone = AtomicBoolean(false)
        val initSuccess = AtomicBoolean(false)

        renderHandler.post {
            val ok = nativeStart(outputPfd.fd, w, h, fps, bitrate)
            if (ok) {
                nativeRenderFrame(
                    System.nanoTime(), screenMat, camMat,
                    false, false, 0f, 0f, 0.28f, 0.21f, 0f, 0f, 0f, 1f, 0.18f
                )
                val sTex = nativeGetScreenTexId()
                val cTex = nativeGetCamTexId()

                screenSt = SurfaceTexture(sTex).apply {
                    setDefaultBufferSize(w, h)
                    setOnFrameAvailableListener({ screenFrameReady.set(true) }, renderHandler)
                }
                camSt = SurfaceTexture(cTex).apply {
                    setDefaultBufferSize(640, 480)
                    setOnFrameAvailableListener({ camFrameReady.set(true) }, renderHandler)
                }
                screenSurface = Surface(screenSt)
                camSurface = Surface(camSt)

                virtualDisplay = projection.createVirtualDisplay(
                    "WorickScreen", w, h, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    screenSurface, null, renderHandler
                )

                val hasCamPerm = context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                if (cfg.camEnabled && hasCamPerm && camSurface != null) {
                    cameraHelper = CameraHelper(context).apply {
                        start(cfg.camFacing == 0, cfg.camLockAEAF, camSurface!!)
                    }
                }
                initSuccess.set(true)
            }
            initDone.set(true)
        }

        val deadline = System.currentTimeMillis() + 2500L
        while (!initDone.get() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }

        if (!initSuccess.get()) {
            stop()
            return false
        }

        running = true
        scheduleRenderLoop(w, h, fps)
        return true
    }

    private fun scheduleRenderLoop(w: Int, h: Int, fps: Int) {
        val delayMs = (1000L / fps).coerceAtLeast(8L)
        renderHandler.postDelayed(object : Runnable {
            override fun run() {
                if (!running) return
                if (screenFrameReady.getAndSet(false)) {
                    try {
                        screenSt?.updateTexImage()
                        screenSt?.getTransformMatrix(screenMat)
                    } catch (_: Exception) {}
                }
                val cfg = RecorderService.config
                val camActive = cfg.camEnabled && cameraHelper != null
                if (camActive && camFrameReady.getAndSet(false)) {
                    try {
                        camSt?.updateTexImage()
                        camSt?.getTransformMatrix(camMat)
                    } catch (_: Exception) {}
                }

                val aspect = w.toFloat() / h.toFloat()
                val camW = cfg.camScale
                val camH = cfg.camScale * aspect * 0.75f

                nativeRenderFrame(
                    System.nanoTime(), screenMat, camMat,
                    camActive, cfg.camMirror,
                    cfg.camX, cfg.camY, camW, camH,
                    cfg.camTiltX, cfg.camTiltY,
                    cfg.camRotateDeg, cfg.camZoom, cfg.camRoundness
                )
                renderHandler.postDelayed(this, delayMs)
            }
        }, delayMs)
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

    fun stop() {
        running = false
        try { projection.unregisterCallback(projectionCallback) } catch (_: Exception) {}
        cameraHelper?.stop()
        cameraHelper = null
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null

        val stopDone = AtomicBoolean(false)
        renderHandler.post {
            try { screenSurface?.release() } catch (_: Exception) {}
            try { camSurface?.release() } catch (_: Exception) {}
            try { screenSt?.release() } catch (_: Exception) {}
            try { camSt?.release() } catch (_: Exception) {}
            nativeStop()
            stopDone.set(true)
        }
        val deadline = System.currentTimeMillis() + 2000L
        while (!stopDone.get() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        renderThread.quitSafely()
        try { outputPfd.close() } catch (_: Exception) {}
        try { projection.stop() } catch (_: Exception) {}
    }
}
