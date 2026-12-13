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
it.** The plan for publishing it is in "Making Gotcha Shell public" below.
Gotcha Shell remains available in the GitHub build. In the F-Droid build:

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

The F-Droid build is signed with our key (see "Plan"), so Gotcha Shell would
work with it. It is hidden anyway: the F-Droid build cannot install it, and
pointing to a closed-source add-on would bring the *NonFreeAdd* anti-feature.
Once Gotcha Shell is public and on F-Droid (Phase 6), the F-Droid build shows
the Shell screens again and sends the user to Shell's F-Droid listing to
install it.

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

- **Usage data.** Decided: the F-Droid build sends usage data, on by default,
  with the same switch under Settings ▸ Privacy and the same up-front consent
  where the law asks for it. `TELEMETRY_URL` and `TELEMETRY_KEY` therefore go
  into F-Droid's public recipe; the key is an ingest key that already ships in
  the APK, not a secret. Expect the *Tracking* anti-feature. A reviewer may ask
  for usage data to be off by default; if that becomes a condition for
  inclusion, the F-Droid build's default can change without touching the
  GitHub build.
- **Feedback form, influencer form.** Both stay blank in the F-Droid build,
  which hides them, as in any build without those settings.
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
and publishes `app/build/outputs/apk/release/app-release.apk` as `Gotcha.apk`,
and devices update from that APK through `update.json`. The only change to
`release.yml` is an added step that also publishes the F-Droid reference APK
(see "Plan", Phase 3); every existing step stays as it is.

**Decided: a build switch, not product flavors.**

- `./gradlew assembleRelease` with no switch builds exactly what it builds
  today, to the same path.
- `./gradlew assembleRelease -Pfdroid` builds the F-Droid version. It swaps in
  F-Droid source files for the parts that differ and drops the dependencies in
  section 1 (and ONNX Runtime, if the wake word is left out). F-Droid's recipe
  passes the switch.

Android product flavors (`full` and `fdroid`) are the more common way to do
this, but with flavors `assembleRelease` builds both versions and the APK moves
to `apk/full/release/app-full-release.apk`. That breaks `release.yml` until it
is updated, which is a change to the release pipeline the switch avoids.

CI builds the F-Droid version on every PR (`assembleDebug
-Pfdroid`, then `fdroid scanner` on the APK). That way a change that breaks it,
such as a new Google dependency, fails the PR instead of F-Droid's next build.

Gotcha Shell's source stays in its own repository, private until Phase 5 of
the plan. This repository is already public, so building an F-Droid version
from it exposes nothing new.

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
5. Publish the full history, which a scan found free of secrets, unless the
   review in step 4 finds a document that must stay private: then publish a
   single fresh commit, since trimming a file at the tip leaves it in the
   history.
6. Confirm every contributor agrees to the relicence.

### B. Keeping Pro

- **Nothing is strictly required.** The tier check in Gotcha and the key
  pairing keep working for official builds.
- **Optional: Shell checks a signed licence itself.** The backend signs a
  short-lived token (account, tier, expiry). Shell holds the public key and
  refuses `run`, `startJob` and `openSession` without a valid token. Gotcha
  hands the token over through a new Binder method (an additive change,
  interface 7). This puts the check in the app that does the work and makes it
  harder to get around on a modified phone. A rebuild with the check removed
  still gets around it: nothing local can prevent that.
- With one signing key for both channels (C4), the key pairing stays, so the
  signed licence is optional hardening.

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
4. **Signing: reproducible builds, one key (decided).** F-Droid would otherwise
   sign each app with its own key, which breaks the signature permission and
   the certificate pin between the two apps. With reproducible builds F-Droid
   ships our signed APKs and nothing in the trust model changes. The hard part
   is the native code, `libshellspawn.so` and PRoot, which must come out
   byte-identical: pinned NDK and CMake versions (already pinned), build-path
   flags such as `-ffile-prefix-map`, and stable build IDs. Shell has a single
   build for both channels, so its normal release APK, published as a public
   GitHub release asset, is the one F-Droid compares against.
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

## Plan

The goal is to support F-Droid without breaking anything that works in the
GitHub build today, with Gotcha Shell a Samosa Pro feature in both channels.

### Rules that hold in every phase

- **The GitHub build does not change for its users.** `Gotcha.apk`, its file
  path, `update.json`, the self-updater and the signing key stay as they are.
  Every phase ships through the normal release flow.
- **Shell's Binder interface only grows.** No method in `IShellService.aidl` is
  removed or reordered: released Gotcha versions call methods by position. A
  method that is no longer needed stays and does nothing.
- **Gotcha never raises its required interface version for this work.**
  Gotcha refuses a Shell older than `CompanionShellBackend.INTERFACE_VERSION`
  (6), so raising it would cut off every Pro user who has not updated Shell.
  New features are used only when the Shell in front of Gotcha reports that it
  has them.
- **Code decides by `BuildConfig.CHANNEL`, never by parsing the version
  name.**

### One key, two channels

- Both channels are signed with our release key. F-Droid builds from source,
  checks that its APK matches ours apart from the signature, and then ships
  ours (reproducible builds).
- The F-Droid build has `versionName` `<version>+fd`, for example `2.1.0+fd`,
  and `BuildConfig.CHANNEL = "fdroid"`. The suffix is for people, support,
  backend logs and usage data, which already reports `VERSION_NAME`. `+` is
  used, not `_`, because `compareSemver` in `NotificationDispatcher.kt` ignores
  what follows a `+`; with `_fd` it would read `2.1.3_fd` as `2.1.0` and hide
  server notifications meant for 2.1.3 and later.
- Both channels share the **same `versionCode`**. F-Droid offers an update only
  when the `versionCode` is higher than the installed one; GitHub users get
  each release from the in-app updater first, and F-Droid publishes days
  later with the same code, so it does not pull them onto the F-Droid build.
- Gotcha Shell has one build for both channels and no suffix.

### Phase 1: Gotcha's `-Pfdroid` switch

- Behind the switch: drop ML Kit, `credentials-play-services-auth`, `googleid`,
  `kotlinx-coroutines-play-services` and ONNX Runtime; QR scanning through
  ZXing; Lens OCR off; no wake word; sign-in through the Samosa website only;
  no updater, its notification and About row, or `REQUEST_INSTALL_PACKAGES`;
  Gotcha Shell hidden as section 2 describes, with Termux as the shell.
- `versionName` gets `+fd` and `BuildConfig.CHANNEL` is `"fdroid"`; without
  the switch, `CHANNEL` is `"github"` and the version name is unchanged.
- `ShellEntitlement` is in both builds.
- Server notifications that ask for an update are worded or targeted by
  channel, so an F-Droid user is never sent to GitHub.
- Usage data stays on by default and carries the channel. Adding the channel
  is a vocabulary change and follows the telemetry steps in
  [RELEASING.md](RELEASING.md).
- CI builds the F-Droid version on every PR and runs `fdroid scanner` on it.
- Before release: the GitHub release APK's dependency list and manifest
  permissions are identical to the previous release, and it is still written
  to `app/build/outputs/apk/release/app-release.apk`.

### Phase 2: Gotcha Shell builds PRoot in

- C1 and C2, in every build. Shell uses the PRoot it carries and ignores or
  removes an old downloaded copy; it never touches the Ubuntu system or the
  user's files in it.
- `offerRuntime` stays in the interface and does nothing.
- Gotcha skips its runtime fetch for a Shell that carries PRoot and keeps it
  for an older Shell, telling them apart by Shell's version.
- Before release, test all four combinations: old Gotcha with new Shell, new
  Gotcha with old Shell, both new, and an update over an existing Linux system
  with files in it.
- The new Shell reaches users through the existing Pro download in Gotcha.

### Phase 3: Reproducible builds and the reference APKs

- Prove it locally first: build each app twice in clean environments and
  compare the bytes. Gotcha has no native code of its own once ONNX Runtime is
  left out, so it should be straightforward; Shell needs the steps in C4.
- `release.yml` gains a step that builds `-Pfdroid`, signs it with the same
  key and uploads it as an extra release asset, `Gotcha-fdroid.apk`.
  `Gotcha.apk` and `update.json` are untouched, and the in-app updater only
  ever sees `Gotcha.apk`.
- Shell's release publishes its APK as a public GitHub release asset. That
  does not weaken Pro, which rests on Gotcha's tier check and the key pairing,
  not on who can download the APK.
- If Shell's build will not reproduce, do not fall back to F-Droid's signing:
  distribute both apps from our own F-Droid repository, signed with our key,
  until it does. Gotcha's f-droid.org listing does not depend on it.

### Phase 4 (optional): signed licence in Shell

Hardening only, since the key pairing stays (B). If done, it takes three
releases: the backend issues tokens; Gotcha sends one only to a Shell that
supports it; Shell checks it and only logs the result, and refuses without a
valid token in a later release, once no Gotcha in use lacks token support.

### Phase 5: Publish Gotcha Shell's source

A, then make the repository public. No app change; Gotcha's next release
updates the legal text that calls Shell proprietary.

### Phase 6: F-Droid submissions

- Gotcha first, after Phase 3, with Shell hidden in its F-Droid build. Gotcha
  is the easy reproducible build, so the harder native build in Shell cannot
  hold up its listing.
- Gotcha's recipe passes `-Pfdroid`, the real `SAMOSA_API_URL` and
  `SAMOSA_DASHBOARD_URL` (without them the release build keeps the Pro check
  on and the shell stays off, so a mistake fails safe), `TELEMETRY_URL` and
  `TELEMETRY_KEY`, and points at `Gotcha-fdroid.apk` for the comparison.
  F-Droid's update checker reads `versionName` from the Gradle file, which has
  no `+fd`; check whether the recipe must state the suffixed name.
- Shell after Phases 2–5. Then the F-Droid Gotcha shows the Shell screens
  again and sends the user to Shell's F-Droid listing to install it.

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
   (and 4: the wake word is left out).
3. **A CI job** that builds the F-Droid version and scans it on every PR.
4. **A build recipe**, submitted as a merge request to
   [`fdroiddata`](https://gitlab.com/fdroid/fdroiddata) on GitLab.
5. **Reproducible builds and the published reference APKs** (Phase 3).

## Decisions

- **Gotcha Shell** will be made public and stay Pro-only in both channels.
  Until it is on F-Droid, the F-Droid build hides it and uses Termux.
- **Hosting:** the code stays in this GitHub repository, and F-Droid builds
  from its tags. The GitHub release build stays as it is.
- **Build switch** `-Pfdroid`, not product flavors.
- **One signing key** for both channels, through reproducible builds.
- **Versions:** the F-Droid build is `<version>+fd` with the same
  `versionCode`; code branches on `BuildConfig.CHANNEL`.
- **ML Kit:** ZXing for QR codes; Lens OCR off in the F-Droid build for now.
  Tesseract can be added later if users ask.
- **Wake word:** left out of the F-Droid build for now, which also defers the
  model-licence question (section 5).
- **Usage data:** sent by the F-Droid build, on by default.
- **Samosa AI sign-in** works in the F-Droid build, through the website.
- **Gotcha Shell's history:** published in full unless the doc review finds
  something that must stay private.
- **Signed licence in Shell:** optional (Phase 4).
