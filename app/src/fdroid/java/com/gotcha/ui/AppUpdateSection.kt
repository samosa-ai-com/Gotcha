package com.gotcha.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gotcha.BuildConfig
import com.gotcha.R

/**
 * The F-Droid build's About row: the version, marked as the F-Droid build. F-Droid delivers updates, so there is no
 * update check, download or install here (docs/FDROID.md, section 3). Same signature as the
 * GitHub build's section, so AboutScreen needs no channel branch.
 */
@Composable
@Suppress("UnusedParameter")
fun AppUpdateSection(checkOnOpen: Boolean = false, onCheckStarted: () -> Unit = {}) {
    Text(
        text = stringResource(R.string.about_version_fdroid, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE),
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp)
    )
}
