# Publishing Gotcha on F-Droid

Gotcha is released only as an APK on GitHub Releases. This page records what
stands between the current code and an F-Droid listing, checked against the
code as of v2.0.1 (`versionCode` 11).

**Verdict: not ready yet.** F-Droid's
[inclusion policy](https://f-droid.org/docs/Inclusion_Policy/) requires three
things the current build does not meet:

- every dependency is free software, built from source;
- the app does not download and install executable code;
- the app does not update itself.

None of this needs a rewrite. The usual approach is an `fdroid` product flavor
that leaves the affected parts out, while the GitHub build stays as it is.

## Blockers

### 1. Proprietary Google libraries

F-Droid's scanner rejects these dependencies in `app/build.gradle.kts`:

| Dependency | Used for | Used in |
| :--- | :--- | :--- |
| `com.google.mlkit:text-recognition` | Lens OCR | `service/AssistiveBallService.kt` |
| `com.google.mlkit:barcode-scanning` | QR codes | `service/QrCodeScanner.kt` |
| `androidx.credentials:credentials-play-services-auth`, `com.google.android.libraries.identity.googleid:googleid` | Google sign-in fallback | `auth/SamosaAuthManager.kt` |
| `org.jetbrains.kotlinx:kotlinx-coroutines-play-services` | Awaiting ML Kit tasks (pulls in `play-services-tasks`) | the ML Kit call sites |

Only these three files use them, so they can be split out per flavor:

- **Sign-in:** drop the Google fallback. Sign-in through the Samosa website
  (`SAMOSA_DASHBOARD_SIGN_IN`) already works without Play Services.
- **Barcodes:** switch to ZXing.
- **OCR:** use Tesseract (`tesseract4android`), or turn Lens OCR off in the
  F-Droid build.

### 2. Gotcha Shell companion install

`tools/CompanionApkInstaller.kt` downloads the Gotcha Shell APK from the Samosa
backend and installs it. Gotcha Shell's source is not published, so this is
both downloaded executable code and a non-free add-on. f-droid.org accepts only
apps it builds from public source, so Gotcha Shell cannot be listed there
either.

**Decision: Gotcha Shell stays closed source, and the F-Droid build ships
without it.** Gotcha Shell remains available in the GitHub build. In the
F-Droid build:

- Termux, which is itself on F-Droid, is the only shell backend for
  `run_shell`.
- `CompanionApkInstaller` and the "Get Gotcha Shell" action are left out.
- The Gotcha Shell rows under Settings ▸ Shell (state, Repair, Reset,
  Uninstall, Open terminal) and the Linux runtime row are hidden. Settings ▸
  Shell shows Termux only.
- The offers that point at the Linux shell (the card under a chat that needed
  it, the Shell entries in the Pro offers) are hidden. Pro offers for credits
  and models can stay. Leaving out any mention of Gotcha Shell, including a
  link to the GitHub build, keeps the *NonFreeAdd* anti-feature off the
  listing.

Even a user who installs Gotcha Shell from GitHub could not use it with the
F-Droid build. Gotcha Shell only accepts callers signed with its own key (the
`com.gotcha.permission.SHELL` signature permission and the check in
`tools/CompanionConnection.kt`), and F-Droid signs Gotcha with F-Droid's key.
The F-Droid build should therefore never offer the companion, rather than offer
it and fail.

If F-Droid users should be able to get Gotcha Shell later, the route is our own
F-Droid repository: it may hold closed-source apps, and it ships APKs signed
with our key, so the signature check passes. That is separate from the
f-droid.org listing and needs nothing from it.

### 3. Self-updater

`updater/AppUpdateManager.kt` reads `update.json` from GitHub and installs the
new APK. F-Droid does not allow in-app updates, and they could not work anyway:
F-Droid signs with its own key, so a GitHub APK cannot install over an F-Droid
one. Remove the updater, its notification and settings row, and the
`REQUEST_INSTALL_PACKAGES` permission from the F-Droid build. Once the Shell
installer is gone too, nothing else needs that permission.

## Likely review problems

### 4. ONNX Runtime

`com.microsoft.onnxruntime:onnxruntime-android`, used by the "Hey Gotcha" wake
word, is MIT-licensed but ships prebuilt native `.so` files. F-Droid reviewers
usually ask for native code to be built from source, which for ONNX Runtime is a
heavy CMake/NDK build. The fallback is to leave the wake word out of the F-Droid
build.

### 5. Wake-word model licences

`docs/MODEL_CARD.md` gives Apache-2.0 for the three models in
`app/src/main/assets/openwakeword/`. However, openWakeWord's own pretrained
models are CC BY-NC-SA 4.0 because of their training data, and `hey_gotcha.onnx`
was trained on some of the same sources (ACAV100M/AudioSet features, FMA
music). Expect a reviewer to ask. Before submitting, confirm the upstream
licences of `melspectrogram.onnx` and `embedding_model.onnx`, and how much the
training data's licences constrain `hey_gotcha.onnx`.

## Fine as is, or a decision only

- **Telemetry, feedback form, influencer form.** All are off when their build
  settings are blank, which is what F-Droid's build would have. Keep them blank
  there: setting them would add the *Tracking* anti-feature, and data sent by
  default would draw objections.
- **Samosa backend.** A build from source points at the placeholder
  `api.samosa-ai.example`. F-Droid's build recipe is public, so for Samosa
  sign-in to work, the real `SAMOSA_API_URL` and `SAMOSA_DASHBOARD_URL` go into
  public metadata. That should be acceptable, since both URLs can already be
  read from the released APK.
- **Anti-features.** Expect *NonFreeNet* (Samosa AI, and hosted model providers
  such as OpenAI). It is a label on the listing and does not block inclusion.
  Leaving Gotcha Shell out (section 2) keeps *NonFreeAdd* off.
- **Permissions.** Accessibility, SMS, call log, all-files access, root and the
  like are fine: F-Droid has no rules like Google Play's here.
- **Other libraries.** The Health Connect client, Media3, CameraX,
  pdfbox-android, JavaMail for Android, Jsoup, Markwon, compose-richtext,
  security-crypto and the vendored Termux terminal are all free software.
- **Update detection.** The `v<versionName>` tags and the plain
  `versionCode`/`versionName` in `app/build.gradle.kts` let F-Droid pick up new
  versions with `UpdateCheckMode: Tags`.

## Missing pieces

1. **Store-listing text and images**, which F-Droid reads from the repository:

   ```
   fastlane/metadata/android/en-US/
     title.txt
     short_description.txt
     full_description.txt
     changelogs/<versionCode>.txt
     images/icon.png
     images/phoneScreenshots/
   ```

2. **An `fdroid` product flavor** that leaves out sections 1–3 (and 4, unless
   ONNX Runtime is built from source).
3. **A build recipe**, submitted as a merge request to
   [`fdroiddata`](https://gitlab.com/fdroid/fdroiddata) on GitLab.
4. **Optional: reproducible builds.** These let F-Droid ship the APK signed with
   our key, so users could move between the GitHub and F-Droid builds. The
   release build has no minification, which helps, but both builds would need
   identical build settings.

## Decisions

Made:

- **Gotcha Shell** stays closed source and is left out of the F-Droid build;
  Termux is the shell there (section 2).

Open:

1. What replaces ML Kit: ZXing plus Tesseract, or no OCR in the F-Droid build?
2. Is ONNX Runtime built from source, or is the wake word left out of the
   F-Droid build?

The smallest build likely to be accepted leaves out Gotcha Shell, the updater,
ML Kit, Google sign-in and the wake word, sends no telemetry, and ships the
store-listing files above.
