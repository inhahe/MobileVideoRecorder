package com.lithic.videorecorder

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings as AndroidSettings
import androidx.core.content.ContextCompat

/**
 * The permissions the app needs:
 *  - camera and microphone: normal runtime permissions;
 *  - storage: "All files access" (MANAGE_EXTERNAL_STORAGE, API 30+) or the legacy
 *    WRITE_EXTERNAL_STORAGE runtime permission (API 26-29), so videos can go to any folder.
 */
object PermissionUtil {

    private fun granted(ctx: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(ctx, permission) == PackageManager.PERMISSION_GRANTED

    fun hasCameraPermission(ctx: Context): Boolean = granted(ctx, Manifest.permission.CAMERA)

    fun hasMicPermission(ctx: Context): Boolean = granted(ctx, Manifest.permission.RECORD_AUDIO)

    /** Runtime permissions to request via ActivityResultContracts.RequestMultiplePermissions. */
    fun runtimePermissionsToRequest(ctx: Context): Array<String> {
        val list = mutableListOf<String>()
        if (!hasCameraPermission(ctx)) list.add(Manifest.permission.CAMERA)
        if (!hasMicPermission(ctx)) list.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && !granted(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        return list.toTypedArray()
    }

    /** True when the app can write to arbitrary user-chosen folders. */
    fun hasStoragePermission(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            granted(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

    /** On API 30+, "All files access" is granted through a dedicated Settings screen, not a dialog. */
    fun needsAllFilesAccessScreen(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()

    /** The list of every app's "All files access" switch: where a build lacks the per-app screen. Null before API 30. */
    fun allFilesAccessListIntent(): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Intent(AndroidSettings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION) else null

    fun allFilesAccessIntent(ctx: Context): Intent =
        Intent(AndroidSettings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
            data = Uri.parse("package:${ctx.packageName}")
        }

    /**
     * The app's "App info" screen. For sideloaded apps this is where the ⋮ menu's
     * "Allow restricted settings" lives, which must be unlocked before the "All files access"
     * switch becomes tappable.
     */
    fun appDetailsIntent(ctx: Context): Intent =
        Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${ctx.packageName}")
        }
}
