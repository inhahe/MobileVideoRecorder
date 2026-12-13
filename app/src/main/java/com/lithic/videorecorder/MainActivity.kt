package com.lithic.videorecorder

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.hardware.camera2.CameraCharacteristics
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.OrientationEventListener
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.snackbar.Snackbar
import com.lithic.videorecorder.databinding.ActivityMainBinding
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The camera screen: the preview, the sound's controls (the voice recorder's: input, sample rate,
 * gain, clip lights, meter), the next file's name, and Record/Stop.
 *
 * Recording happens while this screen is in front: leaving it (Home, another app, the screen
 * turning off) stops the recording and saves it, since Android takes the camera away anyway.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settings: Settings
    private lateinit var camera: CameraController
    private val handler = Handler(Looper.getMainLooper())
    private val analyzer = SpectrumAnalyzer()

    /** The recording in progress, or null. Set and cleared on the main thread. */
    private var recording: VideoRecording? = null
    /** True from Stop until the files are finished, which takes a moment off the main thread. */
    private var stopping = false
    private var recordingStartedAt = 0L
    /** When (in ms into the take) the free space was last checked. */
    private var lastSpaceCheckMs = 0L

    private var cameraOpen = false
    private var format: PictureFormat? = null
    /** How far the status bar covers the top of the screen (edge-to-edge): the preview starts below it. */
    private var topInset = 0

    private lateinit var orientationListener: OrientationEventListener

    /**
     * The quarter turn the phone is held at, by [AvTiming.buttonTurn]: how far the controls are
     * turned back to stay upright, and the way the video comes out. Kept while the phone lies flat.
     */
    private var buttonTurn = 0

    private val timerTick = object : Runnable {
        override fun run() {
            refreshRecordingState()
            // A name may hold the time: keep "Next:" the name Record would give now. Only a new
            // base name is worth looking for in the folder (once for each take already named so).
            if (recording == null && settings.startingBaseName() != shownBaseName) refreshNextName()
            handler.postDelayed(this, TICK_MS)
        }
    }

    /** The base name "Next:" shows, which the next take gets; null until shown. */
    private var shownBaseName: String? = null

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = onDevicesChanged()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = onDevicesChanged()
    }

    private val requestRuntimePerms = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        requesting = false
        if (!hasCapturePermissions()) Toast.makeText(this, R.string.permissions_needed, Toast.LENGTH_LONG).show()
        advanceSetup()
    }

    private val allFilesAccessLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { refreshUi(); advanceSetup() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        welcomeShown = savedInstanceState?.getBoolean(STATE_WELCOME_SHOWN) ?: false
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        settings = Settings(this)
        VideoRecording.guardAgainstCrashes()
        camera = CameraController(this) { message, closed -> runOnUiThread { onCameraError(message, closed) } }

        binding.spectrumView.source = { out -> (recording != null || monitor != null) && analyzer.takeBandsInto(out) }
        binding.recordButton.setOnClickListener { onRecordPressed() }
        binding.pauseButton.setOnClickListener { onPausePressed() }
        binding.settingsButton.setOnClickListener {
            if (recording == null) startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.flipButton.setOnClickListener { flipCamera() }
        binding.flipButton.describe(R.string.flip_camera)
        binding.settingsButton.describe(R.string.settings)
        binding.lockButton.setOnClickListener {
            camera.setLocked(!camera.locked)
            refreshLockButton()
        }
        binding.inputRow.setOnClickListener { showInputPicker() }
        binding.soundValue.setOnClickListener { showRatePicker() }
        binding.nameValue.setOnClickListener { if (recording == null) showNameDialog() }
        binding.storageNote.setOnClickListener { openAllFilesAccess() }
        binding.preview.setOnClickListener {
            // The panel covers the lower part of the picture: tap to see all of it while framing.
            binding.panel.visibility = if (binding.panel.visibility == View.VISIBLE) View.INVISIBLE else View.VISIBLE
        }
        binding.preview.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {}

            // Made, or of the size asked for (openCamera): what the camera may open into.
            override fun surfaceChanged(holder: SurfaceHolder, pixelFormat: Int, width: Int, height: Int) = openCamera()

            // The camera must have let go of the surface before this returns (up to a few seconds,
            // CameraController.close). A take can't go on without it: this comes as the screen
            // leaves, which ends a take anyway (onStop).
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                stopRecording()
                cameraOpen = false
                camera.close()
            }
        })
        binding.screen.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitPreview() }
        // Edge-to-edge (targetSdk 35): keep the controls clear of the status and navigation bars.
        val topBarPadding = binding.topBar.paddingTop
        val panelPadding = binding.panel.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.screen) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            topInset = bars.top
            binding.topBar.updatePadding(top = topBarPadding + bars.top, left = bars.left, right = bars.right)
            binding.panel.updatePadding(bottom = panelPadding + bars.bottom)
            fitPreview()
            insets
        }
        setupGainControl()

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                val turn = AvTiming.buttonTurn(buttonTurn, if (orientation == ORIENTATION_UNKNOWN) -1 else orientation)
                if (turn != buttonTurn) {
                    buttonTurn = turn
                    turnButtons()
                }
            }
        }

        supportFragmentManager.setFragmentResultListener(DirectoryPickerDialog.REQUEST_KEY, this) { _, result ->
            settings.saveDirectory = DirectoryPickerDialog.pathOf(result)
            refreshUi()
            // The first run is complete only once nothing is missing, which setting up decides.
            advanceSetup()
        }
    }

    override fun onStart() {
        super.onStart()
        audioManager().registerAudioDeviceCallback(deviceCallback, handler)
        orientationListener.enable()
        handler.post(timerTick)
        if (!leftForSettings) {
            // Not while a request is out: its answer is still to come, for this visit.
            if (!requesting) permissionsAsked = false
            storageOffered = false
        }
        openCamera()
        startedScreen = java.lang.ref.WeakReference(this)
        checkUnfinished()
    }

    override fun onResume() {
        super.onResume()
        // Back from the settings screen (or it never left: some builds' finish at once).
        leftForSettings = false
        refreshUi()
        advanceSetup()
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(timerTick)
        audioManager().unregisterAudioDeviceCallback(deviceCallback)
        orientationListener.disable()
        if (startedScreen?.get() === this) startedScreen = null
        handler.removeCallbacks(listenAgain)
        stopMonitor()
        // Android takes the camera from an app out of sight: end the recording now, keeping it.
        if (recording != null) stopRecording() else closeCamera()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // A recreated screen goes on with the step that was due, not the welcome again.
        outState.putBoolean(STATE_WELCOME_SHOWN, welcomeShown)
    }

    override fun onDestroy() {
        // Not leaked across a recreation: the new screen's advanceSetup() raises it again.
        setupDialog?.dismiss()
        // Not answered, so the new screen's checkUnfinished() asks again.
        cutOffDialog?.dismiss()
        cutOffDialog = null
        super.onDestroy()
        thread(name = "camera-release") { camera.release() }
        // What is queued (the last monitor let go of) still runs; then its thread ends.
        monitorWork.shutdown()
    }

    // --- camera -----------------------------------------------------------------

    private fun hasCapturePermissions(): Boolean =
        PermissionUtil.hasCameraPermission(this) && PermissionUtil.hasMicPermission(this)

    /**
     * Opens the camera the settings name into the preview, unless it is open already. The camera's
     * preview stream takes the size its surface has, which `setFixedSize` fixes, whatever the
     * view's size: the size of the preview's frames is asked for first (before the surface is
     * made, when it isn't yet), and the camera opens once the surface has it ([previewSurfaceIs];
     * [SurfaceHolder.Callback.surfaceChanged] calls this again when it does). Meanwhile the camera
     * that was open (the other lens's) is closed, rather than stream into a surface being remade.
     */
    private fun openCamera() {
        if (cameraOpen || !hasCapturePermissions()) return
        val holder = binding.preview.holder
        val f = PictureFormat.resolve(this, settings)
        if (f == null) {
            // Said once, when there is a preview for the camera to be missing from.
            if (holder.surface.isValid) Toast.makeText(this, R.string.no_camera, Toast.LENGTH_LONG).show()
            return
        }
        format = f
        fitPreview()
        val size = f.camera.previewSize(f.size)
        holder.setFixedSize(size.width, size.height) // nothing if asked for already
        if (!previewSurfaceIs(size)) {
            camera.closeSoon()
            if (holder.surface.isValid) {
                val frame = holder.surfaceFrame
                android.util.Log.i(LOG_TAG, "Preview: its surface is ${frame.width()}x${frame.height()}; waiting for ${size.width}x${size.height}")
            }
            return
        }
        cameraOpen = true
        camera.open(f, holder.surface, stabilization = settings.stabilization, mirrorPreview = settings.mirrorFrontPreview) {
            runOnUiThread { refreshLockButton() }
        }
        refreshUi()
    }

    /** Whether the preview's surface is there, and of [size]. */
    private fun previewSurfaceIs(size: VideoSize): Boolean {
        val holder = binding.preview.holder
        if (!holder.surface.isValid) return false
        val frame = holder.surfaceFrame
        return frame.width() == size.width && frame.height() == size.height
    }

    /** Closes the camera, whatever state it is in (closing a closed one does nothing), in order with its opening again. */
    private fun closeCamera() {
        cameraOpen = false
        camera.closeSoon()
    }

    private fun flipCamera() {
        if (recording != null) return
        val other = if (settings.lensFacing == CameraCharacteristics.LENS_FACING_BACK)
            CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        if (!CameraCatalog.hasOther(this, settings.lensFacing)) return
        settings.lensFacing = other
        cameraOpen = false
        openCamera()
    }

    /**
     * The camera reported [message]. When it is [closed], a recording can't go on (it is stopped
     * and saved) and the next Record opens the camera again; otherwise it was only a request the
     * camera refused, and everything goes on.
     */
    private fun onCameraError(message: String, closed: Boolean) {
        if (closed) cameraOpen = false
        if (closed && recording != null) {
            stopRecording(error = message)
        } else {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
        refreshLockButton()
    }

    /**
     * Sizes the preview to the video's shape, as wide as the screen allows, from the top. The
     * camera's frames come sideways (the sensor's orientation), marked to be turned upright on a
     * portrait screen, which the screen's compositor does: the preview's shape is the video's,
     * turned.
     */
    private fun fitPreview() {
        val f = format ?: return
        val w = binding.screen.width
        val h = binding.screen.height - topInset
        if (w == 0 || h <= 0) return
        val sideways = f.camera.sensorOrientation % 180 != 0
        val aspect = if (sideways) f.size.height.toDouble() / f.size.width else f.size.width.toDouble() / f.size.height
        var pw = w
        var ph = (w / aspect).toInt()
        if (ph > h) {
            ph = h
            pw = (h * aspect).toInt()
        }
        val lp = binding.preview.layoutParams as androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams
        if (lp.width != pw || lp.height != ph || lp.topMargin != topInset) {
            lp.width = pw
            lp.height = ph
            lp.topMargin = topInset
            binding.preview.layoutParams = lp
        }
    }

    private fun refreshLockButton() {
        val locked = camera.locked
        binding.lockButton.setImageResource(if (locked) R.drawable.ic_cam_lock else R.drawable.ic_cam_lock_open)
        binding.lockButton.imageTintList = if (locked) ColorStateList.valueOf(getColor(R.color.locked_tint)) else null
        binding.lockButton.describe(if (locked) R.string.unlock else R.string.lock)
    }

    /**
     * Turns the controls to stay upright however the phone is held ([buttonTurn]), the shorter way
     * round. The screen stays portrait, as in the phone's own camera: only the icons turn, the
     * words don't, which is why the controls are icons.
     */
    private fun turnButtons() {
        val upright = -buttonTurn.toFloat()
        for (b in listOf(binding.lockButton, binding.flipButton, binding.settingsButton, binding.pauseButton, binding.recordButton)) {
            val target = AvTiming.nearestRotation(b.rotation, upright)
            if (b.isShown) {
                b.animate().rotation(target).setDuration(TURN_MS).start()
            } else {
                // Not seen (the panel hidden, Pause while idle): turned at once, ready when shown.
                b.animate().cancel()
                b.rotation = target
            }
        }
    }

    /** Names an icon button: for TalkBack, and as the tooltip a long press shows. */
    private fun ImageButton.describe(@StringRes text: Int) {
        val s = getString(text)
        contentDescription = s
        tooltipText = s
    }

    /** Ends the line with the ▾ that says tapping it opens a choice, while it does ([on]). */
    private fun TextView.markChoice(on: Boolean) {
        if ((compoundDrawablesRelative[2] != null) == on) return
        setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, if (on) R.drawable.ic_drop_down else 0, 0)
    }

    /** Enables or disables an icon button, dimmed while it can't be used: an icon has no look of its own for that. */
    private fun ImageButton.setUsable(on: Boolean) {
        isEnabled = on
        alpha = if (on) 1f else DISABLED_ALPHA
    }

    // --- input device (as the voice recorder chooses it) -----------------------

    private fun showInputPicker() = InputPicker.show(this, settings.inputDeviceKey, ::applyInput)

    private fun applyInput(key: String) {
        settings.inputDeviceKey = key
        recording?.let { rec ->
            when (val resolved = InputDevices.resolve(this, key)) {
                is InputDevices.Resolved.Device -> rec.preferredInput = resolved.info
                InputDevices.Resolved.Automatic -> rec.preferredInput = null
                InputDevices.Resolved.Unavailable -> stopRecording(reason = getString(R.string.input_lost, InputDevices.labelFromKey(key)))
            }
        }
        refreshUi()
    }

    private fun onDevicesChanged() {
        val key = settings.inputDeviceKey
        // The chosen input went while recording: Android would carry on with the phone's own
        // mic. Stop there and keep what was recorded instead.
        if (recording != null && !stopping && InputDevices.isUnavailable(InputDevices.options(this), key)) {
            stopRecording(reason = getString(R.string.input_lost, InputDevices.labelFromKey(key)))
        }
        refreshUi()
    }

    // --- sample rate ------------------------------------------------------------

    private fun showRatePicker() {
        if (recording != null) return
        val spec = settings.audioSpec()
        val rates = SampleRateSupport.supported(AudioFormat.M4A, spec.channels)
        val native = InputDevices.effective(InputDevices.options(this), settings.inputDeviceKey)?.sampleRates.orEmpty()
        val labels = rates.map { rate ->
            val label = AudioFormatSpec.hzLabel(rate)
            if (rate in native) getString(R.string.rate_native, label) else label
        }
        chooseOne(R.string.rate_picker_title, labels, rates.indexOf(spec.sampleRate)) {
            settings.sampleRate = rates[it]
            refreshUi()
        }
    }

    // --- gain -------------------------------------------------------------------

    private fun setupGainControl() {
        binding.gainSlider.max = Gain.MAX_DB - Gain.MIN_DB
        binding.gainSlider.progress = settings.gainDb - Gain.MIN_DB
        binding.gainValue.text = Gain.label(settings.gainDb)
        binding.gainSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) = applyGain(progress + Gain.MIN_DB)
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        binding.gainValue.setOnClickListener {
            if (settings.gainDb == 0) return@setOnClickListener
            binding.gainSlider.progress = -Gain.MIN_DB // fires onProgressChanged -> applyGain(0)
            Toast.makeText(this, R.string.gain_reset, Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyGain(db: Int) {
        settings.gainDb = db
        recording?.gainDb = db
        monitor?.gainDb = db
        binding.gainValue.text = Gain.label(db)
    }

    // --- file name --------------------------------------------------------------

    private fun showNameDialog() {
        val field = AutoCompleteTextView(this).apply {
            setText(settings.startingBaseName())
            hint = getString(R.string.name_hint)
            setSingleLine()
            setAdapter(ArrayAdapter(this@MainActivity, android.R.layout.simple_dropdown_item_1line, settings.recentBaseNames))
            threshold = 1
            setOnClickListener { if (adapter.count > 0) showDropDown() }
        }
        val box = FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.name_title)
            .setView(box)
            .setPositiveButton(R.string.ok) { _, _ ->
                settings.nextBaseName = cleanName(field.text.toString()).ifEmpty { null }
                refreshUi()
            }
            .setNeutralButton(R.string.name_fresh) { _, _ ->
                settings.nextBaseName = settings.suggestedBaseName()
                refreshUi()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** [raw] without characters a file name can't hold. */
    private fun cleanName(raw: String): String = raw.trim().replace(Regex("[\\\\/:*?\"<>|]"), "_")

    /**
     * The files the next video will be: `<name>.mp4` in [dir], and `<name>.wav` if the sound is
     * kept as WAV too (beside it where Android allows: [wavDirectory]), with `_2`, `_3`, … added
     * until neither exists, so no take overwrites another.
     */
    private fun nextFiles(dir: File, base: String): Pair<File, File?> {
        val wavDir = if (settings.saveWav) wavDirectory(dir) else null
        val name = StorageUtil.nextAvailableName(base, "mp4") { candidate ->
            File(dir, candidate).exists() || (wavDir != null && File(wavDir, candidate.removeSuffix(".mp4") + ".wav").exists())
        }
        return File(dir, name) to wavDir?.let { File(it, name.removeSuffix(".mp4") + ".wav") }
    }

    /** Where the WAV of a video in [videoDir] goes ([SaveFolders.wavDirectory]). */
    private fun wavDirectory(videoDir: File): File = SaveFolders.wavDirectory(
        videoDir,
        Environment.getExternalStorageDirectory(),
        mayWriteAnywhere = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || PermissionUtil.hasStoragePermission(this),
        audioFolder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Environment.DIRECTORY_RECORDINGS else Environment.DIRECTORY_MUSIC,
    )

    // --- recording --------------------------------------------------------------

    private fun onRecordPressed() {
        if (checkingUnfinished) {
            // It may be looking at the very name the take would get.
            Toast.makeText(this, R.string.cut_off_checking, Toast.LENGTH_SHORT).show()
            return
        }
        if (stopping) return
        if (recording != null) {
            stopRecording()
            return
        }
        if (!hasCapturePermissions()) {
            // Asked for: whatever was answered before, the user wants to record now.
            permissionsAsked = false
            advanceSetup()
            return
        }
        val f = format
        if (f == null || !cameraOpen) {
            openCamera()
            return
        }
        val setup = captureSetup()
        // The chosen input must be there: never record from the phone's mic in its place.
        val input = when (val resolved = setup.input) {
            is InputDevices.Resolved.Device -> resolved.info
            InputDevices.Resolved.Automatic -> null
            InputDevices.Resolved.Unavailable -> {
                AlertDialog.Builder(this)
                    .setTitle(R.string.input_missing_title)
                    .setMessage(getString(R.string.input_missing_message, InputDevices.labelFromKey(settings.inputDeviceKey)))
                    .setPositiveButton(R.string.choose_input) { _, _ -> showInputPicker() }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
                return
            }
        }
        val dir = settings.saveDirectoryFile()
        val free = StorageUtil.freeBytes(dir)
        if (free < 2 * lowSpaceBytes(f)) {
            Toast.makeText(this, getString(R.string.storage_too_full, StorageUtil.formatBytes(free)), Toast.LENGTH_LONG).show()
            return
        }
        dir.mkdirs()
        // The name on the screen, which may hold the time it was shown (up to a second ago).
        val base = shownBaseName ?: settings.startingBaseName()
        val (file, wavFile) = nextFiles(dir, base)
        wavFile?.parentFile?.mkdirs()
        val audioSource = setup.source
        // The way the controls stand: what the user sees, by the same rule, the phone flat on a
        // table (filming something on it) taken as held the way it last was.
        val hint = AvTiming.orientationHint(f.camera.sensorOrientation, buttonTurn, f.camera.frontFacing)
        val spec = setup.spec
        // A priming measurement's codecs must be gone before the take's start.
        AacPrimingStore.cancelRunning(waitMs = PRIMING_CANCEL_MS)
        // The input is the take's now: some take one reader at a time.
        stopMonitor()
        awaitMonitorStopped()
        var made: VideoRecording? = null
        val rec = try {
            VideoRecording(
                camera, f, spec, file, wavFile, analyzer, settings.gainDb, input, audioSource, hint,
                aacPrimingFrames = { encoder -> AacPrimingStore.frames(settings, spec, encoder) },
                // Kept until the take ends: what is left if the app dies first (checkUnfinished).
                onFileMade = { settings.addUnfinished(it) },
                card = cardAnswerFor(dir),
            ).also { r ->
                made = r
                // What failed comes back in the report, from the part that failed.
                r.onFailed = { runOnUiThread { if (recording === r) stopRecording() } }
                r.onRoutingChanged = { runOnUiThread { if (recording === r) refreshRouting() } }
                r.start { message -> runOnUiThread { if (recording === r) stopRecording(error = message) } }
            }
        } catch (t: Throwable) {
            // A take that didn't start has deleted what it made.
            made?.let { settings.forgetUnfinished(it.notedFiles) }
            Toast.makeText(this, getString(R.string.start_failed, t.message ?: t.toString()), Toast.LENGTH_LONG).show()
            refreshUi() // the level meter listens again
            return
        }
        settings.rememberBaseName(base)
        settings.nextBaseName = null
        recording = rec
        // The last take's message is done with, now that another take has started (not on a
        // Record that started none): this one's comes when it ends.
        message?.dismiss()
        recordingStartedAt = SystemClock.elapsedRealtime()
        binding.nameValue.setTextIfChanged(getString(R.string.recording_to, file.name))
        lastSpaceCheckMs = 0L
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding.spectrumView.setActive(true)
        // No picture within a few seconds: the camera isn't drawing into the encoder.
        handler.postDelayed({
            if (recording === rec && !rec.pictureStarted) stopRecording(error = getString(R.string.no_picture))
        }, PICTURE_WAIT_MS)
        refreshUi()
    }

    /** Pauses the take, or goes on with it. */
    private fun onPausePressed() {
        val rec = recording ?: return
        if (stopping) return
        if (rec.paused) rec.resume() else if (!rec.pause()) Toast.makeText(this, R.string.cant_pause_yet, Toast.LENGTH_SHORT).show()
        refreshUi()
    }

    /**
     * Ends the recording and saves it, off the main thread (finishing the files takes a moment),
     * and says how it went. [reason], when given, is a whole sentence saying why it was stopped
     * early (the input went, the storage filled); [error], a bare message saying what failed (the
     * camera's), which the result puts in a sentence. Without [error], what the recording itself
     * reports as failed is said.
     */
    private fun stopRecording(reason: String? = null, error: String? = null) {
        val rec = recording ?: return
        if (stopping) return
        stopping = true
        refreshUi()
        thread(name = "stop-recording") {
            val report = rec.stop()
            forgetEnded(rec, report)
            runOnUiThread {
                recording = null
                stopping = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                binding.spectrumView.setActive(false)
                analyzer.reset()
                onRecordingStopped(report, reason, error)
                refreshUi()
            }
        }
    }

    private fun onRecordingStopped(report: VideoRecording.Report, reason: String?, error: String?) {
        val failure = error ?: report.error?.let { it.message ?: it.toString() }
        val file = report.files.firstOrNull()
        if (file == null) {
            val why = failure ?: reason ?: getString(R.string.no_picture)
            showMessage(getString(R.string.nothing_recorded, why), Snackbar.LENGTH_LONG)
            return
        }
        MediaScannerConnection.scanFile(this, (report.files + report.wavFiles).map { it.absolutePath }.toTypedArray(), null, null)
        val length = formatTime(report.durationUs / 1000)
        val lines = mutableListOf(
            if (report.wavFiles.isNotEmpty()) getString(R.string.saved_with_wav, file.name, length)
            else getString(R.string.saved, file.name, length)
        )
        if (report.files.size > 1) {
            lines.add(getString(R.string.saved_in_parts, report.files.drop(1).joinToString(", ") { it.name }))
        }
        if (report.wavFiles.size > 1) {
            lines.add(getString(R.string.wav_in_parts, report.wavFiles.drop(1).joinToString(", ") { it.name }))
        }
        report.wavError?.let { lines.add(getString(R.string.wav_failed, (it.message ?: it.toString()).trimEnd('.', ' '))) }
        if (report.wavSilencedUs > 0) {
            lines.add(getString(R.string.wav_fell_behind, String.format(Locale.getDefault(), "%.1f", maxOf(report.wavSilencedUs / 1e6, 0.1))))
        }
        report.wavFiles.firstOrNull()?.parentFile?.takeIf { it != file.parentFile }?.let { wavDir ->
            val shown = try {
                wavDir.toRelativeString(Environment.getExternalStorageDirectory())
            } catch (_: IllegalArgumentException) {
                wavDir.absolutePath
            }
            lines.add(getString(R.string.wav_elsewhere, shown))
        }
        reason?.let { lines.add(it) }
        // The sentence ends the message itself: no second full stop.
        failure?.let { lines.add(getString(R.string.recording_error, it.trimEnd('.', ' '))) }
        when (report.clips.clippedAt) {
            ClippedAt.INPUT -> lines.add(getString(R.string.clipped_input))
            ClippedAt.GAIN -> lines.add(getString(R.string.clipped_gain))
            ClippedAt.BOTH -> lines.add(getString(R.string.clipped_both))
            null -> {}
        }
        if (!report.timedExactly) lines.add(getString(R.string.timed_estimate))
        showMessage(lines.joinToString("\n"), Snackbar.LENGTH_INDEFINITE, play = file)
    }

    /** The message after the last take, while it shows. */
    private var message: Snackbar? = null

    /**
     * Shows [text] after a take for [duration] (`Snackbar.LENGTH_*`; indefinite: until closed),
     * with a Play button for the video [play], if given; one shown already gives way to it. It
     * stands above the panel, covering none of the controls (at the bottom while the panel is
     * hidden), and closes when tapped or swiped away (the screen is a CoordinatorLayout), or as
     * the next take starts.
     */
    private fun showMessage(text: String, duration: Int, play: File? = null) {
        message = Snackbar.make(binding.screen, text, duration).apply {
            anchorView = binding.panel.takeIf { it.visibility == View.VISIBLE }
            play?.let { file -> setAction(R.string.play) { play(file) } }
            view.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.maxLines = 8
            view.setOnClickListener { dismiss() }
            addCallback(object : Snackbar.Callback() {
                override fun onDismissed(bar: Snackbar, event: Int) {
                    if (message === bar) message = null
                }
            })
            show()
        }
    }

    private fun play(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.no_player, Toast.LENGTH_SHORT).show()
        }
    }

    // --- screen state ------------------------------------------------------------

    private fun refreshRecordingState() {
        val rec = recording
        // The take's own length: what is paused isn't in it.
        val ms = if (rec != null) SystemClock.elapsedRealtime() - recordingStartedAt - rec.pausedMs() else 0L
        // Stopped while there is room to end the file whole (an ordinary MP4, not one to finish later).
        if (rec != null && !stopping && ms - lastSpaceCheckMs >= SPACE_CHECK_MS) {
            lastSpaceCheckMs = ms
            if (StorageUtil.freeBytes(settings.saveDirectoryFile()) < lowSpaceBytes(rec.format)) {
                stopRecording(reason = getString(R.string.storage_full))
            }
        }
        binding.timer.setTextIfChanged(formatTime(ms))
        binding.recordingBadge.setTextIfChanged(
            when {
                rec == null -> ""
                rec.paused -> "❚❚ " + formatTime(ms)
                else -> "● " + formatTime(ms)
            }
        )
        val now = SystemClock.elapsedRealtime()
        val clips = rec?.clips ?: monitor?.clips
        binding.clipInput.visibility = if (clips?.input?.within(now, CLIP_HOLD_MS) == true) View.VISIBLE else View.INVISIBLE
        binding.clipGain.visibility = if (clips?.gain?.within(now, CLIP_HOLD_MS) == true) View.VISIBLE else View.INVISIBLE
    }

    /**
     * Shows where the sound is really coming from while recording, and whether that is the input
     * chosen. Called when that can change (the take starts or stops, Android re-routes it, a device
     * comes or goes), not on the timer: each look asks Android for its devices.
     */
    private fun refreshRouting() {
        val rec = recording
        val routed = rec?.routedInputLabel ?: monitor?.routedInputLabel
        if (routed == null) {
            binding.inputRouted.visibility = View.GONE
            return
        }
        val wanted = settings.inputDeviceKey
        val matched = wanted.isEmpty() || InputDevices.match(InputDevices.options(this), wanted)?.label == routed
        val text = when {
            rec != null && matched -> R.string.input_routed
            rec != null -> R.string.input_routed_mismatch
            matched -> R.string.input_listening
            else -> R.string.input_listening_mismatch
        }
        binding.inputRouted.setTextIfChanged(getString(text, routed))
        binding.inputRouted.visibility = View.VISIBLE
    }

    /**
     * What is known of whether [dir]'s card holds files of 4 GiB, for a take there
     * ([CardFiles.answerFor]: its mount, or what an earlier take found); null if [dir] isn't on
     * a removable card.
     */
    private fun cardAnswerFor(dir: File): CardAnswer? {
        val known = SaveFolders.cardKnown(dir, settings) ?: return null
        val card = known.id ?: dir.path
        val answer = CardFiles.answerFor(
            known,
            noAnswer = { why, yesStands ->
                val then = if (yesStands) "the yes believed stands" else "the file splits as on FAT32"
                android.util.Log.i(LOG_TAG, "Card $card: a try couldn't tell ($why); $then")
            },
        ) { key, big ->
            android.util.Log.i(LOG_TAG, "Card $card: found that it ${if (big) "holds" else "can't hold"} files of 4 GiB")
            if (key != null) settings.rememberCard(key, big)
        }
        // Phone check 9 reads this (or the settings screen's Card row): whether the app's own
        // mount table names the card.
        android.util.Log.i(LOG_TAG, "Take on card $card: big files ${answer.bigFiles ?: "not known"}; ${answer.from}")
        return answer
    }

    // --- takes cut off ----------------------------------------------------------

    /** The question [offerToFinish] put, while it waits for an answer. */
    private var cutOffDialog: AlertDialog? = null

    /**
     * Whether the volume [file] is on is in, and readable: if so, a file not there is gone. A
     * path on no volume (a card taken out) is `MEDIA_UNKNOWN`: not mounted.
     */
    private fun volumeMounted(file: File): Boolean =
        Environment.getExternalStorageState(file).let { it == Environment.MEDIA_MOUNTED || it == Environment.MEDIA_MOUNTED_READ_ONLY }

    /**
     * After a take: its files are forgotten ([Settings.unfinishedFiles]) if it ended whole; if
     * something went wrong ending it, only those found whole or gone, so that the next screen
     * offers to finish what a failed stop left cut off (the storage full, say).
     */
    private fun forgetEnded(rec: VideoRecording, report: VideoRecording.Report) {
        val files = rec.notedFiles
        if (report.error == null && report.wavError == null) {
            settings.forgetUnfinished(files)
            return
        }
        val fates = files.associateWith { TakeRepair.fate(TakeRepair.inspect(it, ::volumeMounted)) }
        settings.forgetUnfinished(files.filter { fates[it] == TakeRepair.Fate.FORGET })
        // Cut off, or out of reach: the next screen looks again.
        if (fates.values.any { it != TakeRepair.Fate.FORGET }) unfinishedAnswered = false
    }

    /**
     * Looks at the files of takes the app died during, or whose stop failed
     * ([Settings.unfinishedFiles]), off the main thread: if any were left cut off, or with
     * nothing in them, asks whether to finish them ([offerToFinish]); those whole, gone or not
     * this app's are forgotten, and those out of reach (a card out) kept for another time. Each
     * time the screen comes up, until answered; never while a take is under way, whose own files
     * are noted too, and Record waits for it ([checkingUnfinished]).
     */
    private fun checkUnfinished() {
        // Found, but not yet asked about in this screen (it was recreated, say).
        pendingOffer?.let { (files, states) ->
            if (cutOffDialog == null) offerToFinish(files, states)
            return
        }
        if (unfinishedAnswered || checkingUnfinished) return
        if (VideoRecording.underWay || recording != null || stopping) return
        val files = settings.unfinishedFiles.map { File(it) }
        if (files.isEmpty()) {
            unfinishedAnswered = true
            return
        }
        checkingUnfinished = true
        val mounted = ::volumeMounted
        thread(name = "unfinished-check") {
            // A failure here must not come back at every start: then nothing more is asked.
            val states = try {
                files.associateWith { TakeRepair.inspect(it, mounted) }
            } catch (_: Throwable) {
                null
            }
            runOnUiThread {
                checkingUnfinished = false
                if (states == null) {
                    unfinishedAnswered = true
                    return@runOnUiThread
                }
                val fates = states.mapValues { TakeRepair.fate(it.value) }
                settings.forgetUnfinished(files.filter { fates[it] == TakeRepair.Fate.FORGET })
                val toFinish = files.filter { fates[it] == TakeRepair.Fate.OFFER }
                when {
                    // Asked in whichever screen is up now: the one that looked may be gone.
                    toFinish.isNotEmpty() -> {
                        pendingOffer = toFinish to states
                        startedScreen?.get()?.checkUnfinished()
                    }
                    // Out of reach: looked at again the next time the screen comes up.
                    fates.values.none { it == TakeRepair.Fate.KEEP } -> unfinishedAnswered = true
                }
            }
        }
    }

    /**
     * Asks whether to finish [files], what [checkUnfinished] found cut off or empty ([states]):
     * Finish makes the cut-off ones whole and removes the empty ones; Leave forgets them, as they
     * are. It must be answered: a screen recreated under it asks again.
     */
    private fun offerToFinish(files: List<File>, states: Map<File, FileState>) {
        if (isFinishing || isDestroyed) return
        val cut = files.filter { states[it] == FileState.CUT_OFF }
        val empty = files.filter { states[it] == FileState.EMPTY }
        val message = listOfNotNull(
            cut.takeIf { it.isNotEmpty() }?.let { getString(R.string.cut_off_message, it.joinToString(", ") { f -> f.name }) },
            empty.takeIf { it.isNotEmpty() }?.let { getString(R.string.cut_off_empty, it.joinToString(", ") { f -> f.name }) },
        ).joinToString("\n\n")
        cutOffDialog = AlertDialog.Builder(this)
            .setTitle(if (cut.isNotEmpty()) R.string.cut_off_title else R.string.cut_off_empty_title)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(if (cut.isNotEmpty()) R.string.cut_off_finish else R.string.cut_off_remove) { _, _ ->
                answered()
                finishCutOff(files)
            }
            .setNegativeButton(R.string.cut_off_leave) { _, _ ->
                answered()
                settings.forgetUnfinished(files)
            }
            .show()
    }

    private fun answered() {
        unfinishedAnswered = true
        pendingOffer = null
        cutOffDialog = null
    }

    /** Finishes [files] ([TakeRepair.finish]) off the main thread, and says how it went. */
    private fun finishCutOff(files: List<File>) {
        val app = applicationContext
        val mounted = ::volumeMounted
        thread(name = "finish-cut-off") {
            val finished = ArrayList<File>()
            val failed = ArrayList<String>()
            for (f in files) {
                try {
                    when (TakeRepair.finish(f, mounted)) {
                        FileState.CUT_OFF -> finished.add(f)
                        FileState.UNREACHABLE -> {
                            // Its card out since the question: asked again when it can be reached.
                            unfinishedAnswered = false
                            failed.add(app.getString(R.string.cut_off_unreachable, f.name))
                            continue
                        }
                        else -> {}
                    }
                    settings.forgetUnfinished(listOf(f))
                } catch (t: Throwable) {
                    // Kept: offered again on the next start. The file plays as it did.
                    failed.add(app.getString(R.string.cut_off_failed, f.name, (t.message ?: t.toString()).trimEnd('.', ' ')))
                }
            }
            // The gallery's idea of them (length, or that they are gone) follows.
            MediaScannerConnection.scanFile(app, files.map { it.absolutePath }.toTypedArray(), null, null)
            val lines = listOfNotNull(finished.takeIf { it.isNotEmpty() }?.let { app.getString(R.string.cut_off_done, it.joinToString(", ") { f -> f.name }) }) + failed
            if (lines.isNotEmpty()) runOnUiThread { Toast.makeText(app, lines.joinToString("\n"), Toast.LENGTH_LONG).show() }
        }
    }

    // --- the level before recording ---------------------------------------------

    /** What a take records with, and the meter listens with, as the settings are now. */
    private class CaptureSetup(val spec: AudioFormatSpec, val source: Int, val input: InputDevices.Resolved)

    /** The settings' [CaptureSetup] now: worked out in one place, so the meter hears what the take will. */
    private fun captureSetup() = CaptureSetup(
        settings.audioSpec(),
        CaptureSource.androidSource(settings.captureSource, CaptureSource.unprocessedSupported(this)),
        InputDevices.resolve(this, settings.inputDeviceKey),
    )

    /** Listening to the input before a take, for the meter and the clip lights (nothing kept); null when not. */
    private var monitor: InputReader? = null

    /** What [monitor] listens with: it starts afresh when this changes. */
    private var monitorKey: String? = null

    /**
     * Where monitors are opened, started, stopped and let go of: off the main thread (an
     * `AudioRecord` takes a moment to make, longer from a USB input, and stopping one waits for
     * its thread), one at a time, in order, so each lets go of the input before the next, or a
     * take, takes it.
     */
    private val monitorWork = Executors.newSingleThreadExecutor { r -> Thread(r, "level-monitor-control") }

    /** Listens again after the input failed under [monitor] (audio restarted, say), or wouldn't open. */
    private val listenAgain = Runnable { refreshMonitor() }

    /** How long until [listenAgain]: doubling while the input keeps failing, back to the least once it gives sound. */
    private var listenAgainMs = MONITOR_RETRY_MS

    /**
     * Listens to the input while the screen is up and no take is recording (if the level is to be
     * shown before recording), as the take would: the rate, channels, processing and input set
     * now. Called whenever the screen is brought up to date, which is whenever any of those can
     * change.
     */
    private fun refreshMonitor() {
        val wanted = recording == null && !stopping && settings.monitorLevel && PermissionUtil.hasMicPermission(this) &&
            lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
        val setup = if (wanted) captureSetup() else null
        if (setup == null || setup.input == InputDevices.Resolved.Unavailable) {
            stopMonitor()
            return
        }
        val device = (setup.input as? InputDevices.Resolved.Device)?.info
        val key = "${setup.spec.sampleRate}:${setup.spec.channels}:${setup.source}:${device?.id}"
        if (monitor != null && key == monitorKey) return
        stopMonitor()
        val m = InputReader(setup.spec, device, setup.source, analyzer, settings.gainDb, threadName = "level-monitor")
        m.onRoutingChanged = { if (monitor === m) refreshRouting() }
        monitor = m
        monitorKey = key
        binding.spectrumView.setActive(true)
        // The input died under it (audio restarted, a mic gone) or wouldn't open (still coming
        // back): listen afresh in a while, rather than leave the meter still for the visit.
        val failed = { runOnUiThread { if (monitor === m) listenAgainLater() } }
        monitorWork.execute {
            try {
                m.open()
                var heard = false
                m.start(
                    deliver = { _, _, _ ->
                        if (!heard) {
                            heard = true
                            runOnUiThread { if (monitor === m) listenAgainMs = MONITOR_RETRY_MS }
                        }
                    },
                    onFailed = failed,
                )
            } catch (_: Throwable) {
                m.release()
                failed()
            }
        }
    }

    /** The input failed under [monitor], or wouldn't open: stop it, and listen again in a while. */
    private fun listenAgainLater() {
        stopMonitor()
        handler.removeCallbacks(listenAgain)
        handler.postDelayed(listenAgain, listenAgainMs)
        listenAgainMs = minOf(listenAgainMs * 2, MONITOR_RETRY_MAX_MS)
    }

    /** Stops [monitor]: at once on the screen, its input let go of in the background ([awaitMonitorStopped]). */
    private fun stopMonitor() {
        val m = monitor ?: return
        monitor = null
        monitorKey = null
        monitorWork.execute {
            m.stop()
            m.release()
        }
        if (recording == null) binding.spectrumView.setActive(false)
        refreshRouting()
    }

    /** Waits, a moment at most, for every monitor stopped to have let go of the input: a take is to have it. */
    private fun awaitMonitorStopped() {
        try {
            monitorWork.submit {}.get(MONITOR_STOP_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            // Still letting go: the take's own start says whether it can have the input.
        }
    }

    private fun refreshUi() {
        val recordingNow = recording != null
        binding.recordButton.setImageResource(if (recordingNow) R.drawable.ic_cam_stop else R.drawable.ic_cam_record)
        binding.recordButton.describe(if (recordingNow) R.string.stop else R.string.record)
        binding.recordButton.setUsable(!stopping)
        val paused = recording?.paused == true
        binding.pauseButton.visibility = if (recordingNow) View.VISIBLE else View.GONE
        binding.pauseButton.setImageResource(if (paused) R.drawable.ic_cam_resume else R.drawable.ic_cam_pause)
        binding.pauseButton.describe(if (paused) R.string.resume else R.string.pause)
        binding.pauseButton.setUsable(!stopping)
        binding.flipButton.setUsable(!recordingNow && CameraCatalog.hasOther(this, settings.lensFacing))
        binding.settingsButton.setUsable(!recordingNow)
        binding.soundValue.isEnabled = !recordingNow
        binding.soundValue.markChoice(!recordingNow)
        binding.nameValue.isEnabled = !recordingNow
        binding.nameValue.markChoice(!recordingNow)
        binding.storageNote.visibility = if (PermissionUtil.hasStoragePermission(this)) View.GONE else View.VISIBLE

        val options = InputDevices.options(this)
        val key = settings.inputDeviceKey
        binding.inputValue.text = InputDevices.summary(options, key)
        binding.inputValue.setTextColor(
            if (InputDevices.isUnavailable(options, key)) getColor(R.color.warn_red) else 0xFFFFFFFF.toInt()
        )

        val spec = settings.audioSpec()
        val channels = getString(if (spec.channels >= 2) R.string.stereo else R.string.mono).lowercase(Locale.getDefault())
        binding.soundValue.text = "Sound: ${AudioFormatSpec.hzLabel(spec.sampleRate)} · $channels · AAC ${spec.bitrateKbps} kbit/s" +
            if (settings.saveWav) " · + WAV" else ""
        val effective = InputDevices.effective(options, key)
        val advice = InputDevices.rateAdvice(effective, spec.sampleRate, SampleRateSupport.supported(AudioFormat.M4A, spec.channels))
        if (advice != null && effective != null) {
            binding.rateAdvice.text = getString(R.string.rate_advice, effective.label, AudioFormatSpec.hzListLabel(advice.supported))
            binding.rateAdvice.visibility = View.VISIBLE
        } else {
            binding.rateAdvice.visibility = View.GONE
        }

        if (!recordingNow) refreshNextName()

        val f = format
        if (f != null) {
            val left = StorageUtil.freeBytes(settings.saveDirectoryFile()) / bytesPerSecond(f).coerceAtLeast(1)
            binding.statusText.text = getString(
                R.string.status_line,
                "${f.size.label.substringBefore(' ')} · ${f.fps} fps · ${f.bitrateMbps} Mbit/s",
                settings.saveDirectoryFile().name,
                StorageUtil.formatDuration(left),
            )
        }
        refreshMonitor()
        refreshRecordingState()
        refreshRouting()
        // Ahead of Record, for whatever sound format is now set; not beside a take's own codecs.
        if (!recordingNow) AacPrimingStore.refresh(settings, spec)
    }

    /** About how fast a take in [f], with the sound as set, fills the storage. */
    private fun bytesPerSecond(f: PictureFormat): Long {
        val spec = settings.audioSpec()
        val wavBytes = if (settings.saveWav) spec.copy(format = AudioFormat.WAV).bytesPerSecond() else 0L
        return f.bitrateMbps * 1_000_000L / 8 + spec.bytesPerSecond() + wavBytes
    }

    /**
     * The free space below which a take is stopped: enough for the files' indexes and for what
     * is still being written while the take ends (a few seconds of it).
     */
    private fun lowSpaceBytes(f: PictureFormat): Long = LOW_SPACE_MARGIN_BYTES + bytesPerSecond(f) * LOW_SPACE_SECONDS

    /** Shows, as "Next:", the file the next take will be, and remembers its base name for Record. */
    private fun refreshNextName() {
        val base = settings.startingBaseName()
        shownBaseName = base
        val (next, _) = nextFiles(settings.saveDirectoryFile(), base)
        binding.nameValue.setTextIfChanged(getString(R.string.next_file, next.name))
    }

    private fun formatTime(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        else String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
    }

    private fun audioManager(): AudioManager = getSystemService(AUDIO_SERVICE) as AudioManager

    // --- setting up: first run and permissions ---------------------------------

    /** Whether the welcome has been shown on this screen: the first run begins with it. */
    private var welcomeShown = false

    /** Whether the camera and microphone have been asked for since the screen last came into view. */
    private var permissionsAsked = false

    /** Whether All files access has been offered since the screen last came into view. */
    private var storageOffered = false

    /**
     * Whether the screen was left for a settings screen it opened: coming back from it isn't
     * coming into view afresh, and what was just offered there isn't offered again at once.
     */
    private var leftForSettings = false

    /** Whether a permission request is out: its result goes on with the setting up. */
    private var requesting = false

    /** The setting-up dialog showing, if one is. */
    private var setupDialog: AlertDialog? = null

    /**
     * Takes the next step of setting the app up, if one is due and none is under way: the
     * welcome and, on the first run, All files access and the save folder; and, whenever they
     * are missing, the camera and microphone. Permissions are asked for, and All files access
     * offered, once each time the screen comes into view: Android denies a request by itself once
     * the user has denied it for good, and the resume that brings must not ask again, for ever.
     * Every step's dialog and result come back here, so a step left (Back, a screen that gives
     * no result) is taken up again when the screen next comes into view, not lost.
     */
    private fun advanceSetup() {
        if (setupDialog?.isShowing == true || requesting) return
        if (supportFragmentManager.findFragmentByTag(PICKER_TAG) != null) return
        if (!settings.firstRunComplete && !welcomeShown) {
            welcomeShown = true
            showSetupDialog(
                AlertDialog.Builder(this)
                    .setTitle(R.string.welcome_title)
                    .setMessage(R.string.welcome_message)
                    .setPositiveButton(R.string.grant_permissions) { _, _ -> setupDialog = null; advanceSetup() }
                    .setCancelable(false)
            )
            return
        }
        if (!hasCapturePermissions()) {
            if (permissionsAsked) return
            permissionsAsked = true
            val runtime = PermissionUtil.runtimePermissionsToRequest(this)
            if (runtime.isNotEmpty()) {
                requesting = true
                requestRuntimePerms.launch(runtime)
            }
            return
        }
        openCamera()
        if (settings.firstRunComplete) return
        if (PermissionUtil.needsAllFilesAccessScreen() && !storageOffered) {
            storageOffered = true
            showSetupDialog(
                AlertDialog.Builder(this)
                    .setTitle(R.string.all_files_title)
                    .setMessage(R.string.all_files_message)
                    .setPositiveButton(R.string.open_settings) { _, _ -> setupDialog = null; openAllFilesAccess() }
                    .setNegativeButton(R.string.later) { _, _ -> setupDialog = null; advanceSetup() }
            )
            return
        }
        if (settings.saveDirectory != null) {
            settings.firstRunComplete = true
            refreshUi()
            return
        }
        showSetupDialog(
            AlertDialog.Builder(this)
                .setTitle(R.string.choose_save_folder_title)
                .setMessage(R.string.choose_save_folder_message)
                .setPositiveButton(R.string.choose_folder) { _, _ ->
                    setupDialog = null
                    DirectoryPickerDialog.new(Settings.defaultSaveDirectory().absolutePath).show(supportFragmentManager, PICKER_TAG)
                }
                .setNegativeButton(R.string.use_default) { _, _ ->
                    setupDialog = null
                    val dir = Settings.defaultSaveDirectory()
                    dir.mkdirs()
                    settings.saveDirectory = dir.absolutePath
                    settings.firstRunComplete = true
                    refreshUi()
                }
                .setCancelable(false)
        )
    }

    /** Shows a step's dialog; Back on it goes on to the next step. */
    private fun showSetupDialog(builder: AlertDialog.Builder) {
        setupDialog = builder.setOnCancelListener { setupDialog = null; advanceSetup() }.show()
    }

    /**
     * This app's "All files access" switch. A build without that screen may still have the list of
     * every app's switch; failing both, App info; failing even that (some TVs and cars), the user
     * is told where to look.
     */
    private fun openAllFilesAccess() {
        storageOffered = true
        for (intent in listOfNotNull(PermissionUtil.allFilesAccessIntent(this), PermissionUtil.allFilesAccessListIntent())) {
            try {
                allFilesAccessLauncher.launch(intent)
                leftForSettings = true
                return
            } catch (e: RuntimeException) {
                if (!unreachable(e)) throw e
            }
        }
        // No screen to send the user to: setting up goes on without it.
        if (!openAppInfo()) advanceSetup()
    }

    /**
     * App info for this app; or, when the build has no such screen, where to find the switch.
     * Returns whether it opened.
     */
    private fun openAppInfo(): Boolean {
        try {
            startActivity(PermissionUtil.appDetailsIntent(this))
            leftForSettings = true
            return true
        } catch (e: RuntimeException) {
            if (!unreachable(e)) throw e
        }
        Toast.makeText(this, R.string.no_settings_screen, Toast.LENGTH_LONG).show()
        return false
    }

    /** A settings screen the build lacks, or won't let this app open (not exported). */
    private fun unreachable(e: RuntimeException) = e is ActivityNotFoundException || e is SecurityException

    companion object {
        /** The app's tag in the log (`adb logcat -s VideoRecorder`). */
        private const val LOG_TAG = "VideoRecorder"

        /**
         * Whether the takes cut off have been seen to in this process ([checkUnfinished]): none
         * found, or the question answered. A stop that fails makes it false again.
         */
        @Volatile
        private var unfinishedAnswered = false

        /** Whether [checkUnfinished] is looking at the files now: Record waits for it. */
        private var checkingUnfinished = false

        /** What [checkUnfinished] found to ask about, until answered: (the files, what each is). */
        private var pendingOffer: Pair<List<File>, Map<File, FileState>>? = null

        /** The screen in front, if one is: where a question found in the background is asked. */
        private var startedScreen: java.lang.ref.WeakReference<MainActivity>? = null

        private const val TICK_MS = 200L
        /** How soon to listen again after the input failed under the meter, at first; and at the latest. */
        private const val MONITOR_RETRY_MS = 1000L
        private const val MONITOR_RETRY_MAX_MS = 16_000L
        /** How long Record waits for the meter to let go of the input. */
        private const val MONITOR_STOP_WAIT_MS = 1000L
        /** How long the controls take to turn with the phone. */
        private const val TURN_MS = 250L
        /** How faint a control is drawn while it can't be used (Material's disabled opacity). */
        private const val DISABLED_ALPHA = 0.38f
        private const val PICKER_TAG = "dir_picker"
        private const val STATE_WELCOME_SHOWN = "welcomeShown"

        /** How long a CLIP light stays lit after the last clipped buffer. */
        private const val CLIP_HOLD_MS = 1500L
        /** How long the camera has to deliver the first frame once recording starts. */
        private const val PICTURE_WAIT_MS = 6000L

        /**
         * How long Record waits for a cancelled priming measurement to let go of its codecs: one
         * dequeue's timeout and a release, as a rule.
         */
        private const val PRIMING_CANCEL_MS = 300L

        /** How often the free space is checked while recording. */
        private const val SPACE_CHECK_MS = 1000L
        private const val LOW_SPACE_MARGIN_BYTES = 64L shl 20
        private const val LOW_SPACE_SECONDS = 5L
    }
}
