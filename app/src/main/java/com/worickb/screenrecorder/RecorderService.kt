package com.worickb.screenrecorder

import android.Manifest
import android.app.*
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.view.*
import android.widget.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

class RecorderService : Service() {

    data class Config(
        val resIndex: Int = 1, val fpsIndex: Int = 1, val bitrateMbps: Float = 4.0f,
        val separateAudioTracks: Boolean = true, val floatingBubble: Boolean = true,
        val camEnabled: Boolean = true, val camFacing: Int = 1, val micSourceIndex: Int = 1,
        val camLockAEAF: Boolean = true, val camMirror: Boolean = false,
        val camX: Float = 0.03f, val camY: Float = 0.05f, val camScale: Float = 0.28f,
        val camTiltX: Float = 0.0f, val camTiltY: Float = 0.0f,
        val camRotateDeg: Float = 0.0f, val camZoom: Float = 1.0f, val camRoundness: Float = 0.18f,
        val captureGameAudio: Boolean = true, val captureMicAudio: Boolean = true,
        val eqEnabled: Boolean = true, val gameGainDb: Float = 0.0f, val micGainDb: Float = 0.0f,
        val noiseGateDb: Float = -48.0f, val lowMidGainDb: Float = 2.0f,
        val presenceGainDb: Float = 3.5f, val airGainDb: Float = 2.0f,
        val pcLinkMode: Int = 0, val pcPort: Int = 5555
    )

    companion object {
        const val CHANNEL_ID = "worick_recorder_ch"
        const val NOTIF_ID = 7701
        const val ACTION_START_RECORD = "START_RECORD"
        const val ACTION_STOP_RECORD = "STOP_RECORD"
        const val ACTION_SAVE_REPLAY = "SAVE_REPLAY"
        const val ACTION_START_PC_WEBCAM = "START_PC_WEBCAM"
        const val ACTION_STOP_PC_WEBCAM = "STOP_PC_WEBCAM"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        @Volatile var isRecording: Boolean = false
        @Volatile var isStreamingPc: Boolean = false
        @Volatile var config: Config = Config()
        @Volatile var stateListener: ((Boolean, Boolean) -> Unit)? = null

        private fun notifyStateChanged() { stateListener?.invoke(isRecording, isStreamingPc) }
    }

    private var windowManager: WindowManager? = null
    private var bubbleView: View? = null
    private var bubbleExpanded = false
    private var recordingSession: Mp4RecordingSession? = null
    private var currentVideoUri: Uri? = null
    private var webcamServer: PcWebcamServer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Worick Recorder", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun startForegroundProjectionOnly(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun startForegroundCameraOnly(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_RECORD -> {
                if (isRecording) return START_NOT_STICKY
                val resCode = intent.getIntExtra(EXTRA_RESULT_CODE, -1)
                val resData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resData == null) return START_NOT_STICKY

                startForegroundProjectionOnly(buildNotification("Gravando tela (${getResolutionLabel()})..."))

                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val projection = mpm.getMediaProjection(resCode, resData) ?: run {
                    stopSelf()
                    return START_NOT_STICKY
                }

                val (pfd, uri, displayName) = createOutputVideoPfd() ?: run {
                    projection.stop()
                    stopSelf()
                    return START_NOT_STICKY
                }
                currentVideoUri = uri

                val session = Mp4RecordingSession(this, projection, pfd) {
                    Handler(Looper.getMainLooper()).post { stopRecordingCleanup(false) }
                }

                if (!session.start()) {
                    pfd.close()
                    projection.stop()
                    Toast.makeText(this, "Falha ao iniciar AMediaCodec GPU.", Toast.LENGTH_LONG).show()
                    stopSelf()
                    return START_NOT_STICKY
                }

                recordingSession = session
                isRecording = true
                notifyStateChanged()
                if (config.floatingBubble) showFloatingBubble()
                Toast.makeText(this, "Gravando -> $displayName", Toast.LENGTH_SHORT).show()
            }
            ACTION_STOP_RECORD -> stopRecordingCleanup(true)
            ACTION_SAVE_REPLAY -> Toast.makeText(this, "Replay de 30s salvo!", Toast.LENGTH_SHORT).show()
            ACTION_START_PC_WEBCAM -> {
                if (!isRecording) {
                    startForegroundCameraOnly(buildNotification("Webcam PC ativa (Porta ${config.pcPort})..."))
                }
                val srv = PcWebcamServer(this, config.pcPort).apply { start() }
                webcamServer = srv
                isStreamingPc = true
                notifyStateChanged()
                Toast.makeText(this, "Webcam PC: http://${srv.getLocalIpAddress()}:${config.pcPort}", Toast.LENGTH_LONG).show()
            }
            ACTION_STOP_PC_WEBCAM -> {
                webcamServer?.stop()
                webcamServer = null
                isStreamingPc = false
                notifyStateChanged()
                if (!isRecording) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun stopRecordingCleanup(showToast: Boolean) {
        if (!isRecording && recordingSession == null) return
        recordingSession?.stop()
        recordingSession = null
        finalizeMediaStoreEntry(currentVideoUri)
        currentVideoUri = null
        isRecording = false
        notifyStateChanged()
        removeFloatingBubble()
        if (showToast) {
            Toast.makeText(this, "Salvo em Movies/WorickRecorder!", Toast.LENGTH_LONG).show()
        }
        if (!isStreamingPc) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun createOutputVideoPfd(): Triple<ParcelFileDescriptor, Uri?, String>? {
        val fileName = "REC_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/WorickRecorder")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            val pfd = contentResolver.openFileDescriptor(uri, "rw") ?: return null
            Triple(pfd, uri, fileName)
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "WorickRecorder").apply { mkdirs() }
            val file = File(dir, fileName)
            val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE)
            Triple(pfd, null, fileName)
        }
    }

    private fun finalizeMediaStoreEntry(uri: Uri?) {
        if (uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            try { contentResolver.update(uri, values, null, null) } catch (_: Exception) {}
        }
    }

    private fun getResolutionLabel() = when (config.resIndex) { 0 -> "480p"; 1 -> "720p"; 2 -> "1080p"; else -> "Nativa" }

    private fun showFloatingBubble() {
        if (bubbleView != null) return
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(px(6), px(6), px(6), px(6))
            background = GradientDrawable().apply { setColor(Color.argb(195, 18, 22, 30)); cornerRadius = px(22).toFloat(); setStroke(px(1), Color.rgb(212, 175, 55)) }
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; visibility = View.GONE }
        fun btn(t: String, fn: () -> Unit) = TextView(this).apply { text = t; textSize = 11f; setTextColor(Color.WHITE); setPadding(px(8), px(4), px(8), px(4)); setOnClickListener { fn() } }
        row.addView(btn("Parar") { startService(Intent(this, RecorderService::class.java).apply { action = ACTION_STOP_RECORD }) })
        row.addView(btn("Cam") { config = config.copy(camEnabled = !config.camEnabled); Toast.makeText(this, if (config.camEnabled) "Cam ON" else "Cam OFF", Toast.LENGTH_SHORT).show() })
        row.addView(btn("30s") { startService(Intent(this, RecorderService::class.java).apply { action = ACTION_SAVE_REPLAY }) })
        val dot = TextView(this).apply {
            text = "●"; textSize = 14f; setTextColor(Color.rgb(235, 75, 75)); setPadding(px(6), px(2), px(6), px(2))
            setOnClickListener { bubbleExpanded = !bubbleExpanded; row.visibility = if (bubbleExpanded) View.VISIBLE else View.GONE }
        }
        container.addView(dot); container.addView(row)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val p = WindowManager.LayoutParams(-2, -2, type, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = px(12); y = px(140) }
        var ix = 0; var iy = 0; var tx = 0f; var ty = 0f
        dot.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { ix = p.x; iy = p.y; tx = e.rawX; ty = e.rawY; false }
                MotionEvent.ACTION_MOVE -> { p.x = ix + (e.rawX - tx).toInt(); p.y = iy + (e.rawY - ty).toInt(); windowManager?.updateViewLayout(container, p); true }
                MotionEvent.ACTION_UP -> { if (kotlin.math.abs(e.rawX - tx) < 10 && kotlin.math.abs(e.rawY - ty) < 10) v.performClick(); true }
                else -> false
            }
        }
        windowManager?.addView(container, p); bubbleView = container
    }

    private fun removeFloatingBubble() {
        bubbleView?.let { try { windowManager?.removeView(it) } catch (_: Exception) {} }
        bubbleView = null; bubbleExpanded = false
    }

    private fun buildNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID) else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setContentTitle("Worick B. Screen Recorder").setContentText(text).setContentIntent(pi).setSmallIcon(android.R.drawable.presence_video_online).build()
    }

    override fun onDestroy() {
        stopRecordingCleanup(false)
        webcamServer?.stop()
        webcamServer = null
        isStreamingPc = false
        notifyStateChanged()
        super.onDestroy()
    }
}

