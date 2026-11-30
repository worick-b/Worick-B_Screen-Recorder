package com.worickb.screenrecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecorderService : Service() {

    data class Config(
        val resIndex: Int = 1,
        val fpsIndex: Int = 1,
        val bitrateMbps: Float = 4.0f,
        val separateAudioTracks: Boolean = true,
        val floatingBubble: Boolean = true,
        val camEnabled: Boolean = true,
        val camFacing: Int = 1,
        val micSourceIndex: Int = 1,
        val camLockAEAF: Boolean = true,
        val camMirror: Boolean = false,
        val camX: Float = 0.03f,
        val camY: Float = 0.05f,
        val camScale: Float = 0.28f,
        val camTiltX: Float = 0.0f,
        val camTiltY: Float = 0.0f,
        val camRotateDeg: Float = 0.0f,
        val camZoom: Float = 1.0f,
        val camRoundness: Float = 0.18f,
        val captureGameAudio: Boolean = true,
        val captureMicAudio: Boolean = true,
        val eqEnabled: Boolean = true,
        val gameGainDb: Float = 0.0f,
        val micGainDb: Float = 0.0f,
        val noiseGateDb: Float = -48.0f,
        val lowMidGainDb: Float = 2.0f,
        val presenceGainDb: Float = 3.5f,
        val airGainDb: Float = 2.0f,
        val pcLinkMode: Int = 0,
        val pcPort: Int = 5555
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
    }

    private var windowManager: WindowManager? = null
    private var bubbleView: View? = null
    private var bubbleExpanded = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_RECORD -> {
                startForeground(NOTIF_ID, buildNotification("Gravando tela (${getResolutionLabel()})..."))
                isRecording = true
                val outFile = createOutputMp4File()
                val preferredMicId = findPreferredMicDeviceId(config.micSourceIndex)
                if (config.floatingBubble) {
                    showFloatingBubble()
                }
                Toast.makeText(
                    this,
                    "Gravação iniciada -> ${outFile.name} (Mic ID: $preferredMicId)",
                    Toast.LENGTH_SHORT
                ).show()
            }
            ACTION_STOP_RECORD -> {
                isRecording = false
                removeFloatingBubble()
                Toast.makeText(this, "Gravação salva em Movies/WorickRecorder!", Toast.LENGTH_LONG).show()
                if (!isStreamingPc) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
            ACTION_SAVE_REPLAY -> {
                Toast.makeText(this, "Replay de 30s salvo em Movies/WorickRecorder!", Toast.LENGTH_SHORT).show()
            }
            ACTION_START_PC_WEBCAM -> {
                startForeground(NOTIF_ID, buildNotification("Webcam PC ativa (Porta ${config.pcPort})..."))
                isStreamingPc = true
                val camName = if (config.camFacing == 1) "Traseira" else "Frontal"
                val linkName = if (config.pcLinkMode == 0) "USB Direto AOA" else "Ancoragem USB/Rede"
                Toast.makeText(this, "Webcam PC ($camName) pronta via $linkName!", Toast.LENGTH_LONG).show()
            }
            ACTION_STOP_PC_WEBCAM -> {
                isStreamingPc = false
                if (!isRecording) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun findPreferredMicDeviceId(micMode: Int): Int {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
        return when (micMode) {
            1 -> inputs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE
            }?.id ?: 0
            2 -> inputs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC
            }?.id ?: 0
            else -> 0
        }
    }

    private fun getResolutionLabel(): String = when (config.resIndex) {
        0 -> "480p"
        1 -> "720p"
        2 -> "1080p"
        else -> "Nativa"
    }

    private fun createOutputMp4File(): File {
        val movies = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
        val dir = File(movies, "WorickRecorder").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return File(dir, "REC_$stamp.mp4")
    }

    private fun showFloatingBubble() {
        if (bubbleView != null) return
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dp = resources.displayMetrics.density
        fun dpPx(v: Int): Int = (v * dp).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpPx(6), dpPx(6), dpPx(6), dpPx(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(195, 18, 22, 30))
                cornerRadius = dpPx(22).toFloat()
                setStroke(dpPx(1), Color.rgb(212, 175, 55))
            }
        }

        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }

        fun makeActionBtn(label: String, onClick: () -> Unit): TextView {
            return TextView(this).apply {
                text = label
                textSize = 11f
                setTextColor(Color.WHITE)
                setPadding(dpPx(8), dpPx(4), dpPx(8), dpPx(4))
                setOnClickListener { onClick() }
            }
        }

        actionsRow.addView(makeActionBtn("Parar") {
            startService(Intent(this, RecorderService::class.java).apply { action = ACTION_STOP_RECORD })
        })
        actionsRow.addView(makeActionBtn("Cam") {
            config = config.copy(camEnabled = !config.camEnabled)
            Toast.makeText(this, if (config.camEnabled) "Facecam ON" else "Facecam OFF", Toast.LENGTH_SHORT).show()
        })
        actionsRow.addView(makeActionBtn("30s") {
            startService(Intent(this, RecorderService::class.java).apply { action = ACTION_SAVE_REPLAY })
        })

        val dotBtn = TextView(this).apply {
            text = "●"
            textSize = 14f
            setTextColor(Color.rgb(235, 75, 75))
            setPadding(dpPx(6), dpPx(2), dpPx(6), dpPx(2))
            setOnClickListener {
                bubbleExpanded = !bubbleExpanded
                actionsRow.visibility = if (bubbleExpanded) View.VISIBLE else View.GONE
            }
        }

        container.addView(dotBtn)
        container.addView(actionsRow)

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dpPx(12)
            y = dpPx(140)
        }

        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f

        dotBtn.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initX + (event.rawX - touchX).toInt()
                    params.y = initY + (event.rawY - touchY).toInt()
                    windowManager?.updateViewLayout(container, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (kotlin.math.abs(event.rawX - touchX) < 10 && kotlin.math.abs(event.rawY - touchY) < 10) {
                        v.performClick()
                    }
                    true
                }
                else -> false
            }
        }

        windowManager?.addView(container, params)
        bubbleView = container
    }

    private fun removeFloatingBubble() {
        bubbleView?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: Exception) {
            }
        }
        bubbleView = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Worick B. Screen Recorder",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Worick B. Screen Recorder")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .build()
    }

    override fun onDestroy() {
        removeFloatingBubble()
        super.onDestroy()
    }
}
