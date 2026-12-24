package io.github.xororz.localdream.utils

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat

/**
 * Android 17 (API 37) enforces Local Network Protections for apps targeting
 * SDK 37+: sockets to LAN addresses are blocked unless ACCESS_LOCAL_NETWORK
 * has been granted at runtime. On older releases the permission is neither
 * declared-effectively nor needed, so every check treats it as granted.
 */
object LocalNetworkPermission {
    // Android 17 (API 37). Kept as a literal because not every compile SDK
    // exposes a named Build.VERSION_CODES constant for it yet.
    private const val ANDROID_17_API = 37

    fun isRequired(): Boolean = Build.VERSION.SDK_INT >= ANDROID_17_API

    fun isGranted(context: Context): Boolean = !isRequired() ||
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_LOCAL_NETWORK,
        ) == PackageManager.PERMISSION_GRANTED

    fun settingsIntent(context: Context): Intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    )
}

/**
 * Activity-scoped permission request bridge. Services and repositories only
 * check [LocalNetworkPermission.isGranted]; the runtime dialog is launched by
 * MainActivity's ActivityResultLauncher registered through [attach].
 *
 * Only one request may be in flight at a time so repeated taps or recomposition
 * cannot stack permission dialogs. The pending callback runs once the user
 * answers, allowing the caller to resume its interrupted LAN action after a
 * grant or show a denial message without re-requesting in a loop.
 */
object LocalNetworkPermissionRequest {
    private var launchPermission: ((String) -> Unit)? = null
    private var pendingCallback: ((Boolean) -> Unit)? = null
    private var inFlight = false

    fun attach(launcher: (String) -> Unit) {
        launchPermission = launcher
    }

    fun detach() {
        launchPermission = null
        pendingCallback = null
        inFlight = false
    }

    fun request(context: Context, onResult: (Boolean) -> Unit) {
        if (LocalNetworkPermission.isGranted(context)) {
            onResult(true)
            return
        }
        val launcher = launchPermission
        if (inFlight || launcher == null) {
            onResult(false)
            return
        }
        inFlight = true
        pendingCallback = onResult
        launcher(Manifest.permission.ACCESS_LOCAL_NETWORK)
    }

    fun onPermissionResult(granted: Boolean) {
        inFlight = false
        val callback = pendingCallback
        pendingCallback = null
        callback?.invoke(granted)
    }
}
