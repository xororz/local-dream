package io.github.xororz.localdream.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.navigation.NavController
import io.github.xororz.localdream.R
import io.github.xororz.localdream.navigation.popBackStackIfResumed
import io.github.xororz.localdream.utils.LocalNetworkPermission

/** Recheck system settings on resume without restarting the backend on every resume. */
@Composable
internal fun rememberLocalNetworkGranted(): Boolean {
    val context = LocalContext.current
    var granted by remember(context) { mutableStateOf(LocalNetworkPermission.isGranted(context)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        granted = LocalNetworkPermission.isGranted(context)
    }
    return granted
}

/**
 * Register once per action at the screen level, outside lazy items. The result
 * registry reconnects the action to the new composition after recreation.
 */
@Composable
internal fun rememberLocalNetworkRequest(onGranted: () -> Unit): () -> Unit {
    val context = LocalContext.current
    var showDenied by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) onGranted() else showDenied = true
    }
    if (showDenied) {
        LocalNetworkPermissionDialog { showDenied = false }
    }
    return {
        val permission = LocalNetworkPermission.permissionToRequest(context)
        if (permission == null) onGranted() else launcher.launch(permission)
    }
}

/** Permission denial must stay visible even inside the settings overlay. */
@Composable
private fun LocalNetworkPermissionDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Text(stringResource(R.string.remote_local_network_permission_required)) },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                context.startActivity(LocalNetworkPermission.settingsIntent(context))
            }) {
                Text(stringResource(R.string.open_settings))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )
}

/** A restored destination may need access before it can fetch its model or upscaler. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RemotePermissionScreen(navController: NavController, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.remote_link)) },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStackIfResumed() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        ) {
            Text(stringResource(R.string.remote_local_network_permission_required))
            Button(onClick = { context.startActivity(LocalNetworkPermission.settingsIntent(context)) }) {
                Text(stringResource(R.string.open_settings))
            }
        }
    }
}
