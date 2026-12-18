package com.gotcha.auth

import android.content.Context
import androidx.credentials.CredentialManager

/**
 * The F-Droid build leaves Google sign-in out (no Play services), so the
 * account website is the only sign-in and this never runs.
 */
object GoogleSignIn {

    val isAvailable: Boolean = false

    suspend fun requestIdToken(
        credentialManager: CredentialManager,
        activityContext: Context,
        webClientId: String
    ): String {
        throw IllegalStateException("Google sign-in is not available in this build.")
    }
}
