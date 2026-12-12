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

**Until Gotcha Shell's source is published, the F-Droid build ships without
it.** The plan for publishing it is in "Making Gotcha Shell public" below. Gotcha Shell remains available in the GitHub build. In the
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

## Where the code lives and how it is built

**The code stays in this repository on GitHub.** F-Droid does not host source.
Its build recipe lives in F-Droid's own
[`fdroiddata`](https://gitlab.com/fdroid/fdroiddata) repository and points at
this repository's URL. When a `v<versionName>` tag is pushed, F-Droid's build
server clones this repository at that tag and builds its own APK. No fork,
mirror or `fdroid` branch is needed. A separate branch or repository would fall
behind `development` with every PR and need merging by hand for each release.

The GitHub release must not change: `release.yml` builds `:app:assembleRelease`
and publishes `app/build/outputs/apk/release/app-release.apk`, and devices
update from that APK through `update.json`.

**Recommended: a build switch, not product flavors.**

- `./gradlew assembleRelease` with no switch builds exactly what it builds
  today, to the same path, so `release.yml` needs no change.
- `./gradlew assembleRelease -Pfdroid` builds the F-Droid version. It swaps in
  F-Droid source files for the parts that differ and drops the dependencies in
  section 1 (and ONNX Runtime, if the wake word is left out). F-Droid's recipe
  passes the switch.

Android product flavors (`full` and `fdroid`) are the more common way to do
this, but with flavors `assembleRelease` builds both versions and the APK moves
to `apk/full/release/app-full-release.apk`. That breaks `release.yml` until it
is updated, which is a change to the release pipeline the switch avoids.

Either way, CI builds the F-Droid version on every PR (`assembleDebug
-Pfdroid`, then `fdroid scanner` on the APK). That way a change that breaks it,
such as a new Google dependency, fails the PR instead of F-Droid's next build.

Gotcha Shell's source stays in its own private repository. This repository is
already public, so building an F-Droid version from it exposes nothing new.

## Making Gotcha Shell public

The direction now is to publish Gotcha Shell's source and keep the shell for
Samosa Pro accounts. Until it is published, section 2 applies: the F-Droid
build leaves Gotcha Shell out. This section covers what changes in the Gotcha
Shell repository (checked against its `development` branch) and what that
changes here.

### How Pro is enforced today

| Gate | Where | Once Shell is public |
| :--- | :--- | :--- |
| Tier check (`ShellEntitlement`) | Gotcha | Still holds in official builds |
| Key pairing: Gotcha Shell answers only apps signed with Gotcha's release key | Shell's manifest, `CallerCheck.kt`, `PINNED_CERT_SHA256` | Still holds: a modified Gotcha cannot use the official Shell |
| Only Pro accounts can download the Shell APK | Backend and `CompanionApkInstaller` | Gone: anyone can build Shell from source |
| The backend gives the runtime download link only to Pro accounts | `RuntimeSource.kt` | Already ineffective: the bundle is a public release of `gotcha-proot-dist` |

Gotcha Shell itself does no Pro check. Shell's `plan.md` ("Pro access")
already accepts that someone who rebuilds both apps under their own key gets a
shell without paying. Publishing does not change that rule, but it makes the
rebuild easier: today it needs a copy of the closed APK. Official builds still
require Pro.

### A. Publishing

1. Replace the proprietary `LICENSE` with AGPL-3.0, matching Gotcha, and
   rewrite the README's licence section. PRoot (GPL-2.0-only) stays a separate
   program started by Shell, so the two licences do not conflict.
2. Rewrite `docs/licensing.md`. Its central rule, never to link or embed
   PRoot, existed only to keep Shell proprietary. Retire
   `docs/implementation-plan-closed-source.md`.
3. Fix stale comments, such as `RuntimeSource.kt` calling the distribution
   repository private.
4. Review the internal docs (backend specifications, security audit, handoff
   and review notes) and keep, trim or move each before the repository goes
   public.
5. Decide whether to publish the full history or a single fresh commit. A scan
   found no secrets in the history.
6. Confirm every contributor agrees to the relicence.

### B. Keeping Pro

- **Nothing is strictly required.** The tier check in Gotcha and the key
  pairing keep working for official builds.
- **Recommended: Shell checks a signed licence itself.** The backend signs a
  short-lived token (account, tier, expiry). Shell holds the public key and
  refuses `run`, `startJob` and `openSession` without a valid token. Gotcha
  hands the token over through a new Binder method (an additive change,
  interface 7). This puts the check in the app that does the work and makes it
  harder to get around on a modified phone. A rebuild with the check removed
  still gets around it: nothing local can prevent that.
- **The signed licence becomes required** if the F-Droid builds are not
  reproducible (C4), because then the key pairing has to be loosened and the
  licence is the only gate left.

### C. F-Droid

1. **Build PRoot into the APK from source.** The build already exists
   (`GOTCHA_BUNDLE_PROOT` in `CMakeLists.txt`, the `-PbundleProot` switch, and
   the `proot` and `libandroid-shmem` git submodules, which F-Droid supports),
   but it is limited to debug builds and blocked for release, including by
   `checkReleaseApkLicences`. Make it the release path, rename the
   `bundled-debug` version marker in `Proot.kt`, and ship the PRoot, talloc and
   libandroid-shmem licence texts in `assets/licenses/`.
2. **Remove the runtime download.** With PRoot built in, `ProotInstaller.kt`,
   `RuntimeSource.kt` and its backend lookup, `offerRuntime` in the Binder
   interface, and Gotcha's runtime fetch and "Linux runtime" row are no longer
   needed, in every build. The Ubuntu base image still downloads from
   Ubuntu's own server, as Termux-style apps on F-Droid do; confirm with
   F-Droid that this is accepted.
3. **Keep `targetSdk = 28`.** It is what allows running files from app
   storage, and F-Droid does not enforce Google Play's target level.
4. **Signing.** F-Droid signs each app with its own key, which breaks the
   signature permission and the certificate pin between the two apps. Either:
   - **reproducible builds for both apps (recommended):** F-Droid ships our
     signed APKs and nothing in the trust model changes. The hard part is the
     native code, `libshellspawn.so` and PRoot, which must come out
     byte-identical: pinned NDK and CMake versions (already pinned), build-path
     flags such as `-ffile-prefix-map`, and stable build IDs; or
   - **loosen the trust:** drop the signature-only permission and pin F-Droid's
     Gotcha certificate as well. Then the signed licence (B) is the Pro gate.
5. **Store-listing files** for Shell. It has no launcher icon, which F-Droid
   accepts, but the listing still needs one.

### What changes in Gotcha

- The F-Droid build keeps the Shell screens and `ShellEntitlement`, so Pro is
  still required there. Only the install step differs: it sends the user to
  Shell's F-Droid listing instead of downloading the APK. Section 2's list of
  hidden Shell rows and offers no longer applies.
- Expect the *NonFreeNet* anti-feature on both apps, since the shell needs a
  paid Samosa account.
- C2 removes Gotcha's runtime fetch in every build.

### Order

1. A, with every contributor's agreement.
2. C1 and C2 in every build; they simplify the code even without F-Droid.
3. Reproducible builds (C4) for both apps.
4. If those work, the signed licence (B) is optional hardening. If not, build
   it before submitting.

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

2. **The `-Pfdroid` build switch** (see above) that leaves out sections 1–3
   (and 4, unless ONNX Runtime is built from source).
3. **A CI job** that builds the F-Droid version and scans it on every PR.
4. **A build recipe**, submitted as a merge request to
   [`fdroiddata`](https://gitlab.com/fdroid/fdroiddata) on GitLab.
5. **Optional: reproducible builds.** These let F-Droid ship the APK signed with
   our key, so users could move between the GitHub and F-Droid builds. The
   release build has no minification, which helps, but both builds would need
   identical build settings.

## Decisions

Made:

- **Gotcha Shell** will be made public and stay Pro-only (see "Making Gotcha
  Shell public"). Until then it is left out of the F-Droid build and Termux is
  the shell there (section 2).
- **Hosting:** the code stays in this GitHub repository, and F-Droid builds
  from its tags. The GitHub release build stays as it is.

Open:

1. What replaces ML Kit: ZXing plus Tesseract, or no OCR in the F-Droid build?
2. Is ONNX Runtime built from source, or is the wake word left out of the
   F-Droid build?
3. Build switch (`-Pfdroid`, recommended) or product flavors?
4. Publish Gotcha Shell's full history, or a single fresh commit?
5. Reproducible builds for both apps, or a signed licence in Shell with
   looser key pairing?

The smallest build likely to be accepted leaves out Gotcha Shell, the updater,
ML Kit, Google sign-in and the wake word, sends no telemetry, and ships the
store-listing files above.
