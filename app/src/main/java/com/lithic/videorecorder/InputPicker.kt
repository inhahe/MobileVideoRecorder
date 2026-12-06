package com.lithic.videorecorder

import android.content.Context

/**
 * The list of inputs to record sound from ([InputDevices]), with Automatic first: offered by the
 * camera screen's Input line and by the settings screen alike.
 */
object InputPicker {

    /**
     * Shows the list with the input [current] names ticked ([InputDevices.listIndex]); [chosen]
     * is told the key of the one picked.
     */
    fun show(context: Context, current: String, chosen: (key: String) -> Unit) {
        val options = InputDevices.options(context)
        val labels = listOf(InputDevices.AUTOMATIC_LABEL) + options.map { it.label }
        val keys = listOf(InputDevices.AUTOMATIC) + options.map { it.key }
        context.chooseOne(R.string.input_picker_title, labels, InputDevices.listIndex(options, current)) { chosen(keys[it]) }
    }
}
