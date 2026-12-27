import com.android.build.api.artifact.SingleArtifact
import java.net.URI
import java.net.URISyntaxException
import java.util.Properties
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.testing.Test
import org.w3c.dom.Element

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("io.gitlab.arturbosch.detekt")
    id("org.jetbrains.kotlinx.kover")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Load signing credentials from local.properties (gitignored), if present.
val keystoreProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

/**
 * Developer-specific Samosa endpoints. A public checkout builds against inert
 * placeholders so it cannot reach the real backend; supply your own values via
 * an environment variable or `local.properties` (both gitignored, neither is
 * ever committed). Environment wins, so CI can override a developer's file.
 */
fun samosaConfig(name: String, placeholder: String): String =
    providers.environmentVariable(name).orNull
        ?: keystoreProps.getProperty(name)
        ?: placeholder

val defaultSamosaApiUrl = "https://api.samosa-ai.example"
val defaultSamosaDashboardUrl = "https://dashboard.samosa-ai.com"
val defaultSamosaSkillHost = "samosa-ai.example"
val defaultSamosaWebClientId = "YOUR_GOOGLE_WEB_CLIENT_ID.apps.googleusercontent.com"

// Explicit command-line opt-out only (e.g., CI/sample/contributor builds that do not talk to
// Samosa AI). Require an explicit `=true` so a bare or mistyped flag never disables the guard.
val allowPlaceholderSamosaConfig = providers.gradleProperty("allowPlaceholderSamosaConfig")
    .map { it.trim().equals("true", ignoreCase = true) }
    .getOrElse(false)

/**
 * `-Pfdroid` builds the F-Droid version (docs/FDROID.md): the sources under src/fdroid replace
 * those under src/github, and the non-free and self-updating parts are left out. Without the
 * switch the build is the GitHub one, unchanged, at the same path. Both builds have the same
 * version name and code: F-Droid fetches our signed reference APK from the release tagged
 * v<versionName>, so the name must match the tag. Code tells the two apart by
 * BuildConfig.CHANNEL.
 */
val fdroid = providers.gradleProperty("fdroid").map { it.trim().lowercase() != "false" }.getOrElse(false)
val channel = if (fdroid) "fdroid" else "github"

android {
    namespace = "com.gotcha"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.gotcha"
        minSdk = 30
        targetSdk = 34
        versionCode = 16
        versionName = "2.1.4"

        // "github" or "fdroid": what code branches on (see `fdroid` above).
        buildConfigField("String", "CHANNEL", "\"$channel\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }

        buildConfigField(
            "String",
            "SAMOSA_API_URL",
            "\"${samosaConfig("SAMOSA_API_URL", defaultSamosaApiUrl)}\""
        )
        // Samosa account website: hosts sign-in for the app and the account pages
        // (usage, devices, billing) that "Manage account" opens.
        buildConfigField(
            "String",
            "SAMOSA_DASHBOARD_URL",
            "\"${samosaConfig("SAMOSA_DASHBOARD_URL", defaultSamosaDashboardUrl)}\""
        )
        // true: sign in through the account website, with Google as a fallback.
        // false: Google sign-in only, as before.
        buildConfigField(
            "boolean",
            "SAMOSA_DASHBOARD_SIGN_IN",
            samosaConfig("SAMOSA_DASHBOARD_SIGN_IN", "true").trim().lowercase().toBooleanStrictOrNull()
                ?.toString() ?: "true"
        )
        buildConfigField(
            "String",
            "SAMOSA_SKILL_HOST",
            "\"${samosaConfig("SAMOSA_SKILL_HOST", defaultSamosaSkillHost)}\""
        )
        // Skip the Shell tier check and treat every account as paying.
        //
        // Defaults to TRUE only when the backend is still the placeholder, which is the case a
        // public checkout with no server behind it needs. Point the app at a real backend and the
        // default flips to false, so a debug build exercises the same tier gate a release does —
        // otherwise every account looks like Pro and a tier test proves nothing.
        val samosaApiUrl = samosaConfig("SAMOSA_API_URL", defaultSamosaApiUrl)
        val placeholderBackend = samosaApiUrl.contains("samosa-ai.example")
        buildConfigField(
            "boolean",
            "SKIP_TIER_CHECK",
            samosaConfig("SAMOSA_SKIP_TIER_CHECK", placeholderBackend.toString())
                .trim().lowercase().toBooleanStrictOrNull()
                ?.toString() ?: placeholderBackend.toString()
        )
        buildConfigField(
            "String",
            "SAMOSA_WEB_CLIENT_ID",
            "\"${samosaConfig("SAMOSA_WEB_CLIENT_ID", defaultSamosaWebClientId)}\""
        )
        // Developer LAN host for the local TTS/STT server. Overridable via the
        // DEV_LAN_HOST environment variable or local.properties; defaults to the
        // emulator->host loopback alias so a public checkout still works.
        buildConfigField(
            "String",
            "DEV_LAN_HOST",
            "\"${samosaConfig("DEV_LAN_HOST", "10.0.2.2")}\""
        )
        // Google Form used for in-app feedback. The form URL and its pre-fill
        // entry.* keys are sensitive (an attacker could spam the form), so they
        // are injected via the FEEDBACK_* environment variables or local.properties
        // (both gitignored) and never committed. A blank form URL disables the
        // feedback row, keeping a public checkout inert.
        buildConfigField(
            "String",
            "FEEDBACK_FORM_URL",
            "\"${samosaConfig("FEEDBACK_FORM_URL", "")}\""
        )
        buildConfigField(
            "String",
            "FEEDBACK_ENTRY_USER_ID",
            "\"${samosaConfig("FEEDBACK_ENTRY_USER_ID", "")}\""
        )
        buildConfigField(
            "String",
            "FEEDBACK_ENTRY_APP_VERSION",
            "\"${samosaConfig("FEEDBACK_ENTRY_APP_VERSION", "")}\""
        )
        buildConfigField(
            "String",
            "FEEDBACK_ENTRY_DEVICE_MODEL",
            "\"${samosaConfig("FEEDBACK_ENTRY_DEVICE_MODEL", "")}\""
        )
        buildConfigField(
            "String",
            "FEEDBACK_ENTRY_ANDROID_VERSION",
            "\"${samosaConfig("FEEDBACK_ENTRY_ANDROID_VERSION", "")}\""
        )
        buildConfigField(
            "String",
            "FEEDBACK_ENTRY_USAGE_STATS",
            "\"${samosaConfig("FEEDBACK_ENTRY_USAGE_STATS", "")}\""
        )
        buildConfigField(
            "String",
            "FEEDBACK_ENTRY_CHAT_LOG",
            "\"${samosaConfig("FEEDBACK_ENTRY_CHAT_LOG", "")}\""
        )
        // Opt-in usage data (Settings ▸ Privacy): the ingest endpoint and its key,
        // injected the same way as FEEDBACK_FORM_URL. The key ships in the APK, so it
        // is an ingest key, never a secret. Either one blank hides the Usage data
        // section and makes telemetry a no-op, so a public checkout or a fork can
        // never send anything.
        buildConfigField(
            "String",
            "TELEMETRY_URL",
            "\"${samosaConfig("TELEMETRY_URL", "")}\""
        )
        buildConfigField(
            "String",
            "TELEMETRY_KEY",
            "\"${samosaConfig("TELEMETRY_KEY", "")}\""
        )
        // Google Form for the influencer program signup, injected the same way as
        // FEEDBACK_FORM_URL above. A blank URL hides the influencer card, keeping
        // a public checkout inert.
        buildConfigField(
            "String",
            "INFLUENCER_FORM_URL",
            "\"${samosaConfig("INFLUENCER_FORM_URL", "")}\""
        )
        // entry.* key for the form's "Samosa AI login email" question, so the
        // in-app link pre-fills it with the signed-in account's email — that
        // field must match the signed-in account or credits land on the wrong
        // one, and a blank ID here just skips pre-fill (link still works).
        buildConfigField(
            "String",
            "INFLUENCER_ENTRY_EMAIL",
            "\"${samosaConfig("INFLUENCER_ENTRY_EMAIL", "")}\""
        )
    }

    // No "Dependency metadata" block in the APK signature: it is Google's encrypted
    // dependency list, readable only by Google Play, and F-Droid rejects APKs that carry it.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    signingConfigs {
        // Only wired up when release signing keys are provided in local.properties.
        if (keystoreProps.containsKey("RELEASE_STORE_FILE")) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("RELEASE_STORE_FILE"))
                storePassword = keystoreProps.getProperty("RELEASE_STORE_PASSWORD")
                keyAlias = keystoreProps.getProperty("RELEASE_KEY_ALIAS")
                keyPassword = keystoreProps.getProperty("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // Pin the tier gate ON for release, overriding defaultConfig. Without this a
            // release built without SAMOSA_API_URL resolves to the placeholder backend, where
            // SKIP_TIER_CHECK defaults true — which would hand the shell to every free account.
            buildConfigField("boolean", "SKIP_TIER_CHECK", "false")
            isMinifyEnabled = true
            // Leave META-INF/version-control-info.textproto out. AGP writes the git commit
            // there only when it finds a usable checkout, so the file differed between our
            // release CI and F-Droid's clean clone and broke the reproducible-build check.
            vcsInfo.include = false
            // Use the release signing config when one was configured above. A keyless
            // checkout may only fall back to the debug key when explicitly opted in via
            // ALLOW_DEBUG_SIGNED_RELEASE=true (env or local.properties) — never silently,
            // since a debug-signed "release" APK can masquerade as an official build but
            // cannot update over the store version. Without either, the release build stays
            // unsigned so a missing keystore fails loudly instead of silently producing a
            // debug-signed release APK.
            val allowDebugSignedRelease =
                providers.environmentVariable("ALLOW_DEBUG_SIGNED_RELEASE").orNull == "true" ||
                    keystoreProps.getProperty("ALLOW_DEBUG_SIGNED_RELEASE") == "true"
            signingConfig = signingConfigs.findByName("release")
                ?: if (allowDebugSignedRelease) signingConfigs.getByName("debug") else null
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    // The parts that differ by channel: src/github in the default build, src/fdroid with -Pfdroid.
    // Each holds the same classes with the same API, so main never needs to know which it got.
    sourceSets {
        getByName("main") {
            java.srcDir("src/$channel/java")
            assets.srcDir("src/$channel/assets")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
        // The Binder interface to the Gotcha Shell companion app (com.gotcha.shell).
        aidl = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            // android-mail and android-activation both bundle these under META-INF.
            excludes += "/META-INF/NOTICE.md"
            excludes += "/META-INF/LICENSE.md"
        }
    }

    // Builds the app's LocaleConfig from the values-<lang>/ folders, so Android 13+
    // lists Gotcha under per-app languages with exactly the translations it ships.
    // Default (unqualified) strings are English; see res/resources.properties.
    androidResources {
        generateLocaleConfig = true
    }

    lint {
        // A string not yet translated falls back to English, so a partial
        // translation is safe to ship; lint still lists what is missing.
        warning += "MissingTranslation"
        abortOnError = true
        warningsAsErrors = false
        htmlReport = true
        sarifReport = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true // required by Robolectric
        // FeatureCoverageManifestTest rewrites docs/FEATURE_TEST_COVERAGE.md instead of
        // asserting on it when this is true:
        //   ./gradlew :app:testDebugUnitTest -PupdateCoverageDocs=true
        unitTests.all { test ->
            val updatingCoverageDocs = providers.gradleProperty("updateCoverageDocs").getOrElse("false")
            test.systemProperty("gotcha.coverage.update", updatingCoverageDocs)
            // The whole suite runs in one Robolectric JVM, and Gradle's 512 MB default
            // left it on the edge: one more test class reordered the run and
            // AppUpdateManagerTest's 2 MB download test ran out of heap.
            test.maxHeapSize = "1g"
            // testing/sample-documents/ doubles as the fixtures for SampleDocumentsTest; pass
            // the absolute path so the test reads the single committed copy instead of keeping
            // a second one under src/test/resources.
            test.systemProperty(
                "gotcha.sampleDocsDir",
                rootProject.file("testing/sample-documents").absolutePath,
            )
            // The generated doc is an *input* to the drift assertion, so hand-editing it has to
            // invalidate the task — otherwise Gradle reports UP-TO-DATE and the gate never runs.
            // Skipped while regenerating, when the task writes that same file.
            if (updatingCoverageDocs != "true") {
                test.inputs
                    .file(rootProject.file("docs/FEATURE_TEST_COVERAGE.md"))
                    .withPropertyName("featureCoverageDoc")
                    .withPathSensitivity(PathSensitivity.RELATIVE)
            }
        }
        animationsDisabled = true
        managedDevices {
            localDevices {
                // Android 11 (minSdk) — the aosp-atd x86 image for this API level appears to hang
                // on boot on Windows/WHPX (confirmed: qemu process alive but memory flat,
                // never progresses); the plain aosp x86 image boots fine.
                create("api30") {
                    device = "Pixel 2"
                    apiLevel = 30
                    systemImageSource = "aosp"
                }
                // Android 12
                create("api31") {
                    device = "Pixel 4"
                    apiLevel = 31
                    systemImageSource = "aosp-atd"
                }
                // Android 13
                create("api33") {
                    device = "Pixel 6"
                    apiLevel = 33
                    systemImageSource = "aosp-atd"
                }
                // Android 14
                create("api34") {
                    device = "Pixel 6"
                    apiLevel = 34
                    systemImageSource = "aosp-atd"
                }
                // Android 15
                create("api35") {
                    device = "Pixel 8"
                    apiLevel = 35
                    systemImageSource = "aosp-atd"
                }
                // Android 16 — no ATD image published for this API level yet;
                // Gradle's own error suggested "google" as the available source.
                create("api36") {
                    device = "Pixel 8"
                    apiLevel = 36
                    systemImageSource = "google"
                }
            }
            groups {
                create("smoke") {
                    targetDevices.add(allDevices["api34"])
                }
                // API 35/36 bring background-start, foreground-service and notification
                // restrictions that hit an overlay/assistant app hard — the highest-risk
                // untested axis after OEM behaviour.
                create("full") {
                    targetDevices.add(allDevices["api30"])
                    targetDevices.add(allDevices["api33"])
                    targetDevices.add(allDevices["api34"])
                    targetDevices.add(allDevices["api35"])
                    targetDevices.add(allDevices["api36"])
                }
                // Android 11 (minSdk) through Android 16 — the range requested for manual
                // multi-version verification.
                create("android11to16") {
                    targetDevices.add(allDevices["api30"])
                    targetDevices.add(allDevices["api31"])
                    targetDevices.add(allDevices["api33"])
                    targetDevices.add(allDevices["api34"])
                    targetDevices.add(allDevices["api35"])
                    targetDevices.add(allDevices["api36"])
                }
            }
        }
    }
}

/**
 * Takes out of the F-Droid build's merged manifest what only the GitHub build needs: installing
 * APKs (the self-updater and the Gotcha Shell download), the receiver for the installer's
 * answer, and the ML Kit logging override. The main manifest keeps them, so the GitHub build is untouched. Fails when one of them
 * is no longer there, so a rename cannot quietly leave the permission in the F-Droid build.
 */
abstract class StripFdroidManifest : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val mergedManifest: RegularFileProperty

    @get:OutputFile
    abstract val updatedManifest: RegularFileProperty

    @TaskAction
    fun strip() {
        val androidNs = "http://schemas.android.com/apk/res/android"
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(mergedManifest.get().asFile)
        val removals = listOf(
            "uses-permission" to "android.permission.REQUEST_INSTALL_PACKAGES",
            "receiver" to "com.gotcha.tools.InstallReceiver",
            // Main declares it only to mute ML Kit's logging, and ML Kit is not in this build:
            // left in, it would be a service for a class the APK does not have.
            "service" to "com.google.android.datatransport.runtime.backends.TransportBackendDiscovery",
        )
        for ((tag, name) in removals) {
            val nodes = doc.getElementsByTagName(tag)
            val matches = (0 until nodes.length).map { nodes.item(it) as Element }
                .filter { it.getAttributeNS(androidNs, "name") == name }
            check(matches.isNotEmpty()) { "F-Droid manifest: no <$tag> named $name to remove" }
            matches.forEach { it.parentNode.removeChild(it) }
        }
        TransformerFactory.newInstance().newTransformer()
            .transform(DOMSource(doc), StreamResult(updatedManifest.get().asFile))
    }
}

/**
 * Fails APK/AAB assembly when Samosa AI endpoints are blank, malformed, or still point at
 * reserved/example placeholders, so an unconfigured checkout cannot silently produce a broken APK.
 *
 * Unit tests, detekt, and lint do not depend on this task so a public checkout stays testable.
 * Pass `-PallowPlaceholderSamosaConfig=true` only for builds that intentionally do not connect
 * to Samosa AI (such as CI compile checks or local OpenAI-compatible-only builds).
 */
abstract class VerifySamosaConfig : DefaultTask() {
    @get:Input
    abstract val variantName: Property<String>

    @get:Input
    abstract val samosaApiUrl: Property<String>

    @get:Input
    abstract val samosaDashboardUrl: Property<String>

    @get:Input
    abstract val samosaSkillHost: Property<String>

    @get:Input
    abstract val samosaWebClientId: Property<String>

    @get:Input
    abstract val fdroidBuild: Property<Boolean>

    @get:Input
    abstract val allowPlaceholder: Property<Boolean>

    private data class ConfigProblem(val message: String, val isFormatError: Boolean)

    @TaskAction
    fun verify() {
        val problems = buildList {
            validateUrl("SAMOSA_API_URL", samosaApiUrl.get())?.let(::add)
            validateUrl("SAMOSA_DASHBOARD_URL", samosaDashboardUrl.get())?.let(::add)
            validateSkillHost("SAMOSA_SKILL_HOST", samosaSkillHost.get())?.let(::add)
            // F-Droid leaves Google Sign-In out of the APK (see src/fdroid/.../GoogleSignIn.kt),
            // and neither release.yml's F-Droid step nor docs/fdroid/com.gotcha.yml sets it.
            if (!fdroidBuild.get()) {
                validateWebClientId("SAMOSA_WEB_CLIENT_ID", samosaWebClientId.get())?.let(::add)
            }
        }
        if (problems.isEmpty()) return

        val variant = variantName.get()
        val formatProblems = problems.filter { it.isFormatError }
        val placeholderProblems = problems.filterNot { it.isFormatError }
        val webClientRequirement = if (fdroidBuild.get()) {
            "SAMOSA_WEB_CLIENT_ID (not required for -Pfdroid builds)"
        } else {
            "SAMOSA_WEB_CLIENT_ID (required for non-F-Droid builds; Google WEB OAuth client ID)"
        }

        if (formatProblems.isNotEmpty()) {
            val bullets = problems.joinToString("\n") { "  - ${it.message}" }
            throw GradleException(
                """
                |Cannot assemble the $variant APK with invalid Samosa AI config:
                |$bullets
                |
                |Malformed values are rejected even when -PallowPlaceholderSamosaConfig=true is set.
                |Supply valid values via environment variables (highest priority) or untracked
                |local.properties (see local.properties.example and docs/RUNNING.md):
                |  - SAMOSA_API_URL (required for all APK builds; http(s) origin only, no trailing slash/path/query/fragment/userinfo)
                |  - SAMOSA_SKILL_HOST (required for all APK builds; bare hostname, no scheme/port/path)
                |  - $webClientRequirement (<digits>-<alphanum>.apps.googleusercontent.com)
                |  - SAMOSA_DASHBOARD_URL (optional; defaults to https://dashboard.samosa-ai.com; http(s) origin only)
                """.trimMargin()
            )
        }

        val bullets = placeholderProblems.joinToString("\n") { "  - ${it.message}" }
        if (allowPlaceholder.get()) {
            logger.warn(
                "WARNING: Building $variant APK with -PallowPlaceholderSamosaConfig=true despite " +
                    "missing or placeholder Samosa AI config:\n$bullets\n" +
                    "This APK must not be shipped for Samosa AI users."
            )
            return
        }

        throw GradleException(
            """
            |Cannot assemble the $variant APK with missing or placeholder Samosa AI config:
            |$bullets
            |
            |Placeholder defaults produce a broken APK (for example, DNS failures when refreshing
            |Samosa AI audio models or signing in).
            |
            |Supply real values via environment variables (highest priority) or untracked
            |local.properties (see local.properties.example and docs/RUNNING.md):
            |  - SAMOSA_API_URL (required for all APK builds; http(s) origin only, no trailing slash/path/query/fragment/userinfo)
            |  - SAMOSA_SKILL_HOST (required for all APK builds; bare hostname, no scheme/port/path)
            |  - $webClientRequirement (<digits>-<alphanum>.apps.googleusercontent.com)
            |  - SAMOSA_DASHBOARD_URL (optional; defaults to https://dashboard.samosa-ai.com; http(s) origin only)
            |
            |For CI, sample, or local builds that intentionally do not connect to Samosa AI,
            |re-run with: -PallowPlaceholderSamosaConfig=true
            """.trimMargin()
        )
    }

    private fun isReservedExampleHost(host: String): Boolean {
        val normalized = host.trim().trimEnd('.').lowercase()
        return normalized == "example" ||
            normalized.endsWith(".example") ||
            normalized == "invalid" ||
            normalized.endsWith(".invalid") ||
            normalized == "example.com" ||
            normalized.endsWith(".example.com") ||
            normalized == "example.net" ||
            normalized.endsWith(".example.net") ||
            normalized == "example.org" ||
            normalized.endsWith(".example.org")
    }

    private fun hasTemplateMarker(value: String): Boolean =
        value.contains('<') || value.contains('>') || value.startsWith("YOUR_", ignoreCase = true)

    private fun validateUrl(name: String, rawValue: String): ConfigProblem? {
        if (rawValue.isBlank()) return ConfigProblem("$name is blank.", isFormatError = false)
        if (rawValue != rawValue.trim()) {
            return ConfigProblem("$name has leading or trailing whitespace.", isFormatError = true)
        }
        if (hasTemplateMarker(rawValue)) {
            return ConfigProblem("$name still uses a template placeholder value.", isFormatError = false)
        }
        val uri = try {
            URI(rawValue)
        } catch (_: URISyntaxException) {
            return ConfigProblem("$name is not a valid URL.", isFormatError = true)
        }
        val scheme = uri.scheme?.lowercase()
        val host = uri.host
        if (scheme !in setOf("http", "https") || host.isNullOrBlank()) {
            return ConfigProblem("$name must be an http(s) URL with a valid host.", isFormatError = true)
        }
        if (uri.rawAuthority?.endsWith(':') == true || (uri.port != -1 && uri.port !in 1..65535)) {
            return ConfigProblem("$name has an invalid port.", isFormatError = true)
        }
        if (uri.rawUserInfo != null) {
            return ConfigProblem("$name must be an http(s) origin without userinfo.", isFormatError = true)
        }
        if (uri.rawQuery != null) {
            return ConfigProblem("$name must be an http(s) origin without a query string.", isFormatError = true)
        }
        if (uri.rawFragment != null) {
            return ConfigProblem("$name must be an http(s) origin without a fragment.", isFormatError = true)
        }
        val rawPath = uri.rawPath.orEmpty()
        if (rawPath.isNotEmpty() && rawPath != "/") {
            return ConfigProblem("$name must be an http(s) origin without a path.", isFormatError = true)
        }
        if (rawValue.contains("samosa-ai.example", ignoreCase = true)) {
            return ConfigProblem(
                "$name still references the placeholder domain 'samosa-ai.example'.",
                isFormatError = false
            )
        }
        if (isReservedExampleHost(host)) {
            return ConfigProblem(
                "$name still points to the reserved/example placeholder host '$host'.",
                isFormatError = false
            )
        }
        if (rawPath.isNotEmpty()) {
            return ConfigProblem("$name must be an http(s) origin without a trailing slash.", isFormatError = true)
        }
        return null
    }

    private fun validateSkillHost(name: String, rawValue: String): ConfigProblem? {
        if (rawValue.isBlank()) return ConfigProblem("$name is blank.", isFormatError = false)
        if (rawValue != rawValue.trim()) {
            return ConfigProblem("$name has leading or trailing whitespace.", isFormatError = true)
        }
        if (hasTemplateMarker(rawValue)) {
            return ConfigProblem("$name still uses a template placeholder value.", isFormatError = false)
        }
        if (rawValue.contains("://") ||
            rawValue.contains('/') ||
            rawValue.contains('?') ||
            rawValue.contains('#') ||
            rawValue.contains('@') ||
            rawValue.contains(':') ||
            rawValue.any(Char::isWhitespace)
        ) {
            return ConfigProblem(
                "$name must be a bare hostname without a scheme, port, path, or whitespace.",
                isFormatError = true
            )
        }
        if (!HOSTNAME_REGEX.matches(rawValue)) {
            return ConfigProblem("$name is not a valid hostname.", isFormatError = true)
        }
        if (rawValue.contains("samosa-ai.example", ignoreCase = true)) {
            return ConfigProblem(
                "$name still references the placeholder domain 'samosa-ai.example'.",
                isFormatError = false
            )
        }
        if (isReservedExampleHost(rawValue)) {
            return ConfigProblem(
                "$name still points to the reserved/example placeholder host '$rawValue'.",
                isFormatError = false
            )
        }
        return null
    }

    private fun validateWebClientId(name: String, rawValue: String): ConfigProblem? {
        if (rawValue.isBlank()) return ConfigProblem("$name is blank.", isFormatError = false)
        if (rawValue != rawValue.trim()) {
            return ConfigProblem("$name has leading or trailing whitespace.", isFormatError = true)
        }
        if (hasTemplateMarker(rawValue) ||
            rawValue.contains("YOUR_GOOGLE_WEB_CLIENT_ID", ignoreCase = true) ||
            rawValue.contains("samosa-ai.example", ignoreCase = true)
        ) {
            return ConfigProblem("$name still uses a placeholder value.", isFormatError = false)
        }
        if (!WEB_CLIENT_ID_REGEX.matches(rawValue)) {
            return ConfigProblem(
                "$name must match Google web OAuth format (<digits>-<alphanum>.apps.googleusercontent.com).",
                isFormatError = true
            )
        }
        return null
    }

    private companion object {
        val HOSTNAME_REGEX = Regex(
            "^(?=.{1,253}$)[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?" +
                "(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*$"
        )
        val WEB_CLIENT_ID_REGEX = Regex("^[0-9]+-[A-Za-z0-9]+\\.apps\\.googleusercontent\\.com$")
    }
}

androidComponents {
    onVariants { variant ->
        val cap = variant.name.replaceFirstChar { it.uppercase() }
        val verifySamosaConfig = tasks.register<VerifySamosaConfig>("verify${cap}SamosaConfig") {
            description = "Fail fast if Samosa AI build configuration for $cap is missing or placeholder."
            group = "verification"
            variantName.set(variant.name)
            samosaApiUrl.set(samosaConfig("SAMOSA_API_URL", defaultSamosaApiUrl))
            samosaDashboardUrl.set(samosaConfig("SAMOSA_DASHBOARD_URL", defaultSamosaDashboardUrl))
            samosaSkillHost.set(samosaConfig("SAMOSA_SKILL_HOST", defaultSamosaSkillHost))
            samosaWebClientId.set(samosaConfig("SAMOSA_WEB_CLIENT_ID", defaultSamosaWebClientId))
            fdroidBuild.set(fdroid)
            allowPlaceholder.set(allowPlaceholderSamosaConfig)
        }
        val gatedTasks = setOf(
            "assemble$cap",
            "package$cap",
            "bundle$cap",
            "package${cap}Bundle",
        )
        tasks.matching { it.name in gatedTasks }.configureEach {
            dependsOn(verifySamosaConfig)
        }
        // Fail before compilation/R8 when an APK or AAB task is in the graph; standalone
        // unit-test, detekt, and lint runs never pull verifySamosaConfig into the graph.
        tasks.matching { it.name == "pre${cap}Build" }.configureEach {
            mustRunAfter(verifySamosaConfig)
        }
    }
}

if (fdroid) {
    androidComponents {
        onVariants { variant ->
            val strip = tasks.register<StripFdroidManifest>(
                "strip${variant.name.replaceFirstChar { it.uppercase() }}ManifestForFdroid"
            )
            variant.artifacts.use(strip)
                .wiredWithFiles(StripFdroidManifest::mergedManifest, StripFdroidManifest::updatedManifest)
                .toTransform(SingleArtifact.MERGED_MANIFEST)
        }
    }
}

val telemetryVocabularyFile = layout.projectDirectory.file(
    "src/main/telemetry/schema-1/vocab.v${android.defaultConfig.versionCode}.json"
)

// Named after versionCode, so a version bump renames this file. Re-export it with
// `./gradlew :app:exportTelemetryVocabulary`; if its content changed, it must also
// be vendored to the ingest repository before the APK ships. See docs/RELEASING.md.

fun Test.configureTelemetryVocabulary(output: String, expected: String? = null) {
    val unitTest = tasks.named<Test>("testDebugUnitTest").get()
    testClassesDirs = unitTest.testClassesDirs
    classpath = unitTest.classpath
    dependsOn("compileDebugUnitTestKotlin")
    filter.includeTestsMatching("com.gotcha.telemetry.TelemetryVocabularyTest")
    systemProperty("gotcha.telemetry.output", output)
    if (expected != null) systemProperty("gotcha.telemetry.expected", expected)
    outputs.upToDateWhen { false }
}

tasks.register<Test>("exportTelemetryVocabulary") {
    description = "Export the telemetry vocabulary from the app's schema and bundled assets."
    group = "verification"
    configureTelemetryVocabulary(telemetryVocabularyFile.asFile.absolutePath)
}

tasks.register<Test>("verifyTelemetryVocabulary") {
    description = "Fail if the committed telemetry vocabulary differs from the app schema."
    group = "verification"
    val temporaryExport = layout.buildDirectory.file("telemetry-verification/vocab.json")
    configureTelemetryVocabulary(
        temporaryExport.get().asFile.absolutePath,
        telemetryVocabularyFile.asFile.absolutePath
    )
    inputs.file(telemetryVocabularyFile).withPropertyName("committedTelemetryVocabulary")
}

tasks.named("check") { dependsOn("verifyTelemetryVocabulary") }

/**
 * Coverage reporting only — deliberately no `koverVerify` thresholds.
 *
 * A global percentage would be misleading here: most of `com.gotcha.tools` needs a Context,
 * and the Compose files in `com.gotcha.ui` generate synthetic bytecode that pollutes the
 * denominator. The gate is the feature manifest (FeatureCoverageManifestTest); this is the
 * diagnostic that tells you where to aim next. Watch `com.gotcha.tools`, `com.gotcha.agent`
 * and `com.gotcha.data`.
 *
 * Reports: ./gradlew :app:koverHtmlReport -> app/build/reports/kover/html/index.html
 */
kover {
    reports {
        filters {
            excludes {
                classes(
                    "com.gotcha.ui.theme.*",
                    "*ComposableSingletons*",
                    "*\$\$serializer",
                    "*_Factory",
                    "*Kt\$*\$*" // Compose/lambda synthetics
                )
            }
        }
    }
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(rootProject.files("detekt-rules/detekt.yml"))
    // One-off formatting fixes: ./gradlew :app:detekt -PdetektAutoCorrect
    autoCorrect = project.hasProperty("detektAutoCorrect")
}

dependencies {
    // Termux's terminal emulator and view, copied into third_party/termux-terminal (Apache-2.0).
    implementation(project(":termux-terminal"))

    // Compose BOM
    val composeBom = platform("androidx.compose:compose-bom:2024.02.00")
    implementation(composeBom)

    // Core
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.activity:activity-compose:1.8.2")

    // Compose UI
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // Lifecycle + ViewModel Compose
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")

    // Networking: Retrofit + OkHttp
    implementation("com.squareup.retrofit2:retrofit:2.9.0")
    implementation("com.squareup.okhttp3:logging-interceptor:4.12.0")

    // JSON: kotlinx-serialization + Retrofit converter
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.2")
    implementation("com.jakewharton.retrofit:retrofit2-kotlinx-serialization-converter:1.0.0")

    // Secure storage
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // Samosa AI: Google Sign-In via Credential Manager + Google Identity Services.
    // The F-Droid build keeps only the base library and signs in through the
    // account website (see GoogleSignIn): no Play services, no Google Identity.
    implementation("androidx.credentials:credentials:1.3.0")
    if (!fdroid) {
        implementation("androidx.credentials:credentials-play-services-auth:1.3.0")
        implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")
    }

    // HTML parsing for webfetch tool
    implementation("org.jsoup:jsoup:1.17.2")

    // PDF text extraction for document attachments (DocumentParser) and page-structure
    // editing (PdfTool). bouncycastle is pdfbox's crypto provider for encrypted PDFs;
    // it used to be excluded as out of scope, but pdf_edit takes a password argument
    // (bank statements and payslips are routinely locked). The exclusion cannot simply
    // come back: pdfbox registers BouncyCastleProvider for EVERY encrypted PDF, even
    // 40-bit RC4, so without it any password file fails with NoClassDefFoundError
    // (PdfEncryptionTest covers this). R8 strips most of its ~5.6 MB of dex; the
    // provider classes it creates by name are kept in proguard-rules.pro.
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")

    // Media3 Transformer: on-device audio/video editing (MediaEditTool). Wraps
    // MediaCodec/MediaMuxer, so edits are hardware-accelerated and — crucially —
    // transmuxed rather than re-encoded when the edit does not touch pixels, which
    // is what makes a trim take seconds instead of minutes. media3-effect carries
    // the pixel-touching transformations (scale, rotate, speed).
    //
    // Pinned to 1.4.1 deliberately: media3 1.5.0+ requires compileSdk 35 and this
    // module is on 34. Bump both together or not at all.
    //
    // ffmpeg-kit was the obvious alternative and was rejected: its maintainer
    // retired the project and pulled the prebuilt binaries, it adds tens of MB per
    // ABI, and being software-only it is slower on-device than the hardware path.
    // run_termux_command remains the escape hatch for formats MediaCodec cannot
    // open (see the media_editing skill).
    val media3Version = "1.4.1"
    implementation("androidx.media3:media3-transformer:$media3Version")
    implementation("androidx.media3:media3-effect:$media3Version")
    implementation("androidx.media3:media3-common:$media3Version")

    // Connectors: Custom Tabs for the BYO-OAuth consent flow
    implementation("androidx.browser:browser:1.8.0")

    // Connectors: IMAP/SMTP email (JavaMail for Android)
    implementation("com.sun.mail:android-mail:1.6.7")
    implementation("com.sun.mail:android-activation:1.6.7")

    // Health Connect: on-device fitness/health records (no cloud API, no credentials)
    implementation("androidx.health.connect:connect-client:1.1.0-alpha07")
    // connect-client pulls guava at *runtime* scope only, but guava's module metadata
    // constrains com.google.guava:listenablefuture to the empty
    // "9999.0-empty-to-avoid-conflict-with-guava" marker on every configuration — including
    // the compile classpath. Without full guava there too, CameraX's ListenableFuture usage
    // (MediaCaptureTool) no longer compiles. Pinned to the version connect-client already
    // resolves to, so nothing changes at runtime.
    implementation("com.google.guava:guava:31.1-android")

    // Markdown rendering
    implementation("com.halilibo.compose-richtext:richtext-ui-material3:0.17.0")
    implementation("com.halilibo.compose-richtext:richtext-commonmark:0.17.0")
    implementation("io.noties.markwon:core:4.6.2") {
        exclude(group = "com.atlassian.commonmark", module = "commonmark")
    }

    // ML Kit on-device text recognition (for Lens mode OCR) and barcode scanning
    // (GitHub build; the F-Droid build uses ZXing / leaves OCR out instead).
    if (!fdroid) {
        implementation("com.google.mlkit:text-recognition:16.0.1")
        implementation("com.google.mlkit:barcode-scanning:17.3.0")
        implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.7.3")
    }
    // F-Droid barcode scanning: pure-Java ZXing, no Play services.
    if (fdroid) {
        implementation("com.google.zxing:core:3.5.3")
    }

    // CameraX for automated photo capture
    val cameraxVersion = "1.4.0"
    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation("androidx.camera:camera-view:$cameraxVersion")

    // On-device wake word ("Hey Gotcha") via OpenWakeWord ONNX models run with
    // Microsoft's official ONNX Runtime. The three models live in
    // app/src/github/assets/openwakeword (see docs/MODEL_CARD.md). Left out of
    // the F-Droid build, where the wake word is stubbed out.
    if (!fdroid) {
        implementation("com.microsoft.onnxruntime:onnxruntime-android:1.26.0")
    }

    // Static analysis
    detektPlugins("io.gitlab.arturbosch.detekt:detekt-formatting:1.23.6")
    detektPlugins(project(":detekt-rules"))

    // Debug
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    // Unit tests
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.7.3")
    // Robolectric tier: runs Context-dependent tools on the JVM, and via @Config(sdk = [...])
    // exercises SDK_INT branches across API levels far more cheaply than an emulator matrix row.
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core-ktx:1.6.1")
    testImplementation("io.mockk:mockk:1.13.13")

    // Instrumented tests
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.test:core-ktx:1.7.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("androidx.test.ext:junit-ktx:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
