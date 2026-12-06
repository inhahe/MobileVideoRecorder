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
 * Sessions are replaced, not changed: one with the preview alone, one with the encoder's surface
 * too, a new one each time. Creating a session closes the one before, but that one's callbacks
 * may still be queued: each session belongs to a generation, and callbacks from any but the
 * latest are ignored.
 *
 * @param onError called on the camera's thread when something fails, with a message for the
 *   user and whether the camera is now closed (another app took it, it was disconnected, it
 *   failed, or it couldn't stream the preview): then it must be opened again to record.
 */
class CameraController(context: Context, private val onError: (message: String, closed: Boolean) -> Unit) {

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)

    private var device: CameraDevice? = null
    /** The latest session, once configured; null while one is being made. */
    private var session: CameraCaptureSession? = null
    /** Counts sessions asked for (and closes): a callback from an older one is stale. */
    private var generation = 0
    /** Counts [open] calls: a camera that opens for an older one is closed at once. */
    private var openGeneration = 0
    private var opening = false
    private var previewSurface: Surface? = null
    /** What [previewSurface] draws into, and the size its frames must be: the video's shape. */
    private var previewTexture: SurfaceTexture? = null
    private var previewSize: VideoSize? = null
    private var recordSurface: Surface? = null
    private var recordFailed: ((String) -> Unit)? = null
    private var onReady: (() -> Unit)? = null
    private var format: PictureFormat? = null
    private var stabilization = false

    /**
     * Whether exposure, white balance and focus are held where they are ([setLocked]). Set at
     * once; each session applies it when it starts.
     */
    @Volatile
    var locked = false
        private set

    /**
     * Opens the camera [format] names and shows its preview in [texture]. Closes whatever was
     * open first. [onReady] runs on the camera's thread once the preview is running.
     */
    @SuppressLint("MissingPermission") // CAMERA is checked before this is called.
    fun open(format: PictureFormat, texture: SurfaceTexture, stabilization: Boolean, onReady: () -> Unit = {}) {
        locked = false
        handler.post {
            closeNow()
            this.format = format
            this.stabilization = stabilization
            this.onReady = onReady
            previewTexture = texture
            previewSize = format.camera.previewSize(format.size)
            previewSurface = Surface(texture)
            val wanted = ++openGeneration
            opening = true
            try {
                manager.openCamera(format.camera.id, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (wanted != openGeneration) {
                            camera.close() // closed, or opened again, while it was opening
                            return
                        }
                        opening = false
                        device = camera
                        configure()
                    }

                    override fun onDisconnected(camera: CameraDevice) =
                        lost(camera, wanted, "The camera was taken by another app")

                    override fun onError(camera: CameraDevice, error: Int) =
                        lost(camera, wanted, "The camera failed (error $error)")
                }, handler)
            } catch (t: Throwable) {
                opening = false
                onError("The camera could not be opened: ${t.message}", true)
            }
        }
    }

    /**
     * Starts drawing into [target] (the video encoder's input surface) as well as the preview; if
     * the camera is still opening, once it has opened. [onFailed] runs on the camera's thread if
     * that can't be done.
     */
    fun startRecording(target: Surface, onFailed: (String) -> Unit) = handler.post {
        if (device == null && !opening) {
            onFailed("The camera isn't open")
            return@post
        }
        recordSurface = target
        recordFailed = onFailed
        drawing = true
        if (device != null) configure()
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
            recordFailed = null
            // A new session closes the old one, so once it is configured the encoder's surface is free.
            if (device == null) done.countDown() else configure(then = { done.countDown() })
        }
        await(done)
    }

    /**
     * Holds exposure, white balance and focus where they are ([lock] true), or lets the camera
     * adjust them again: a video of someone talking under steady light should not change its
     * brightness or focus as they move. While a session is being made, it applies this when
     * it starts.
     */
    fun setLocked(lock: Boolean) {
        locked = lock
        handler.post {
            val s = session ?: return@post
            try {
                val trigger = builder(requestTargets()) ?: return@post
                trigger.set(
                    CaptureRequest.CONTROL_AF_TRIGGER,
                    if (lock) CameraMetadata.CONTROL_AF_TRIGGER_START else CameraMetadata.CONTROL_AF_TRIGGER_CANCEL
                )
                s.capture(trigger.build(), null, handler)
                builder(requestTargets())?.let { s.setRepeatingRequest(it.build(), null, handler) }
            } catch (t: Throwable) {
                onError("The camera didn't take the lock: ${t.message}", false)
            }
        }
    }

    /**
     * The preview's view was resized, which sets its frames' size to the view's: they are set back
     * to the video's shape ([sizePreview]), for the next session.
     */
    fun previewResized() {
        handler.post { sizePreview() }
    }

    /**
     * Sets the preview's frames to the video's shape, which the view is laid out to. A session's
     * preview stream takes the size its texture has when the session is made, and `TextureView`
     * sets that to the view's own size whenever the view is resized or its layer remade (back
     * from another screen): a session made after that, such as the one a recording starts, would
     * stream frames of another shape, which the view stretches into its own. The video's
     * frames, from the encoder's surface, are never affected.
     */
    private fun sizePreview() {
        val size = previewSize ?: return
        try {
            previewTexture?.setDefaultBufferSize(size.width, size.height)
        } catch (_: Throwable) {
            // Released with its view: the next open() brings a new one.
        }
    }

    /** Closes the camera; [open] may follow. Waits until it is closed. */
    fun close() {
        val done = CountDownLatch(1)
        handler.post {
            closeNow()
            done.countDown()
        }
        await(done)
    }

    /** Whether [t] is the camera's own thread. */
    fun runsOn(t: Thread): Boolean = t === thread

    /**
     * Waits (up to a few seconds) for work posted to the camera's thread. Not for the timeout if
     * the thread has died (a crash on it): its looper is gone, and what was posted never runs.
     */
    private fun await(done: CountDownLatch) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(STOP_TIMEOUT_S)
        while (!done.await(AWAIT_STEP_MS, TimeUnit.MILLISECONDS)) {
            if (!thread.isAlive || System.nanoTime() > deadline) return
        }
    }

    /** Closes the camera and ends its thread, for good. */
    fun release() {
        close()
        thread.quitSafely()
    }

    private fun closeNow() {
        generation++
        openGeneration++
        opening = false
        try { session?.close() } catch (_: Throwable) {}
        session = null
        try { device?.close() } catch (_: Throwable) {}
        device = null
        previewSurface?.release()
        previewSurface = null
        previewTexture = null
        previewSize = null
        recordSurface = null
        recordFailed = null
        onReady = null
    }

    /**
     * [camera], opened for [open] call number [wanted], stopped working, or failed to open: drop
     * it and say so, unless it belongs to an older call.
     */
    private fun lost(camera: CameraDevice, wanted: Int, message: String) {
        camera.close()
        if (wanted != openGeneration) return
        device = null
        session = null
        opening = false
        generation++
        onError(message, true)
    }

    /** The surfaces a session holds: the preview, and the encoder's while recording. */
    private fun targets(): List<Surface> = listOfNotNull(previewSurface, recordSurface)

    /** The surfaces requests draw into: those, but the encoder's not while the take is paused. */
    private fun requestTargets(): List<Surface> = listOfNotNull(previewSurface, recordSurface?.takeIf { drawing })

    /** Whether the camera draws into the encoder's surface while recording: not while paused. */
    @Volatile
    private var drawing = true

    /**
     * Draws into the encoder's surface again ([on]) or stops (a pause), in the session there is:
     * only the repeating request changes. A session being made takes it up when it starts.
     */
    fun setDrawing(on: Boolean) = handler.post {
        drawing = on
        val s = session ?: return@post
        try {
            builder(requestTargets())?.let { s.setRepeatingRequest(it.build(), null, handler) }
        } catch (t: Throwable) {
            onError("The camera didn't take that: ${t.message}", false)
        }
    }

    /**
     * A new session for [targets], with the repeating request running. [then] runs once it is
     * running or has failed, unless a newer session replaced it first.
     */
    @Suppress("DEPRECATION") // createCaptureSession(List): the simplest form, available back to API 26.
    private fun configure(then: (() -> Unit)? = null) {
        val camera = device ?: run {
            then?.invoke()
            return
        }
        sizePreview() // whatever the view did to it since the last session
        val surfaces = targets()
        val forRecording = recordSurface != null
        val gen = ++generation
        session = null
        try {
            camera.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (gen != generation || device !== camera) {
                        try { s.close() } catch (_: Throwable) {}
                        return
                    }
                    session = s
                    try {
                        val request = builder(requestTargets()) ?: throw IllegalStateException("The camera closed")
                        // A new session starts its focus afresh: hold it again where it was. In
                        // continuous video focus the trigger locks at once, without a search.
                        if (locked) {
                            request.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                            s.capture(request.build(), null, handler)
                            request.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                        }
                        s.setRepeatingRequest(request.build(), null, handler)
                        onReady?.invoke()
                        onReady = null
                    } catch (t: Throwable) {
                        failed(t.message ?: t.toString(), forRecording)
                    }
                    then?.invoke()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (gen != generation) return
                    failed("The camera can't stream this size and frame rate together with the preview", forRecording)
                    then?.invoke()
                }
            }, handler)
        } catch (t: Throwable) {
            failed(t.message ?: t.toString(), forRecording)
            then?.invoke()
        }
    }

    /**
     * A session couldn't be made: a recording's ends ([recordFailed]; the owner then stops it,
     * and the preview gets a session of its own again); without one, the camera is no use, so it
     * is closed and [onError] says so.
     */
    private fun failed(message: String, forRecording: Boolean) {
        if (forRecording) {
            recordFailed?.invoke(message)
        } else {
            closeNow()
            onError("The camera could not start: $message", true)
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
        private const val AWAIT_STEP_MS = 50L
    }
}
