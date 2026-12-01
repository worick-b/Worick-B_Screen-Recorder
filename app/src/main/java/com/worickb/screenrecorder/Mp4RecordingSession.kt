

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