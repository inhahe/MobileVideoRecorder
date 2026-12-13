package com.lithic.videorecorder

import android.graphics.Typeface
import android.hardware.camera2.CameraCharacteristics
import android.os.Bundle
import android.util.TypedValue
import android.view.MenuItem
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * The defaults: picture (camera, size, frame rate, bitrate, stabilization, the front camera's
 * preview mirrored or not), sound (the input, and as the voice recorder records it: sample rate,
 * channels, bitrate, processing, a WAV copy) and files (folder, the card, names). Each row shows its value and opens a choice; the choices offered are what this phone's
 * camera and encoders can actually do.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var settings: Settings
    private lateinit var list: LinearLayout
    private val refreshers = ArrayList<() -> Unit>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        title = getString(R.string.settings_title)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(list) }
        setContentView(scroll)
        scroll.padBelowActionBar()
        colourStatusBar()
        build()

        supportFragmentManager.setFragmentResultListener(DirectoryPickerDialog.REQUEST_KEY, this) { _, result ->
            settings.saveDirectory = DirectoryPickerDialog.pathOf(result)
            refresh()
        }
    }

    /** An input plugged in or out: the Microphone input row says whether the chosen one is there. */
    private val deviceCallback = object : android.media.AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out android.media.AudioDeviceInfo>?) = refresh()
        override fun onAudioDevicesRemoved(removed: Array<out android.media.AudioDeviceInfo>?) = refresh()
    }

    override fun onStart() {
        super.onStart()
        getSystemService(android.media.AudioManager::class.java).registerAudioDeviceCallback(deviceCallback, null)
    }

    override fun onStop() {
        super.onStop()
        getSystemService(android.media.AudioManager::class.java).unregisterAudioDeviceCallback(deviceCallback)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun refresh() = refreshers.forEach { it() }

    /**
     * What is known of the save folder's card, for its row ([SaveFolders.cardKnown], which reads
     * the card and the mount table): worked out once for a folder, not at every refresh, and
     * again once a finding is forgotten ([card] set to null).
     */
    private fun cardKnown(): CardKnown? {
        val dir = settings.saveDirectoryFile()
        card?.let { (of, known) -> if (of == dir) return known }
        return SaveFolders.cardKnown(dir, settings).also { card = dir to it }
    }

    /** The folder [cardKnown] last worked out, and what it found. */
    private var card: Pair<java.io.File, CardKnown?>? = null

    /** The picture the settings come to on this phone: its camera, and the size, rate and bitrate snapped to it. */
    private fun picture(): PictureFormat? = PictureFormat.resolve(this, settings)

    private fun build() {
        section(R.string.section_picture)
        row(R.string.setting_camera, {
            getString(if (settings.lensFacing == CameraCharacteristics.LENS_FACING_FRONT) R.string.camera_front else R.string.camera_back)
        }) {
            val facings = listOf(CameraCharacteristics.LENS_FACING_BACK, CameraCharacteristics.LENS_FACING_FRONT)
                .filter { f -> CameraCatalog.cameras(this).any { it.facing == f } }
            choose(R.string.setting_camera, facings.map {
                getString(if (it == CameraCharacteristics.LENS_FACING_FRONT) R.string.camera_front else R.string.camera_back)
            }, facings.indexOf(settings.lensFacing)) { settings.lensFacing = facings[it] }
        }
        row(R.string.setting_size, { picture()?.size?.label.orEmpty() }) {
            val p = picture() ?: return@row
            val sizes = p.camera.videoSizes
            choose(R.string.setting_size, sizes.map { it.label }, sizes.indexOf(p.size)) {
                settings.videoSize = sizes[it]
            }
        }
        row(R.string.setting_fps, { picture()?.let { VideoFormats.fpsLabel(it.fps) }.orEmpty() }) {
            val p = picture() ?: return@row
            val choices = p.camera.fpsChoices(p.size)
            choose(R.string.setting_fps, choices.map { VideoFormats.fpsLabel(it) }, choices.indexOf(p.fps)) {
                settings.fps = choices[it]
            }
        }
        row(R.string.setting_video_bitrate, { videoBitrateLabel() }) {
            val p = picture() ?: return@row
            val default = getString(R.string.bitrate_default, VideoFormats.bitrateLabel(VideoFormats.defaultBitrateMbps(p.size, p.fps)))
            val values = listOf(0) + VideoFormats.BITRATES_MBPS
            val labels = listOf(default) + VideoFormats.BITRATES_MBPS.map { VideoFormats.bitrateLabel(it) }
            choose(R.string.setting_video_bitrate, labels, values.indexOf(settings.videoBitrateMbps)) {
                settings.videoBitrateMbps = values[it]
            }
        }
        row(R.string.setting_stabilization, {
            if (picture()?.camera?.stabilizationAvailable != true) getString(R.string.stabilization_unavailable)
            else getString(if (settings.stabilization) R.string.on else R.string.off)
        }) {
            if (picture()?.camera?.stabilizationAvailable == true) {
                settings.stabilization = !settings.stabilization
                refresh()
            }
        }
        // Before Android 13 a camera can't be told how to mirror its preview: the front's is. And
        // only a front camera's preview is mirrored at all.
        if (CameraController.CAN_SET_PREVIEW_MIRROR && CameraCatalog.cameras(this).any { it.frontFacing }) {
            row(R.string.setting_mirror_preview, { getString(if (settings.mirrorFrontPreview) R.string.mirror_preview_on else R.string.mirror_preview_off) }) {
                settings.mirrorFrontPreview = !settings.mirrorFrontPreview
                refresh()
            }
        }

        section(R.string.section_sound)
        // The camera screen's Input row offers it too.
        row(R.string.setting_input, { InputDevices.summary(InputDevices.options(this), settings.inputDeviceKey) }) {
            InputPicker.show(this, settings.inputDeviceKey) { key ->
                settings.inputDeviceKey = key
                refresh()
            }
        }
        row(R.string.setting_rate, { AudioFormatSpec.hzLabel(settings.audioSpec().sampleRate) }) {
            val spec = settings.audioSpec()
            val rates = SampleRateSupport.supported(AudioFormat.M4A, spec.channels)
            choose(R.string.setting_rate, rates.map { AudioFormatSpec.hzLabel(it) }, rates.indexOf(spec.sampleRate)) {
                settings.sampleRate = rates[it]
            }
        }
        row(R.string.setting_channels, { getString(if (settings.channels >= 2) R.string.stereo else R.string.mono) }) {
            choose(R.string.setting_channels, listOf(getString(R.string.mono), getString(R.string.stereo)), settings.channels - 1) {
                settings.channels = it + 1
            }
        }
        row(R.string.setting_audio_bitrate, { "${settings.audioBitrateKbps} kbit/s" }) {
            val values = Settings.AUDIO_BITRATES_KBPS
            choose(R.string.setting_audio_bitrate, values.map { "$it kbit/s" }, values.indexOf(settings.audioBitrateKbps)) {
                settings.audioBitrateKbps = values[it]
            }
        }
        row(R.string.setting_processing, { processingLabel(settings.captureSource) }) {
            val sources = CaptureSource.entries
            choose(R.string.setting_processing, sources.map { processingLabel(it) }, sources.indexOf(settings.captureSource)) {
                settings.captureSource = sources[it]
            }
        }
        row(R.string.setting_monitor, { getString(if (settings.monitorLevel) R.string.on else R.string.off) }) {
            settings.monitorLevel = !settings.monitorLevel
            refresh()
        }
        row(R.string.setting_wav, { getString(if (settings.saveWav) R.string.on else R.string.off) }) {
            settings.saveWav = !settings.saveWav
            refresh()
        }

        section(R.string.section_files)
        row(R.string.setting_folder, { settings.saveDirectoryFile().absolutePath }) {
            DirectoryPickerDialog.new(settings.saveDirectoryFile().absolutePath).show(supportFragmentManager, "dir_picker")
        }
        row(R.string.setting_card, { CardLabels.of(this, cardKnown()) }) {
            CardLabels.offerToForget(this, cardKnown(), settings::forgetCard) {
                card = null
                refresh()
            }
        }
        row(R.string.setting_reuse_name, { getString(if (settings.reuseLastFilename) R.string.on else R.string.off) }) {
            settings.reuseLastFilename = !settings.reuseLastFilename
            refresh()
        }
        row(R.string.setting_clear_names, { settings.recentBaseNames.joinToString(", ").ifEmpty { "—" } }) {
            settings.clearRecentBaseNames()
            Toast.makeText(this, R.string.names_cleared, Toast.LENGTH_SHORT).show()
            refresh()
        }
    }

    private fun videoBitrateLabel(): String {
        val p = picture() ?: return ""
        return if (settings.videoBitrateMbps > 0) VideoFormats.bitrateLabel(settings.videoBitrateMbps)
        else getString(R.string.bitrate_default, VideoFormats.bitrateLabel(VideoFormats.defaultBitrateMbps(p.size, p.fps)))
    }

    private fun processingLabel(source: CaptureSource): String = when {
        source == CaptureSource.PROCESSED -> getString(R.string.processing_processed)
        CaptureSource.unprocessedSupported(this) -> getString(R.string.processing_raw)
        else -> getString(R.string.processing_raw_fallback)
    }

    private fun choose(title: Int, labels: List<String>, checked: Int, onChosen: (Int) -> Unit) =
        chooseOne(title, labels, checked) {
            onChosen(it)
            refresh()
        }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun section(title: Int) {
        list.addView(TextView(this).apply {
            setText(title)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(getColor(R.color.primary))
            setPadding(dp(16), dp(20), dp(16), dp(6))
        })
    }

    private fun row(title: Int, value: () -> String, onClick: () -> Unit) {
        val valueView = TextView(this).apply { alpha = 0.7f }
        val rowView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            val outValue = TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
            setBackgroundResource(outValue.resourceId)
            isClickable = true
            setOnClickListener { onClick() }
            addView(TextView(context).apply {
                setText(title)
                textSize = 16f
            })
            addView(valueView)
        }
        list.addView(rowView)
        val refresher = { valueView.text = value(); valueView.visibility = if (valueView.text.isEmpty()) View.GONE else View.VISIBLE }
        refreshers.add(refresher)
        refresher()
    }
}
