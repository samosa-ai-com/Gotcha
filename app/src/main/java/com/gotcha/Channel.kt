package com.gotcha

/**
 * Where this build is distributed: GitHub Releases (the default build) or F-Droid (`-Pfdroid`).
 * See docs/FDROID.md. Decide by this, never by parsing the version name.
 */
object Channel {
    const val GITHUB = "github"
    const val FDROID = "fdroid"

    /** True in the F-Droid build: no self-updater, no Gotcha Shell, no Google libraries. */
    val isFdroid: Boolean get() = BuildConfig.CHANNEL == FDROID
}
