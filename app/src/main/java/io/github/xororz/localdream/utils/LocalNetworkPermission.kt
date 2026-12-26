package io.github.xororz.localdream.utils

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import io.github.xororz.localdream.remote.RemoteAddress

/** Android 17 gates LAN traffic. Listening on all interfaces always requires access. */
object LocalNetworkPermission {
    fun permissionToRequest(context: Context): String? {
        if (Build.VERSION.SDK_INT < 37) return null
        val permission = Manifest.permission.ACCESS_LOCAL_NETWORK
        return permission.takeUnless {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun isGranted(context: Context): Boolean = permissionToRequest(context) == null

    fun canConnect(context: Context, backendHost: String): Boolean = RemoteAddress.parse(backendHost)?.isLoopback == true ||
        isGranted(context)

    fun settingsIntent(context: Context): Intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    )
}
