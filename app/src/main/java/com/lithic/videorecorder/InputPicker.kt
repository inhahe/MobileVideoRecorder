package com.lithic.videorecorder

import android.content.Context
import androidx.appcompat.app.AlertDialog

/**
 * The list of inputs to record sound from ([InputDevices]), with Automatic first: offered by the
 * camera screen's Input row and by the settings screen alike.
 */
object InputPicker {

    /**
     * Shows the list with the input [current] names checked (or the one it matches, a device
     * plugged in again); [chosen] is told the key of the one picked.
     */
    fun show(context: Context, current: String, chosen: (key: String) -> Unit) {
        val options = InputDevices.options(context)
        val labels = listOf(context.getString(R.string.input_automatic)) + options.map { it.label }
        val keys = listOf(InputDevices.AUTOMATIC) + options.map { it.key }
        val checked = keys.indexOfFirst { it == current }
            .let { if (it >= 0) it else InputDevices.match(options, current)?.let { m -> keys.indexOf(m.key) } ?: -1 }
        AlertDialog.Builder(context)
            .setTitle(R.string.input_picker_title)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                chosen(keys[which])
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
