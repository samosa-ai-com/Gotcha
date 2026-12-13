package com.gotcha.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.gotcha.BuildConfig
import com.gotcha.R
import com.gotcha.updater.AppUpdateManager
import com.gotcha.updater.UpdateStatus
import kotlinx.coroutines.launch

/**
 * Version, update check, download and install. [checkOnOpen] starts the check
 * straight away, for an update notification's tap (issue #126), so the page
 * opens on the offer rather than on a button; [onCheckStarted] clears it.
 */
@Composable
fun AppUpdateSection(checkOnOpen: Boolean = false, onCheckStarted: () -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val updateManager = remember { AppUpdateManager.shared }
    var status by remember { mutableStateOf<UpdateStatus>(UpdateStatus.Idle) }
    var busy by remember { mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current

    fun check() {
        if (busy) return
        busy = true
        scope.launch {
            try {
                status = UpdateStatus.Checking
                status = updateManager.checkForUpdate()
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(checkOnOpen) {
        if (checkOnOpen) {
            onCheckStarted()
            check()
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME &&
                status is UpdateStatus.NeedsInstallPermission &&
                updateManager.canInstall(context)
            ) {
                val needsPermission = status
                if (needsPermission is UpdateStatus.NeedsInstallPermission) {
                    status = UpdateStatus.ReadyToInstall(needsPermission.apkFile)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = stringResource(R.string.about_app_version_updates),
            style = MaterialTheme.typography.titleMedium
        )
        Text(
            text = stringResource(R.string.about_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE),
            style = MaterialTheme.typography.bodyMedium
        )

        when (val currentStatus = status) {
            is UpdateStatus.Idle -> {
                Button(onClick = ::check) {
                    Text(stringResource(R.string.about_check_for_updates))
                }
            }
            is UpdateStatus.Checking -> {
                Text(
                    text = stringResource(R.string.about_checking_for_updates),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            is UpdateStatus.UpToDate -> {
                Text(
                    text = stringResource(R.string.about_up_to_date, currentStatus.currentVersion),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            is UpdateStatus.Available -> {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.about_update_available, currentStatus.info.versionName),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Button(onClick = {
                        if (busy) return@Button
                        busy = true
                        scope.launch {
                            try {
                                status = UpdateStatus.Downloading(0)
                                val res = updateManager.downloadUpdate(
                                    context,
                                    currentStatus.info
                                ) { pct ->
                                    status = UpdateStatus.Downloading(pct)
                                }
                                res.onSuccess { apkFile ->
                                    status = UpdateStatus.ReadyToInstall(apkFile)
                                }.onFailure { err ->
                                    status = UpdateStatus.Error(err.message ?: context.getString(R.string.about_download_failed))
                                }
                            } finally {
                                busy = false
                            }
                        }
                    }) {
                        Text(stringResource(R.string.about_download_update))
                    }
                    if (currentStatus.info.releaseNotes.isNotEmpty()) {
                        ReleaseNotes(currentStatus.info.releaseNotes)
                    }
                }
            }
            is UpdateStatus.Downloading -> {
                Text(
                    text = stringResource(R.string.about_downloading, currentStatus.progressPercent),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            is UpdateStatus.ReadyToInstall -> {
                Button(onClick = {
                    if (!updateManager.installUpdate(context, currentStatus.apkFile)) {
                        status = if (updateManager.canInstall(context)) {
                            UpdateStatus.Error(context.getString(R.string.about_installer_failed))
                        } else {
                            UpdateStatus.NeedsInstallPermission(currentStatus.apkFile)
                        }
                    }
                }) {
                    Text(stringResource(R.string.about_install_update))
                }
            }
            is UpdateStatus.NeedsInstallPermission -> {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.about_allow_gotcha_to_install_updates),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Button(onClick = {
                        updateManager.openInstallPermissionSettings(context)
                    }) {
                        Text(stringResource(R.string.about_grant_install_permission))
                    }
                }
            }
            is UpdateStatus.Error -> {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.about_update_error, currentStatus.message),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                    Button(onClick = ::check) {
                        Text(stringResource(R.string.about_retry_check))
                    }
                }
            }
        }
    }
}
