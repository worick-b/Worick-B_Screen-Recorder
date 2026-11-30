package com.worickb.screenrecorder

import android.content.Context
import android.graphics.*
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

class PcWebcamServer(
    private val context: Context,
    private val port: Int
) {
    private val thread = HandlerThread("WorickWebcamCam").apply { start() }
    private val handler = Handler(thread.looper)
    private var imageReader: ImageReader? = null
    private var cameraHelper: CameraHelper? = null

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val clients = CopyOnWriteArrayList<OutputStream>()
    private val latestJpeg = AtomicReference<ByteArray?>(null)
    @Volatile private var running = false

    fun start() {
        if (running) return
        running = true

        val reader = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 2)
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val jpeg = yuv420ToJpeg(img, 75)
                if (jpeg != null) {
                    latestJpeg.set(jpeg)
                    broadcastFrame(jpeg)
                }
            } finally {
                img.close()
            }
        }, handler)
        imageReader = reader

        val cfg = RecorderService.config
        cameraHelper = CameraHelper(context).apply {
            start(cfg.camFacing == 0, cfg.camLockAEAF, reader.surface)
        }

        acceptThread = Thread({ runHttpServer() }, "WorickWebcamHTTP").apply { start() }
    }

    private fun runHttpServer() {
        try {
            serverSocket = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
            }
            while (running) {
                val sock = serverSocket?.accept() ?: break
                Thread { handleClient(sock) }.start()
            }
        } catch (_: Exception) {
        }
    }

    private fun handleClient(sock: Socket) {
        try {
            sock.tcpNoDelay = true
            val out = sock.getOutputStream()
            val header = (
                "HTTP/1.1 200 OK\r\n" +
                "Connection: close\r\n" +
                "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=worickframe\r\n\r\n"
            ).toByteArray(Charsets.UTF_8)
            out.write(header)
            out.flush()
            clients.add(out)
        } catch (_: Exception) {
            try { sock.close() } catch (_: Exception) {}
        }
    }

    private fun broadcastFrame(jpeg: ByteArray) {
        if (clients.isEmpty()) return
        val partHeader = (
            "--worickframe\r\n" +
            "Content-Type: image/jpeg\r\n" +
            "Content-Length: ${jpeg.size}\r\n\r\n"
        ).toByteArray(Charsets.UTF_8)
        val tail = "\r\n".toByteArray(Charsets.UTF_8)

        for (out in clients) {
            try {
                out.write(partHeader)
                out.write(jpeg)
                out.write(tail)
                out.flush()
            } catch (_: Exception) {
                clients.remove(out)
                try { out.close() } catch (_: Exception) {}
            }
        }
    }

    private fun yuv420ToJpeg(image: android.media.Image, quality: Int): ByteArray? {
        val w = image.width
        val h = image.height
        val yBuf = image.planes[0].buffer
        val uBuf = image.planes[1].buffer
        val vBuf = image.planes[2].buffer
        val ySize = yBuf.remaining()
        val uSize = uBuf.remaining()
        val vSize = vBuf.remaining()

        val nv21 = ByteArray(ySize + uSize + vSize)
        yBuf.get(nv21, 0, ySize)
        vBuf.get(nv21, ySize, vSize)
        uBuf.get(nv21, ySize + vSize, uSize)

        val yuvImg = YuvImage(nv21, ImageFormat.NV21, w, h, null)
        val baos = ByteArrayOutputStream()
        yuvImg.compressToJpeg(Rect(0, 0, w, h), quality, baos)
        return baos.toByteArray()
    }

    fun getLocalIpAddress(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "127.0.0.1"
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                for (addr in intf.inetAddresses) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return addr.hostAddress ?: continue
                    }
                }
            }
        } catch (_: Exception) {}
        return "192.168.42.129"
    }

    fun stop() {
        running = false
        for (out in clients) { try { out.close() } catch (_: Exception) {} }
        clients.clear()
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        cameraHelper?.stop()
        cameraHelper = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        thread.quitSafely()
    }
}
