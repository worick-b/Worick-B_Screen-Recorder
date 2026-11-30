package com.worickb.screenrecorder

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.MotionEvent
import android.widget.Toast
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class MainActivity : Activity() {

    companion object {
        init { System.loadLibrary("worickrecorder") }
        const val REQ_PERMISSIONS = 1001
        const val REQ_MEDIA_PROJECTION = 1002
        const val REQ_OVERLAY = 1003
    }

    private lateinit var glView: GLSurfaceView

    external fun nativeInit(density: Float)
    external fun nativeResize(w: Int, h: Int)
    external fun nativeRender()
    external fun nativeTouch(action: Int, x: Float, y: Float)
    external fun nativeSetState(recording: Boolean, streamingPc: Boolean)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestAppPermissions()

        val density = resources.displayMetrics.density
        glView = object : GLSurfaceView(this) {
            override fun onTouchEvent(event: MotionEvent): Boolean {
                val action = event.actionMasked
                val x = event.x
                val y = event.y
                queueEvent { nativeTouch(action, x, y) }
                return true
            }
        }.apply {
            setEGLContextClientVersion(3)
            preserveEGLContextOnPause = true
            setRenderer(object : GLSurfaceView.Renderer {
                override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
                    nativeInit(density)
                    nativeSetState(RecorderService.isRecording, RecorderService.isStreamingPc)
                }
                override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
                    nativeResize(width, height)
                }
                override fun onDrawFrame(gl: GL10?) {
                    nativeRender()
                }
            })
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }

        setContentView(glView)
        RecorderService.stateListener = { rec, stream ->
            glView.queueEvent { nativeSetState(rec, stream) }
        }
    }

    override fun onResume() {
        super.onResume()
        glView.onResume()
        glView.queueEvent { nativeSetState(RecorderService.isRecording, RecorderService.isStreamingPc) }
    }

    override fun onPause() {
        glView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        RecorderService.stateListener = null
        super.onDestroy()
    }

    private fun requestAppPermissions() {
        val perms = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_PERMISSIONS)
    }

    private fun requestScreenCapture() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION)
    }

    @Suppress("unused")
    fun applyNativeConfig(
        resIndex: Int, fpsIndex: Int, bitrateMbps: Float,
        separateAudioTracks: Boolean, floatingBubble: Boolean,
        camEnabled: Boolean, camFacing: Int, micSourceIndex: Int,
        camLockAEAF: Boolean, camMirror: Boolean,
        camX: Float, camY: Float, camScale: Float,
        camTiltX: Float, camTiltY: Float, camRotateDeg: Float, camZoom: Float,
        camRoundnessPct: Int, captureGameAudio: Boolean, captureMicAudio: Boolean,
        eqEnabled: Boolean, gameGainDb: Float, micGainDb: Float, noiseGateDb: Float,
        lowMidGainDb: Float, presenceGainDb: Float, airGainDb: Float,
        pcLinkMode: Int, pcPort: Int
    ) {
        RecorderService.config = RecorderService.Config(
            resIndex, fpsIndex, bitrateMbps, separateAudioTracks, floatingBubble,
            camEnabled, camFacing, micSourceIndex, camLockAEAF, camMirror,
            camX, camY, camScale, camTiltX, camTiltY, camRotateDeg, camZoom,
            camRoundnessPct / 100f, captureGameAudio, captureMicAudio,
            eqEnabled, gameGainDb, micGainDb, noiseGateDb,
            lowMidGainDb, presenceGainDb, airGainDb, pcLinkMode, pcPort
        )
    }

    @Suppress("unused")
    fun toggleRecordingFromNative() {
        runOnUiThread {
            if (RecorderService.isRecording) {
                startService(Intent(this, RecorderService::class.java).apply { action = RecorderService.ACTION_STOP_RECORD })
            } else {
                if (RecorderService.config.floatingBubble && !Settings.canDrawOverlays(this)) {
                    startActivityForResult(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")), REQ_OVERLAY)
                    Toast.makeText(this, "Permita a sobreposição para a Bolinha Flutuante!", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                requestScreenCapture()
            }
        }
    }

    @Suppress("unused")
    fun saveInstantReplayFromNative() {
        runOnUiThread {
            startService(Intent(this, RecorderService::class.java).apply { action = RecorderService.ACTION_SAVE_REPLAY })
            Toast.makeText(this, "Replay instantâneo solicitado!", Toast.LENGTH_SHORT).show()
        }
    }

    @Suppress("unused")
    fun togglePcWebcamFromNative() {
        runOnUiThread {
            val act = if (RecorderService.isStreamingPc) RecorderService.ACTION_STOP_PC_WEBCAM else RecorderService.ACTION_START_PC_WEBCAM
            val svcIntent = Intent(this, RecorderService::class.java).apply { action = act }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svcIntent) else startService(svcIntent)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_OVERLAY) {
            if (Settings.canDrawOverlays(this)) requestScreenCapture()
            else Toast.makeText(this, "Sobreposição negada.", Toast.LENGTH_LONG).show()
        } else if (requestCode == REQ_MEDIA_PROJECTION && resultCode == RESULT_OK && data != null) {
            val startIntent = Intent(this, RecorderService::class.java).apply {
                action = RecorderService.ACTION_START_RECORD
                putExtra(RecorderService.EXTRA_RESULT_CODE, resultCode)
                putExtra(RecorderService.EXTRA_RESULT_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(startIntent) else startService(startIntent)
        }
    }
}
