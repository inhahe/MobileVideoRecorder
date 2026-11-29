package com.lithic.videorecorder

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The camera, through Camera2, on a thread of its own: a preview while idle, and the preview plus
 * the video encoder's input surface while recording. Every request asks for the recording's frame
 * rate, fixed (`CONTROL_AE_TARGET_FPS_RANGE` fps..fps), so the preview looks as the video will.
 *
 * Public methods may be called from any thread; the work is posted to the camera's own.
 *
 * @param onError called on the camera's thread when the camera stops working (another app took
 *   it, it was disconnected, or it failed), with a message for the user.
 */
class CameraController(context: Context, private val onError: (String) -> Unit) {

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var recordSurface: Surface? = null
    private var format: PictureFormat? = null
    private var stabilization = false

    /** Whether exposure, white balance and focus are held where they are ([setLocked]). */
    @Volatile
    var locked = false
        private set

    /**
     * Opens the camera [format] names and shows its preview in [texture]. Closes whatever was
     * open first. [onReady] runs on the camera's thread once the preview is running.
     */
    @SuppressLint("MissingPermission") // CAMERA is checked before this is called.
    fun open(format: PictureFormat, texture: SurfaceTexture, stabilization: Boolean, onReady: () -> Unit = {}) =
        handler.post {
            closeNow()
            this.format = format
            this.stabilization = stabilization
            locked = false
            val preview = format.camera.previewSize(format.size)
            texture.setDefaultBufferSize(preview.width, preview.height)
            previewSurface = Surface(texture)
            try {
                manager.openCamera(format.camera.id, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        device = camera
                        configure(onReady) { onError("The camera could not start: $it") }
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        if (device === camera) device = null
                        onError("The camera was taken by another app")
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        if (device === camera) device = null
                        onError("The camera failed (error $error)")
                    }
                }, handler)
            } catch (t: Throwable) {
                onError("The camera could not be opened: ${t.message}")
            }
        }

    /**
     * Starts drawing into [target] (the video encoder's input surface) as well as the preview.
     * [onStarted] or [onFailed] runs on the camera's thread.
     */
    fun startRecording(target: Surface, onStarted: () -> Unit, onFailed: (String) -> Unit) = handler.post {
        if (device == null) {
            onFailed("The camera isn't open")
            return@post
        }
        recordSurface = target
        configure(onStarted, onFailed)
    }

    /**
     * Stops drawing into the video encoder's surface and goes back to the preview alone. Waits
     * (up to a few seconds) until the camera has let go of the encoder's surface, so the encoder
     * can be ended after it.
     */
    fun stopRecording() {
        val done = CountDownLatch(1)
        handler.post {
            if (recordSurface == null) {
                done.countDown()
                return@post
            }
            try { session?.stopRepeating() } catch (_: Throwable) {}
            try { session?.abortCaptures() } catch (_: Throwable) {}
            recordSurface = null
            // A new session closes the old one, so once it is configured the encoder's surface is free.
            configure(onReady = { done.countDown() }, onFailed = { done.countDown() })
        }
        done.await(STOP_TIMEOUT_S, TimeUnit.SECONDS)
    }

    /**
     * Holds exposure, white balance and focus where they are ([lock] true), or lets the camera
     * adjust them again: a video of someone talking under steady light should not change its
     * brightness or focus as they move.
     */
    fun setLocked(lock: Boolean) = handler.post {
        val s = session ?: return@post
        try {
            val trigger = builder(targets()) ?: return@post
            trigger.set(
                CaptureRequest.CONTROL_AF_TRIGGER,
                if (lock) CameraMetadata.CONTROL_AF_TRIGGER_START else CameraMetadata.CONTROL_AF_TRIGGER_CANCEL
            )
            locked = lock
            s.capture(trigger.build(), null, handler)
            builder(targets())?.let { s.setRepeatingRequest(it.build(), null, handler) }
        } catch (t: Throwable) {
            onError("The camera refused that: ${t.message}")
        }
    }

    /** Closes the camera; [open] may follow. Waits until it is closed. */
    fun close() {
        val done = CountDownLatch(1)
        handler.post {
            closeNow()
            done.countDown()
        }
        done.await(STOP_TIMEOUT_S, TimeUnit.SECONDS)
    }

    /** Closes the camera and ends its thread, for good. */
    fun release() {
        close()
        thread.quitSafely()
    }

    private fun closeNow() {
        try { session?.close() } catch (_: Throwable) {}
        session = null
        try { device?.close() } catch (_: Throwable) {}
        device = null
        previewSurface?.release()
        previewSurface = null
        recordSurface = null
    }

    private fun targets(): List<Surface> = listOfNotNull(previewSurface, recordSurface)

    /** A new session for [targets], with the repeating request running; one callback or the other follows. */
    @Suppress("DEPRECATION") // createCaptureSession(List): the simplest form, available back to API 26.
    private fun configure(onReady: () -> Unit, onFailed: (String) -> Unit) {
        val camera = device ?: return onFailed("The camera isn't open")
        val surfaces = targets()
        try {
            camera.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (device !== camera) return
                    session = s
                    try {
                        val request = builder(surfaces) ?: return onFailed("The camera closed")
                        // A new session starts its focus afresh: hold it again where it was. In
                        // continuous video focus the trigger locks at once, without a search.
                        if (locked) {
                            request.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                            s.capture(request.build(), null, handler)
                            request.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                        }
                        s.setRepeatingRequest(request.build(), null, handler)
                        onReady()
                    } catch (t: Throwable) {
                        onFailed(t.message ?: t.toString())
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    onFailed("The camera can't stream this size and frame rate together with the preview")
                }
            }, handler)
        } catch (t: Throwable) {
            onFailed(t.message ?: t.toString())
        }
    }

    private fun builder(surfaces: List<Surface>): CaptureRequest.Builder? {
        val camera = device ?: return null
        val f = format ?: return null
        return camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            surfaces.forEach { addTarget(it) }
            set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(f.fps, f.fps))
            if (f.camera.continuousVideoFocus) {
                set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            }
            set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                if (stabilization && f.camera.stabilizationAvailable) CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                else CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
            set(CaptureRequest.CONTROL_AE_LOCK, locked)
            set(CaptureRequest.CONTROL_AWB_LOCK, locked)
        }
    }

    companion object {
        private const val STOP_TIMEOUT_S = 3L
    }
}
