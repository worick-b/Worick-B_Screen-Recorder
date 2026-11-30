package com.worickb.screenrecorder

import android.graphics.SurfaceTexture
import android.opengl.*
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder

class GlVideoCompositor(
    private val width: Int,
    private val height: Int,
    private val encoderSurface: Surface
) {
    private val thread = HandlerThread("WorickGLCompositor").apply { start() }
    val handler = Handler(thread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var program = 0
    private var screenTexId = 0
    private var camTexId = 0
    var screenSurfaceTexture: SurfaceTexture? = null
    var camSurfaceTexture: SurfaceTexture? = null
    var screenSurface: Surface? = null
    var camSurface: Surface? = null

    private val screenMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val camMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    @Volatile private var running = false

    private val quadBuf = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
        ))
        position(0)
    }

    fun start(onReady: (Surface, Surface) -> Unit) {
        handler.post {
            initEgl()
            initGlProgram()
            val tex = IntArray(2)
            GLES30.glGenTextures(2, tex, 0)
            screenTexId = tex[0]
            camTexId = tex[1]
            setupExternalTex(screenTexId)
            setupExternalTex(camTexId)

            screenSurfaceTexture = SurfaceTexture(screenTexId).apply { setDefaultBufferSize(width, height) }
            camSurfaceTexture = SurfaceTexture(camTexId).apply { setDefaultBufferSize(640, 480) }
            screenSurface = Surface(screenSurfaceTexture)
            camSurface = Surface(camSurfaceTexture)

            running = true
            onReady(screenSurface!!, camSurface!!)
            scheduleRenderLoop()
        }
    }

    private fun setupExternalTex(id: Int) {
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        EGL14.eglInitialize(eglDisplay, IntArray(1), 0, IntArray(1), 0)
        val cfgAttr = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        EGL14.eglChooseConfig(eglDisplay, cfgAttr, 0, configs, 0, 1, IntArray(1), 0)
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], encoderSurface, intArrayOf(EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
    }

    private fun scheduleRenderLoop() {
        val fps = when (RecorderService.config.fpsIndex) { 0 -> 24; 2 -> 60; else -> 30 }
        val delayMs = 1000L / fps
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (!running) return
                renderFrame()
                handler.postDelayed(this, delayMs)
            }
        }, delayMs)
    }

    private fun renderFrame() {
        screenSurfaceTexture?.updateTexImage()
        screenSurfaceTexture?.getTransformMatrix(screenMatrix)
        if (RecorderService.config.camEnabled) {
            camSurfaceTexture?.updateTexImage()
            camSurfaceTexture?.getTransformMatrix(camMatrix)
        }

        val cfg = RecorderService.config
        GLES30.glViewport(0, 0, width, height)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glUseProgram(program)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, screenTexId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uScreenTex"), 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTexId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uCamTex"), 1)

        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uScreenSTMatrix"), 1, false, screenMatrix, 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uCamSTMatrix"), 1, false, camMatrix, 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uCamEnabled"), if (cfg.camEnabled) 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uCamMirror"), if (cfg.camMirror) 1 else 0)

        val aspect = width.toFloat() / height.toFloat()
        val camW = cfg.camScale
        val camH = cfg.camScale * aspect * 0.75f
        GLES30.glUniform4f(GLES30.glGetUniformLocation(program, "uCamRect"), cfg.camX, cfg.camY, camW, camH)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uCamTilt"), cfg.camTiltX, cfg.camTiltY)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uCamRotateRad"), Math.toRadians(cfg.camRotateDeg.toDouble()).toFloat())
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uCamZoom"), cfg.camZoom)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uCornerRadius"), cfg.camRoundness)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uBorderWidth"), 0.004f)

        quadBuf.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, quadBuf)
        quadBuf.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, quadBuf)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, System.nanoTime())
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    private fun initGlProgram() {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, VERT_SRC)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, FRAG_SRC)
        program = GLES30.glCreateProgram().also { GLES30.glAttachShader(it, vs); GLES30.glAttachShader(it, fs); GLES30.glLinkProgram(it) }
    }

    private fun compileShader(type: Int, src: String) = GLES30.glCreateShader(type).also {
        GLES30.glShaderSource(it, src); GLES30.glCompileShader(it)
    }

    fun release() {
        running = false
        handler.post {
            screenSurface?.release(); camSurface?.release()
            screenSurfaceTexture?.release(); camSurfaceTexture?.release()
            if (program != 0) GLES30.glDeleteProgram(program)
            EGL14.eglDestroySurface(eglDisplay, eglSurface)
            EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
            thread.quitSafely()
        }
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val VERT_SRC = "#version 300 es\nlayout(location=0) in vec2 aPos;\nlayout(location=1) in vec2 aTexCoord;\nout vec2 vTexCoord;\nvoid main(){vTexCoord=aTexCoord;gl_Position=vec4(aPos,0.0,1.0);}"
        private const val FRAG_SRC = "#version 300 es\n#extension GL_OES_EGL_image_external_essl3 : require\nprecision highp float;\nin vec2 vTexCoord;\nout vec4 fragColor;\nuniform samplerExternalOES uScreenTex;\nuniform samplerExternalOES uCamTex;\nuniform mat4 uScreenSTMatrix;\nuniform mat4 uCamSTMatrix;\nuniform int uCamEnabled;\nuniform int uCamMirror;\nuniform vec4 uCamRect;\nuniform vec2 uCamTilt;\nuniform float uCamRotateRad;\nuniform float uCamZoom;\nuniform float uCornerRadius;\nuniform float uBorderWidth;\nfloat roundedBoxSDF(vec2 p,vec2 b,float r){vec2 q=abs(p)-b+r;return length(max(q,0.0))+min(max(q.x,q.y),0.0)-r;}\nvoid main(){vec2 sUV=(uScreenSTMatrix*vec4(vTexCoord.x,1.0-vTexCoord.y,0.0,1.0)).xy;vec4 baseCol=texture(uScreenTex,sUV);if(uCamEnabled==1){vec2 c=uCamRect.xy+uCamRect.zw*0.5;vec2 h=uCamRect.zw*0.5;vec2 rel=vTexCoord-c;float d=roundedBoxSDF(rel,h,uCornerRadius*min(h.x,h.y));if(d<=uBorderWidth){if(d>0.0){fragColor=vec4(0.85,0.68,0.22,1.0);return;}vec2 l=rel/max(h,vec2(0.0001));l/=max(0.35,1.0+l.x*uCamTilt.x+l.y*uCamTilt.y);float cs=cos(uCamRotateRad);float sn=sin(uCamRotateRad);l=vec2(l.x*cs-l.y*sn,l.x*sn+l.y*cs);l/=max(0.5,uCamZoom);if(uCamMirror==1)l.x=-l.x;vec2 uv=l*0.5+0.5;if(uv.x>=0.0&&uv.x<=1.0&&uv.y>=0.0&&uv.y<=1.0){fragColor=texture(uCamTex,(uCamSTMatrix*vec4(uv.x,1.0-uv.y,0.0,1.0)).xy);return;}}}fragColor=baseCol;}"
    }
}
