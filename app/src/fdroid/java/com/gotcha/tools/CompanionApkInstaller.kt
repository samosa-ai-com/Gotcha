package com.gotcha.tools

import android.content.Context
import com.gotcha.auth.ShellApkRelease

/**
 * The F-Droid build leaves the Gotcha Shell installer out (no downloading or
 * installing APKs outside the store), so installing always reports failure.
 * Same API as the GitHub [CompanionApkInstaller], so
 * [CompanionShellManager] needs no channel branches: every install ends in
 * [Result.Failed] with the usual "could not reach the download" words.
 */
internal class CompanionApkInstaller(private val context: Context) {

    sealed interface Result {
        /** Handed to the system installer; the outcome arrives via the install receiver. */
        data object Started : Result

        /** The user must allow installing from Gotcha first. */
        data object NeedInstallPermission : Result

        /** The tier gate refused; do not retry, this is an answer. */
        data object NotInPlan : Result

        /** A link expired mid-flight. Fetching a fresh one may succeed. */
        data object Expired : Result

        /** The bytes did not match the digest or size the server named. */
        data object Corrupt : Result

        /** The APK is not signed by the same key as this app. */
        data object UntrustedSigner : Result

        /** The APK's package is not the companion. */
        data object WrongPackage : Result

        /** The APK is older than what is installed; Android would refuse it. */
        data object Downgrade : Result

        /** Anything else: network, disk, installer refusal. */
        data class Failed(val message: String) : Result
    }

    /**
     * Always [Result.Failed]: there is no download and no install work in this
     * build. Reads the same string the GitHub build uses when its own download
     * cannot be reached.
     */
    @Suppress("UnusedParameter")
    suspend fun install(
        release: ShellApkRelease,
        baseUrl: String,
        bearer: String,
        onProgress: (phase: String, done: Long, total: Long) -> Unit = { _, _, _ -> }
    ): Result = Result.Failed(
        context.getString(com.gotcha.R.string.linux_shell_get_app_unavailable)
    )

    /** Does nothing: this build never asks to install anything. */
    @Suppress("UnusedParameter")
    fun openInstallPermissionSettings(context: Context) = Unit
}
