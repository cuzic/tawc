package me.phie.tawc.saya

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.net.LocalSocket
import android.os.Handler
import android.os.HandlerThread
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import android.view.Display
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Android's cameras behind tawc-audio's camera nodes (audiobridge/camera.h),
 * which Chrome finds through SayaPortal's Camera portal. A camera is open
 * only while a program watches its node; the CAMERA permission is asked
 * for then, Chrome having asked the page's user already. Frames are NV12
 * of a fixed size, upright by Android's account of the turns.
 */
internal class SayaCamera(private val context: Context, private val socket: LocalSocket) {
    private val thread = HandlerThread("saya-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val packet = ByteArray(HEADER + PART)
    private val view = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
    private val frame = ByteArray(FRAME)
    private val pfds = arrayOf(StructPollfd().apply { fd = socket.fileDescriptor; events = OsConstants.POLLOUT.toShort() })

    // The camera thread's.
    private var wanted = -1
    private var device: CameraDevice? = null
    private var reader: ImageReader? = null
    private var turns = 0

    /** Until the connection ends; the thread reading it. */
    fun serve() {
        val header = ByteArray(HEADER)
        val m = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        try {
            while (true) {
                val n = try {
                    Os.read(socket.fileDescriptor, header, 0, HEADER)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EINTR) continue else 0
                }
                if (n < HEADER) return
                val index = m.getInt(4)
                when (m.getInt(0)) {
                    OPEN -> handler.post { open(index) }
                    CLOSE -> handler.post { if (wanted == index) close() }
                }
            }
        } finally {
            handler.post {
                close()
                thread.quitSafely()
            }
        }
    }

    private fun open(index: Int) {
        close()
        wanted = index
        if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            start(index)
            return
        }
        SayaPickActivity.permit(context, arrayOf(Manifest.permission.CAMERA)) {
            handler.post {
                if (wanted == index && device == null &&
                    context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                ) start(index)
            }
        }
    }

    @SuppressLint("MissingPermission") // checked in open
    private fun start(index: Int) {
        val manager = context.getSystemService(CameraManager::class.java)
        val facing = if (index == FRONT) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val id = runCatching {
            manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == facing }
        }.getOrNull()
        if (id == null) {
            Log.w(TAG, "camera: none facing ${if (index == FRONT) "front" else "back"}")
            return
        }
        val sensor = manager.getCameraCharacteristics(id).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val screen = (context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: 0) * 90
        // As for JPEG_ORIENTATION. shortcut: taken once per opening, a turn while open shows sideways until reopened.
        turns = ((if (index == FRONT) sensor + screen else sensor - screen + 360) % 360) / 90
        // shortcut: 640x480 only, which nearly every camera has; ask the camera's sizes if one hasn't.
        val r = ImageReader.newInstance(WIDTH, HEIGHT, ImageFormat.YUV_420_888, 2)
        reader = r
        r.setOnImageAvailableListener({ it.acquireLatestImage()?.use { image -> send(index, image) } }, handler)
        try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (reader !== r) return camera.close()
                    device = camera
                    @Suppress("DEPRECATION") // the newer form needs API 28
                    camera.createCaptureSession(listOf(r.surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            if (device !== camera) return
                            runCatching {
                                val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply { addTarget(r.surface) }
                                session.setRepeatingRequest(request.build(), null, handler)
                            }.onFailure { Log.w(TAG, "camera: no frames", it) }
                        }

                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            Log.w(TAG, "camera: session failed")
                        }
                    }, handler)
                    Log.i(TAG, "camera: $id open, $turns turns")
                }

                override fun onDisconnected(camera: CameraDevice) {
                    if (device === camera) close() else camera.close()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    Log.w(TAG, "camera: error $error")
                    if (device === camera) close() else camera.close()
                }
            }, handler)
        } catch (e: Exception) {
            Log.w(TAG, "camera: can't open $id", e)
            close()
        }
    }

    private fun close() {
        wanted = -1
        device?.close()
        device = null
        reader?.close()
        reader = null
    }

    private fun send(index: Int, image: Image) {
        toNv12(image, frame)
        view.putInt(0, FRAME_OP).putInt(4, index or (turns shl 8)).putInt(12, 0)
        var offset = 0
        while (offset < FRAME) {
            val size = minOf(PART, FRAME - offset)
            // A full socket: tawc-audio waits for the next whole frame.
            if (!writable()) return
            view.putInt(8, offset)
            System.arraycopy(frame, offset, packet, HEADER, size)
            try {
                Os.write(socket.fileDescriptor, packet, 0, HEADER + size)
            } catch (_: ErrnoException) {
                return
            }
            offset += size
        }
    }

    private fun writable(): Boolean = try {
        pfds[0].revents = 0
        Os.poll(pfds, WRITE_WAIT_MS) > 0
    } catch (_: ErrnoException) {
        false
    }

    companion object {
        private const val TAG = "saya"

        // audiobridge/protocol.h
        private const val HEADER = 16
        private const val OPEN = 8
        private const val CLOSE = 9
        private const val FRAME_OP = 10
        private const val FRONT = 0
        const val WIDTH = 640
        const val HEIGHT = 480
        private const val FRAME = WIDTH * HEIGHT * 3 / 2
        private const val PART = 61440
        private const val WRITE_WAIT_MS = 100

        /** [image] (YUV_420_888, [WIDTH] x [HEIGHT]) into [out] as NV12. */
        fun toNv12(image: Image, out: ByteArray) {
            val planes = image.planes
            val y = planes[0].buffer
            for (row in 0 until HEIGHT) {
                y.position(row * planes[0].rowStride)
                y.get(out, row * WIDTH, WIDTH)
            }
            toNv12Chroma(planes[1].buffer, planes[2].buffer, planes[1].rowStride, planes[1].pixelStride, out)
        }

        /** The chroma half of [toNv12]; U and V share their strides in YUV_420_888. */
        fun toNv12Chroma(u: ByteBuffer, v: ByteBuffer, rowStride: Int, pixelStride: Int, out: ByteArray) {
            var at = WIDTH * HEIGHT
            for (row in 0 until HEIGHT / 2) {
                var from = row * rowStride
                for (col in 0 until WIDTH / 2) {
                    out[at++] = u.get(from)
                    out[at++] = v.get(from)
                    from += pixelStride
                }
            }
        }
    }
}
