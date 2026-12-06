package com.lithic.videorecorder

import android.content.Context
import androidx.appcompat.app.AlertDialog

/**
 * Asks, under [title], for one of [labels], the one at [checked] ticked (none if -1); [onChosen]
 * is told the index picked. Cancelling picks nothing.
 */
fun Context.chooseOne(title: Int, labels: List<String>, checked: Int, onChosen: (Int) -> Unit) {
    AlertDialog.Builder(this)
        .setTitle(title)
        .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
            dialog.dismiss()
            onChosen(which)
        }
        .setNegativeButton(R.string.cancel, null)
        .show()
}
