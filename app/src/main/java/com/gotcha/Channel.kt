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

    /**
     * The version Gotcha reports about itself in usage data: the version name, plus `+fd` in the
     * F-Droid build. Both builds have the same Android version name (F-Droid finds our signed APK
     * by it), so this suffix is what tells them apart on every usage-data row.
     */
    fun reportedVersion(
        versionName: String = BuildConfig.VERSION_NAME,
        channel: String = BuildConfig.CHANNEL
    ): String = if (channel == FDROID) "$versionName+fd" else versionName
}
