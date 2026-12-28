# Changelog

All notable changes to Gotcha are documented here.

## [Unreleased]

## [2.1.6]
### Changed
- **The F-Droid build does not register while usage data is off.** It used to
  register the install and send the choice even then. It now contacts the
  usage-data server only after you accept the terms, and only while usage data
  is on.

### Fixed
- **Settings and the privacy text say what is sent with usage data off.** The
  GitHub build said "Nothing is sent", although the install registration and
  the choice itself are.
- **A text refused by the phone is no longer blamed on the permission.** When
  the SMS permission is granted, for example in airplane mode, Gotcha now says
  that the phone refused the text.

## [2.1.5]
### Changed
- **You see the whole email before it is sent.** The question lists everyone
  who gets it (To, Cc and Bcc), then the subject and the full message, which
  scrolls. It now also appears in chats that skip protections. Other long
  questions scroll too, in the chat and during voice calls.
- **Gotcha asks before every call and text.** The question shows the number,
  with the name if it is in your contacts, and for a text the whole message and
  when it goes out. It also appears in chats that skip protections. Tasks Gotcha
  hands to a sub-agent can no longer call or text.
- **The F-Droid build registers the install only after you accept the terms.**
  Until then it sends no usage data and no registration, and its first screen
  always offers the usage-data choice.
- **The first screen no longer asks you to accept the Samosa AIR terms.** They
  apply only if you sign in to Samosa AI, so you agree to them there, where you
  can now also read them in full.
- **The Terms match the app's license.** Section 3 used to forbid copying,
  changing or sharing the app, which the AGPL allows. It now says that the app
  is licensed under the AGPL and that the Terms limit none of those rights.
- **On-device navigation checks its work.** Gotcha looks at the screen again
  after each step instead of acting on an old picture of it, and tells you when
  a task was only partly done or was blocked. It asks for a special permission
  once instead of repeating the question. Screenshots for debugging are now
  saved only if you turn that on in Settings, and only the last 8 are kept.

### Fixed
- **The first start no longer stalls after "I agree".** The tour read every
  setting again for each one that was saved; it now reads them once per save.
  On slow devices this could end in "Gotcha isn't responding".
- **A text that was not sent is reported as not sent.** Gotcha now waits for
  the phone's answer and says why, for example when there is no mobile
  service. Before, it said "Sent" even when the network had refused the text.
- **A voice message is no longer lost when it cannot be transcribed.** The
  recording stays on the phone, and you can retry the same recording, use the
  part that was understood, or cancel, which deletes it. This works in the
  chat, in calls and in the side panel, and after the app was closed. Android's
  own speech recognizer gives apps no recording, so there you speak again.
- **You are told when Gotcha cannot read a reply aloud.** It says why, for
  example no connection or no voice installed, and offers to try again.

## [2.1.4]
### Changed
- **Smaller release APKs.** Release builds now run R8, which removes unused
  library code: the F-Droid APK drops from 77 MB to 21 MB. Class and method
  names are kept, so crash reports stay readable.

## [2.1.3]
### Changed
- **Release APKs no longer carry Google's dependency metadata.** Android's
  build tools added an encrypted list of the app's libraries to the APK
  signature, readable only by Google Play. F-Droid does not accept APKs with
  it, so it is now left out of both builds. Nothing else changes.

## [2.1.2]
### Changed
- **Settings › About shows "F-Droid" in the F-Droid build**, next to the
  version and build number, so the two builds can be told apart at a glance.
  Usage data from the F-Droid build also reports its version with `+fd`.

### Fixed
- **Image generation works when no image model is chosen.** The default was a
  model the server does not offer, so drawing an image failed with an access
  error (HTTP 403). It now uses `samosa-image`.

## [2.1.1]
### Changed
- **The F-Droid build has the same version name as the GitHub build.** It no
  longer ends in `+fd`, so F-Droid can fetch the matching signed APK from the
  GitHub release and ship that. Settings shows the same version for both builds.

## [2.1.0]
### Added
- **Image generation in chat.** In Operator mode the assistant can draw what
  you ask for. The picture appears in the conversation and is saved in the
  chat's folder, and Save and Share hand over the original file at full
  quality. It uses credits, so it is not available in Monitor mode, and the
  image model shown in Settings is the one that is actually used.
- **An F-Droid build.** `./gradlew assembleRelease -Pfdroid` builds Gotcha with
  only free software: QR codes are read with ZXing instead of ML Kit, sign-in
  goes through the Samosa website, and the wake word, Lens text copying, the
  self-updater and Gotcha Shell are left out. Its version name ends in `+fd`.
  A server notification can now say which build it is for, and usage data
  says which build sent it. The GitHub build is unchanged.

### Changed
- **Gotcha Shell 0.3.0 needs no separate runtime download.** Gotcha Shell 0.3.0
  and later carry the Linux runtime in their own app. Gotcha recognises them,
  no longer fetches the runtime for them, and hides the "Linux runtime" row in
  Settings. Older Gotcha Shell versions work as before.
- **A task that needs special access carries on once you grant it.** When a
  tool needs access such as All files access, display over other apps or
  Do Not Disturb, Gotcha opens the setting and waits instead of failing at
  once. It continues as soon as you grant it, and stops if you come back
  without granting it.

## [2.0.1]
### Fixed
- **Usage data is actually sent.** 2.0.0 turned usage data on by default, but the
  release build compiled without the telemetry endpoint, so nothing ever left the
  phone. The release job now carries the endpoint and fails if it is missing, so a
  build that cannot send cannot ship again. The switch, the "what we send" list and
  Section 11 of the data retention policy were always correct; only the delivery
  was not.

## [2.0.0]
### Added
- **Gotcha installs Gotcha Shell for you.** A Pro or influencer account gets a
  *Get Gotcha Shell* action on the Linux-shell page; the app downloads the
  companion APK from the hub, verifies it, and hands it to the system installer.
  Until now the companion had to be sideloaded, and the page said so.
- **The download is verified before anything is installed.** Size, digest,
  package name and version are checked against what the server advertised, and
  the APK's signing certificate must match Gotcha's own — that last check is
  what stops a substituted build, and it needs no pin because the key cannot
  change without a new Gotcha release.
- **The user is warned before the install prompt.** Android will ask to allow
  installs from Gotcha, and Play Protect may warn; neither can be suppressed, so
  the page explains both first instead of leaving an unexplained blocker.
- **The Linux system installs itself** once the companion is available. It is
  not optional — without it the shell cannot start — so it is no longer a
  separate button that invites an installed-but-unusable state.
- Real download progress for the APK, with byte counts, so a multi-megabyte
  fetch no longer looks frozen.
- **Privacy page.** Settings ▸ Privacy shows what Gotcha has recorded about
  its use on your phone: chats, voice calls, requests and how many finished,
  actions taken, the models used and crashes. It is worked out on the phone
  and sent nowhere.
- **Usage data, on by default.** Gotcha sends counts and outcomes, such as
  agent runs, model requests, tool calls, voice calls and shell commands, to
  help improve it: never your messages, screen, files, contacts, commands or
  app names. Turn it off on Settings ▸ Privacy, which also shows exactly what
  is sent. Where the law asks for a choice up front, the switch is also on the
  first screen. Section 11 of the data retention policy covers it.
- **Gotcha stops ML Kit's usage logs.** Text and barcode recognition run on
  the phone, but the library also sent its own usage logs to Google. It no
  longer does.
- **Linux runtime row in Settings ▸ Shell ▸ Gotcha Shell.** The shell's runtime is
  downloaded on first use rather than shipped in its APK, so it has its own
  setup check next to "Gotcha Shell" and "Linux system": downloaded and
  verified, downloading, or not yet fetched.
- **Gotcha fetches the runtime source.** That route needs the account's session
  and tier, which the companion does not have, so Gotcha asks the backend
  (`GET /gotcha/shell/runtime/latest`) and hands the answer to the shell before
  a command needs it. The companion still checks the bundle against a SHA-256
  compiled into its own APK: this chooses where the bytes come from, never which
  bytes they are.
- **Third-party notices** in the Legal screen, including the Apache Commons
  Compress licence and notice it had been missing.
- **A Linux shell for the assistant** (#181). Samosa Pro and Influencer
  accounts can install Gotcha Shell, a separate app that gives the assistant a
  full Ubuntu system (`run_shell`, `pull_from_shell`). It is a separate
  app with its own Android sandbox, so nothing a command does can change Gotcha's settings, chats or
  memory, and what a command prints reaches the model marked as untrusted.
  Settings ▸ Shell ▸ Gotcha Shell shows its state and offers Repair, Reset and
  Uninstall.
  Termux stays as the fallback.
- **A terminal of your own** (Settings ▸ Shell ▸ Gotcha Shell ▸ Open terminal). Type
  commands in that Linux system yourself, with the full screen of programs like
  vim, an Esc, Tab, Ctrl and Alt bar and arrow keys, pinch to zoom, and the
  terminal resizing with the keyboard and with rotation. The session keeps
  running when you rotate the phone or leave the screen; "End the session" or
  `exit` ends it. The assistant does not see what you type there. Built on
  Termux's terminal emulator and view (Apache-2.0, see
  `third_party/termux-terminal`).
- **Sign in to Samosa AI on the Samosa website.** Tapping sign-in opens the
  Samosa AI website inside Gotcha. Sign in there once and Gotcha is signed in,
  even if Android closed Gotcha while the page was open. "Use Google instead"
  still signs in the old way.
- **Manage your Samosa account from Gotcha.** When signed in, Manage account
  opens the Samosa AI website for usage, devices and billing, and Add credits
  sits next to your credit balance. Credits bought there show up when you come
  back.

- **A Samosa account row in the drawer** (#190), opening a new Account screen
  with your plan, credits, Add credits and sign-out. Samosa AI models your plan
  doesn't include are shown locked, and Samosa AI model names are picked from
  the list instead of typed.
- **Samosa Pro and Samosa AI offers** (#185). The drawer, the account card and
  the Gotcha Shell page offer Samosa Pro to Free accounts and Samosa AI to
  people on their own key. A card under the chat appears when a request needs
  the Linux shell, or runs out of credits or hits a rate limit that a plan
  would lift. The Linux shell is offered at most once per chat and never in a
  voice call, and an occasional Home dialog stops after three dismissals.
- **Samosa AIR Terms of Service** (#192), on the Legal page and in the
  first-launch dialog. Everyone is asked to accept the legal documents again,
  and signing in to Samosa AI says the AIR terms apply.
- **Gotcha can change more of its own settings** (#193): the tip time, quiet
  hours, on-device speech recognition, Night Light for screenshots, the
  preferred currency, connector auto-refresh and the apps proactive help
  ignores. It can also list, add, edit and remove your MCP servers. Every
  change is shown to you first.

### Changed
- **Tips come every three days, not every day.** The tip alarm still goes off
  each morning, but it only sends a tip when the last one was at least three
  days ago. Reminders (an unfinished chat, a routine that is due, a long quiet
  spell) are unchanged.
- **Settings is reorganised.** The list is grouped under headings (Assistant,
  Automation, App, Privacy and permissions, Help and about), with icons,
  one-line rows and your Samosa AI account card at the top. The AI page is
  gone: AI model and Voice and speech sit on the list directly. Several pages
  are renamed (AI Configuration → AI model, Speech → Voice and speech,
  Personal Info → About you, Assistive Ball and Wake Word → Floating ball and
  wake word).
- **Settings pages no longer lose changes on Back.** Switches and pickers save
  as they change; pages with text fields ask Save or Discard before leaving
  with unsaved edits.
- The voice and transcription languages moved from Language to Voice and
  speech, next to the voices they must suit; Language keeps the app's display
  language and the AI reply language.
- Connectors can be opened from Settings ▸ Skills and connectors as well as
  the drawer. Clearing the LLM cache and debug screenshots moved to Chats and
  storage; "Notify me about new versions" moved to About.
- Long pages fold their rarely used parts: Notifications' reminders and server
  messages, the full skill list, the floating ball's Night Light option and
  Privacy's usage stats. The Gotcha Shell page no longer links to Termux, its
  sibling under Settings ▸ Shell.
- The Privacy page's usage-data switch reads off in builds that cannot send.
- The Gotcha notifications switches and time labels are translated.
- The Linux-shell plan row no longer shows the date the offline grace expires.
  The grace still applies; advertising it read as a subscription countdown.
- `BuildConfig.SKIP_TIER_CHECK` replaces the hardcoded `BuildConfig.DEBUG` bypass
  in `ShellEntitlement`. It derives from `SAMOSA_API_URL` and lives in
  `defaultConfig`, so a debug build against a real backend now exercises the
  same tier gate a release does. Previously every account looked like Pro on a
  debug build, which made a tier test meaningless, and a release build pins the
  flag off so a release can never skip the gate.
- **Samosa AI sign-in renews itself.** With a Samosa backend that issues
  short-lived sessions, Gotcha now renews the session in the background, so
  you stay signed in as long as you use Gotcha at least once a week. A
  connection problem during renewal does not sign you out.
- **Clearer Samosa sign-out messages.** If your Samosa session ends because
  you signed out on another device or on the website, Gotcha says so and shows
  the sign-in button again. A deactivated account gets its own message, and
  running out of credits (HTTP 402) says how to add more.
- **Gotcha Shell interface 6.** The AIDL copy now includes `SessionHandle`
  (interface 3, which had never been taken), `installRuntime` with progress,
  `offerRuntime`, and the runtime fields on `ShellInfo`. Interface changes are
  additive, so as before a newer companion is accepted.
- When the shell's runtime is missing, Gotcha fetches the download source and the
  command proceeds so the companion installs it; only a failed fetch reports the
  miss, saying it needs a connection and an account that includes the shell,
  rather than failing with a version or rootfs error.

### Fixed
- **Companion state no longer shares a settings file with the Pro tier.** Both
  wrote to `companion_shell`, so a state write could race the entitlement record
  and lose it, which would look like a Pro account signing itself out. Companion
  state now has its own file.
- **Signing in on the account website no longer gets stuck when your default
  browser is not Chrome.** Gotcha now opens the sign-in page in Chrome when it
  is installed. Some browsers (seen with Aloha) left Google's account chooser
  on a blank page, so the sign-in never came back to Gotcha. Without Chrome,
  your default browser is used as before.

## [1.5.0]
### Added
- **Second Brain: Gotcha remembers you** (#156). Gotcha keeps what it learns
  about you, the people in your life, your plans and preferences in plain
  Markdown files in `Gotcha/memory/` on your phone, which you can read any
  time. Every new chat starts with what it remembers, and Monitor can read it
  but never changes it. Personal Info and the memory stay in sync. A tool row
  that saved something shows "Saved to Second Brain".
- **The Second Brain page.** Open it from the drawer to see your memory as a
  3D brain of linked notes (drag, zoom, rotate, tap a note to focus) or as a
  searchable list with Markdown previews. Without file access, it explains
  what it needs and opens the right Android switch; an empty brain offers two
  prompts to get started.
- **Search your chats.** The drawer's search box finds chats by title and by
  what was said in them, and shows the matching line under each result.
- **Chat assets.** A chat's menu now has Chat assets, listing the files
  Gotcha made for that chat, with Open, Share and Delete.
- **Example scheduled tasks.** Scheduled tasks ships four paused examples:
  Morning briefing, Evening wrap-up, Weekly review and Inbox catch-up. Turn
  one on or edit it to make it yours; deleted examples can be restored.
- **Skip protections for one chat** (#155). For a chat you trust, the chat
  menu can turn off Gotcha's in-app confirmations, after a warning. A banner
  shows while it's on, with one tap to turn protections back on, and every
  skipped confirmation is logged. Android permissions, Gotcha's questions and
  voice calls still ask as before, and it ends when you switch chats.
- **Arabic** (#153, #172). Arabic can be chosen as the reply and voice
  language, and phones set to Arabic show Gotcha's screens in Arabic. When the
  chosen text-to-speech engine has no voice for the language, Gotcha tries
  the other engines on the phone. The layout is not right-to-left yet.
- **A launch animation.** Gotcha opens with a short, silent animation of its
  new logo, and the app icon is sharper.

### Changed
- **A tidier drawer.** The drawer floats over the screen and holds where you
  go: New chat, Recent chats, Scheduled tasks, Second Brain, Connectors and
  Settings. Long-press a chat to delete it. Import and Back up all chats moved
  to Settings ▸ Chats.
- **Samosa replaces the Nocturne skin.** If you used Nocturne, you're moved
  to Samosa. Links and inline code are easier to read in every skin.
- **Wide tables scroll sideways** in chat and in the Second Brain viewer
  instead of being squeezed.
- **"New for you"** on the empty home screen and two daily tips point at
  Second Brain and Scheduled tasks until you've tried them.
- **MCP servers over plain http** (#154). Servers that redirect, or expect
  `/mcp` with or without a trailing slash, now connect. Plain http is
  allowed, with a warning when a token would travel unencrypted outside your
  home network.

### Fixed
- **Turning on the floating ball no longer crashes Gotcha** (#148) when the
  microphone permission hasn't been granted; it asks for it first.
- **Screen Lens reads the app underneath again** (#149), so its smart
  actions appear, and Back returns to that app.
- **Scheduled tasks keep their time after a time-zone or clock change**
  (#150), and a one-off in the repeated daylight-saving hour runs once.
- **Run now while Gotcha is busy** queues the task until the current run
  finishes, with a notification, instead of dropping it.
- **Long chats keep working after they are compacted.** Some AI providers
  rejected the first message after a long chat was summarised.

## [1.4.0]
### Added
- **A notification when a new version is out** (#126). About twice a day,
  Gotcha checks GitHub for a newer release and, once per version, posts a
  notification. Tapping it opens Settings ▸ About, already checking, with the
  download ready. The check skips quiet hours and stays silent when offline.
  It can be turned off under Settings ▸ Notifications ▸ App updates, or muted
  through its own "App updates" channel in Android's settings.
- **Your own MCP servers** (#130). Connectors has a new **MCP servers** card:
  add any Model Context Protocol server that speaks Streamable HTTP, with an
  optional bearer token or extra headers, test the connection, and see the
  tools it offers. While a server is on, the assistant can use its tools in
  Operator, and the ones the server marks read-only in Monitor too. Each
  server has its own switch, and Remove deletes it with its stored token.
  A token or header is only sent over plain http to a server on your local
  network.
  See [docs/mcp-servers.md](docs/mcp-servers.md).
- **Scheduled tasks** (#132). Settings ▸ Scheduled tasks holds prompts Gotcha
  runs by itself at set times: once, every few hours or days, on chosen
  weekdays, or monthly. Each run is an ordinary agent run in a new chat, or
  added to the same chat every time, and can take files with it. Each task
  shows its next run and a history of its runs, failures included, with a
  link to the chat each one went into. A failed run is retried. You can also
  ask for one in a chat ("every weekday at 8, summarise my unread mail"): in
  Operator, Gotcha shows you the whole task and only saves it once you
  approve. A run a schedule started can't set up more tasks. Without
  "Alarms & reminders" allowed, a task asks you to tap a notification
  instead of starting on its own.
- **Russian voice and replies, and roubles** (#122). Russian can now be picked
  as the voice language and the reply language: Android speech is asked for
  `ru-RU` and API speech-to-text for `ru`, and the short phrases Gotcha speaks
  itself are in Russian. Gotcha's own screens stay in English. Personal Info
  offers RUB as the preferred currency, and prices in roubles, such as
  `1 234,56 ₽` or `990 руб.`, are found on screen and converted with the
  right amount. Saved language and currency choices are kept.
- **Age confirmation on first launch.** The legal consent dialog on a new
  install now also asks you to confirm you are at least 18; "I agree" stays
  off until both boxes are ticked. If you already accepted, you aren't asked
  again.

### Changed
- **Choose Android Built-in's speech engines, and see what runs where** (#122).
  With Android Built-in selected, the Speech page lets you pick the
  text-to-speech engine, its voice for the voice language and the speech
  recognizer, each defaulting to the phone's own choice. Voices are marked as
  on the phone, online or not downloaded, and a line under each section says
  whether the voice language is spoken or recognised on the phone, needs the
  internet, needs a download, or isn't supported (for the recognizer, on
  Android 13 and later). On Android 12 and later, a
  new "On-device only" switch keeps voice input off the network: if the phone
  can't recognise the voice language on the device, voice input stops with a
  message instead of going online. On Android 13 and later Gotcha asks for the
  variant of the language the phone has installed, so a phone with only Indian
  English offline is asked for `en-IN`, not `en-US`. When a recognizer can't
  take the language at all, voice input stops at once and says why. When the phone has no voice for the voice
  language, Gotcha no longer reads the reply with an English voice: it stays
  silent and says the voice is missing, without repeating it on every reply.
  Settings → Language warns about all of these too.

### Fixed
- **Permission asks from delegated tasks and app navigation** (#133). When a
  task handed to a sub-agent needed a permission, such as location, the
  sub-agent noted the failure and went on, and no prompt ever appeared. It now
  shows the same prompt the assistant does. If you allow it, the step runs
  again. If you don't, the sub-agent stops and says what it needed, and it
  won't ask twice in one task. App navigation stops at the step that needs a
  permission or a Settings switch and asks once Gotcha is back on screen. It
  no longer mentions the permission in passing at the end.
- **Faster first replies in a new chat with prompt caching** (#121). Each
  chat's folder was named near the top of what Gotcha sends the AI, so a new
  chat, or the second message after a chat got its title, couldn't reuse the
  cached start of the request. The folder now comes after the
  conversation instead. Local servers such as llama-server skip reprocessing
  thousands of tokens, and providers that discount cached input charge less.
- **Readable dialogs in every skin** (#137). The "Clear notification
  history?" dialog and the Skills "Paste JSON" dialog were see-through in
  glass skins, and inbox cards had nearly invisible grey text. Dialogs are now
  solid, and their buttons are easy to read in Orchid and Aura. The
  stop-recording button in Deep Space Dark is easier to see.
- **Switching skins no longer freezes Gotcha** (#141). Tapping a skin in
  Settings ▸ Appearance could stall the screen long enough for Android's
  "Gotcha isn't responding" dialog. Skin changes now apply much faster.
- **The feedback form scrolls in landscape.** Its switches used to overlap
  when the phone was turned sideways.

## [1.3.0]
### Added
- **Gotcha in eight more languages** (#120). Gotcha's own screens, menus,
  dialogs and notifications are now available in Hindi, Spanish, French,
  German, Italian, Portuguese (Brazil), Japanese and Simplified Chinese, as
  well as English. On Android 13 and later you can pick a language for Gotcha
  alone, under Settings → Language or in Android's app language settings; on
  Android 11 and 12, Gotcha follows the phone's language. Names, codes and the
  legal agreements stay in English, and anything not yet translated shows in
  English. The language Gotcha replies in is a separate setting and works as
  before.
- **Several attachments in one message** (#94). The composer's + button now
  adds images and files to a message instead of replacing the last one, up to
  10 per message, each shown in a strip above the composer where it can be
  removed before sending. The sent message shows every image and document.
  Files past the tenth, or documents too long to send together, are left out
  with a message saying why, and the rest are still sent. When the model
  turns the images down, Gotcha says to send fewer or smaller ones instead of
  showing only the server's error.
- **Dictate without the reply being read aloud** (#118). A new Speech setting,
  "Read aloud replies to voice messages", decides whether the reply to a message
  you sent with the microphone is spoken. It is on by default, so nothing
  changes until you turn it off; then voice messages behave like typed ones and
  are only read aloud when "Auto-read replies aloud" is on. The speaker icon
  still reads any reply on demand.
- **Tasks keep running when you leave Gotcha** (#105). While Gotcha works on a
  task, a quiet "Gotcha is working on …" notification now keeps it running, so
  Android no longer closes it to free memory when you switch to another app mid
  task — which could stop the task halfway and lose its task-finished
  notification. Tapping it opens the chat; its Stop button stops the task. It
  goes away as soon as the task ends, replaced by the task-finished notification
  if you are elsewhere. It follows the same naming settings as the others, and has
  its own channel, "Task in progress". It names the chat by its title as soon as
  Gotcha has made one. And if Android closes Gotcha mid-task anyway, the next
  time you open it the chat ends with a note that the task was interrupted, and
  the notification list has an "Interrupted" entry that opens it; send a message
  there to pick up where it left off.
- **A notification when Gotcha is waiting on you** (#108). When Gotcha pauses a
  task to ask you something, or to ask "Allow these actions?", and you are not in
  Gotcha to see it (you went to Termux to do what it asked, say, or the screen
  went off), a notification now says so: "Gotcha has a question", with the chat
  and the start of the question, following the same preview and naming settings
  as the task-finished notification. Tapping it opens the chat with the question
  waiting; answering, skipping, stopping the task or coming back to Gotcha clears
  it. It has its own channel, "Waiting for your answer", so it can be silenced
  apart from the others. A question now also waits ten minutes for an answer
  instead of two, so there is time to go and do what it asked first.
- **Commands in a box you can copy** (#109). A code block in a reply, or in a
  question Gotcha asks, now sits in its own box: monospace, set apart from the
  text around it, labelled with its language, and with a Copy button that copies
  exactly the code and nothing else. A long command scrolls sideways instead of
  breaking in the middle of a word, so a step like adding
  `allow-external-apps=true` to Termux's settings can be copied and pasted
  rather than retyped on a phone keyboard.
- **Gotcha asks before it takes control of another app** (#98). The first time
  a request needs to open an app, open a settings screen, read the screen or
  tap, type and swipe in another app, Gotcha asks once: which app, why (your
  request, quoted), what it may do there, and what saying no means. "Allow for
  this request" covers every later step of that request, so a long task is not
  interrupted again; "Deny" keeps Gotcha out of your apps until the request ends,
  and it answers without them. The next message asks again. Tools that work in
  the background never ask. While Gotcha is in control a small card at the top of
  the screen says so, and when it lets go it says "Gotcha is done. You can use
  your app again." — in the chat when you are in Gotcha, on that card when you
  are not. The existing confirmations for uninstalling, deleting, sending email
  and changing settings still ask every time.
- **Import chats, and back them up** (#83). "Import chats" in the navigation
  drawer reads back a chat exported as Markdown ("Export chat" in a chat's ⋮
  menu), so a shared or saved conversation can be opened and continued. The
  Markdown export holds text only, so an imported one has no images or
  attachments and shows tool calls as the export did. For a complete copy, "Back
  up chat" in the ⋮ menu and "Back up all chats" in the drawer save a
  `.gotcha.json` file that imports back complete, for moving to a new phone or
  restoring. Before saving, Gotcha says what a backup holds and offers to leave
  images out. Before importing, it says what the file holds; when a chat is
  already here in another version, you choose to keep both, replace yours or
  skip it, and an unchanged copy is skipped. A damaged chat in a backup is
  reported by name and the rest still import; a file from a newer Gotcha, one
  that isn't a Gotcha chat, or one over 64 MB is refused with the reason. System
  messages, in a Markdown file or a backup, come in as labelled notes, never as
  system instructions, so a shared file can't use one to steer the assistant. The
  Markdown export now also carries the chat's title.
- **Gotcha's own notifications, and a list of them** (#100). Gotcha now works
  out from your chats, on the phone, when a notification would actually help,
  and nothing about how you use it is uploaded to decide. It reminds you about a
  chat left unfinished (a task that failed or was stopped, or a question you
  didn't answer, a few hours on); suggests a request you make regularly once
  it's due again, opening a new chat with it ready to send; and nudges you after
  a quiet spell (four days by default), offering your last chat back. A new
  "Gotcha notifications" section in Settings → Notifications turns each of these
  and the daily tip on or off, sets the quiet spell, quiet hours (22:00–08:00 by
  default), and how many a day (two by default), and whether notifications may
  name chats. The same occasion is never notified twice, one of a kind a day at
  most, and the lock screen never shows the chat. A bell on the chat screen opens
  the last 30 days of notifications — reminders, tips, finished tasks and
  messages from Samosa AI — each opening where its notification did, and the
  history can be cleared. A chat's new ⋮ menu (which also holds Export and the
  share card) keeps it out of notifications altogether; Doctor chats start that
  way. Task-finished notifications for such chats, or with naming off, say only
  that a task finished.
- **Daily tips** (#101). Once a day, at 10:00 by default, Gotcha sends a
  notification suggesting one thing to try: reading your screen, catching up
  on notifications, texting someone, planning the day. Tapping it opens a new
  chat with the prompt already in the composer, to edit or send as it is. Tips
  for tools you have never used come first, none repeats until ten others have
  been shown, and no tip is sent on a day you have already used Gotcha. Tips for
  device actions start the chat in Operator. On by default; Settings →
  Notifications turns tips off or changes the time, and they have their own
  "Daily tips" channel in Android's settings.
- **The assistant can change Gotcha's settings, with your approval every time**
  (#99). Ask it to turn off the reply chime, switch the skin, stop
  scanning the clipboard or turn a connector off, and it proposes the change
  through a new `update_gotcha_settings` tool. Nothing is written until you
  approve a prompt that lists each setting with its current and new value and
  says whether it touches privacy, notifications, permissions or device
  control, and an approval never carries over to the next change. Only an
  allowlist can be changed — notifications, reply and speech language, read
  aloud, skin, proactive assistance, wake-word listening mode and sensitivity,
  connectors and skills. API keys, sign-in, the model and run limits are out of
  reach, and an unknown key or bad value is refused before you are asked
  anything. Approved changes take effect at once (the skin repaints without a
  restart), and both approvals and refusals go into the action log. Operator
  mode only.
- **Chat personas.** The starter chips said what to ask; nothing said who to ask.
  A persona row now sits under the agent selector on an empty chat — **Doctor,
  Chef, Fitness Coach, Tutor, Travel Planner, Handyman** — and picking one starts
  the chat in that role, with the role's own instructions carried in the system
  prompt for every turn of it. The role is chosen before the first message and
  fixed from there: it is saved with the chat, so reopening one weeks later is
  still answered in role (the top bar names it), and a new chat never inherits
  the last one's. Each persona starts read-only in Monitor and the selector stays
  live, so taking one into Operator is still your call, and a role never loosens
  what the agent is allowed to do — the mode restrictions remain the last word.
  Where a role shadows a regulated profession its prompt says so: the Doctor
  never presents itself as your doctor, and routes emergencies to real care.
  Picking a persona also swaps the "Try" chips under it for the role's own
  (#117) — the Doctor offers "Check a symptom" and "Is this urgent?", the Chef
  "Cook from my fridge" — in place of the device-control ones, which come back
  when the persona is cleared. Every role's starters are things to ask it, so
  they all work in Monitor.
- **Search the settings.** Fifteen settings pages hold well over a hundred
  controls between them, and finding one meant scrolling the list and guessing
  which page owned it — "wake word" is under Assistive Ball, "API key" under AI
  › AI Configuration. A search field now sits pinned above the settings list:
  type what the control is called and the list narrows to the pages that hold
  it, matching titles, summaries and the everyday words for the fields inside
  ("read aloud", "dark mode", "otp", "accessibility"). Pages that live inside a
  hub — Speech, AI Configuration, Legal — show up too, named with the hub they
  sit in and opened in one tap, which the list itself can't do. Clearing the
  field brings the whole list back. When the words name one control — "max
  tool rounds", "otp", "wake word" — the result says so ("AI › AI
  Configuration › Max tool rounds") and the page opens scrolled to it, briefly
  highlighted, with a folded "Advanced settings" section opened if that is where
  it sits (#92). Searching a page by its own name opens it at the top as before.
- **Voice and language pickers name the language.** The Speech page listed raw
  codes — `hi`, `en-us`, `af_heart` — with nothing saying which language each
  one is. Transcription language entries now read like `hi — Hindi`, the field
  shows the name of the code you typed, and TTS voices read like
  `af_heart — English (United States), female` (the language and gender are
  taken from the server, or read off Kokoro-style voice ids when it sends
  none). The Samosa AI TTS and STT sections also link to the Samosa AI docs on
  choosing a voice and language.
- **Two sample chats on a fresh install.** The chat list opened on nothing at
  all, so the one thing a first-time user couldn't find out was what Gotcha is
  for. A new install now starts with two short transcripts that show it: a
  device action with a follow-up in **Operator** (turn Wi-Fi on, then the
  Bluetooth screen the agent opens because Android won't let it flip that switch
  itself) and a question about the screen in **Monitor**. They are ordinary
  chats — open them, carry them on, or delete them — and both the drawer row and
  a line above the transcript say they're samples, so a demonstration is never
  mistaken for something you said. Seeding happens once per install and only
  into an empty list: upgrading keeps the chats you have, and deleting the
  samples is final.
- **The assistant can now answer questions about Gotcha itself.** There was a
  tool for the company behind the app (`about_samosa_ai`) but none for the app,
  so "what can you do?" and "which setting do I change to read replies aloud?"
  were answered from the model's memory or by driving the Settings screens to
  rediscover a path — both of which produce confident directions to places that
  don't exist. A new `about_gotcha` tool reads a bundled handbook covering the
  capability areas, Monitor vs Operator, the exact path to every settings page,
  which permission each group of tools waits on and where it's granted, and the
  safety model. It's read-only, so **Monitor** has it too. The handbook is
  checked against the `SettingsPage` and `Capability` enums by a test, so
  renaming a settings page fails the build rather than quietly leaving the agent
  with a stale path.
- **Starter prompts on the home screen.** A new chat used to be a greeting and an
  empty composer, which says nothing about what Gotcha can be asked for. Three
  suggestion chips now sit under the agent selector — drawn per session from a
  set covering the things people least expect: driving the device, reading the
  screen, going through the filesystem (`Find the largest files in my Downloads
  folder and tell me what's safe to delete`, `Read the most recent PDF in my
  Downloads and summarise it`) and handling messages. Tapping one **fills the
  composer and stops there**: nothing is sent until you've read it, edited the
  parts left blank, and pressed send yourself. Nor does a chip change the agent
  mode on your behalf — the two device actions need Operator, the rest answer in
  Monitor, and which mode you're in stays the selector's business.

### Changed
- **Every language setting on one page** (#74, #113, #114). "Preferred
  Language" in Personal Info used to set three things at once: the language
  Gotcha replies in, the voice that reads replies aloud, and the language it
  transcribes, and its place next to your name made it look like the app's
  own language. A new Settings → Language page now holds them apart: the app
  language, the voice language (the same as the reply language unless you
  choose another, so nothing changes until you do) and the reply language,
  with the Test voice button. The transcription language override has moved
  from Settings → AI → Speech to the same page, under the voice language it
  overrides; the Speech page now shows it read-only, with a link to change
  it. Both pages warn, and say what will happen, when the voice language and
  the chosen speech models disagree: a text-to-speech model with no voice in
  that language (Hindi replies read by an English voice), a hand-picked voice
  in another language, a speech-to-text model that doesn't list the language,
  or an override that forces transcription into a different one. Gotcha also
  picks a voice in the voice language more often when the voice is left on
  default: it now reads the language from Kokoro voice names like `hf_alpha`.
- **Gotcha tells you that you can leave while it works** (#96). While a task
  runs, a line in the chat now says that Gotcha is working in the background
  and you can use another app meanwhile. It is not part of the conversation,
  so it is never sent to the model or exported. Viewed from another chat, the
  "Agent working in …" banner says the same and taps through to the running
  chat.
- **A task's notification shows how it went** (#115). The status bar icon now
  tells a task's state without pulling down the shade: a running icon while it
  works, then a tick, an error mark or a stop mark for done, failed and
  stopped. When a task ends while you are elsewhere, its "Gotcha is working on
  …" notification turns into the task-finished one, instead of one
  disappearing and another arriving. The lock screen still shows only a
  generic line.
- **A calmer notifications bell** (#110). The bell's badge is now in Gotcha's
  own colour instead of alarm red, the bell matches the other top-bar icons and
  fills in while something is unread, and one unread notification shows as a dot
  (a number from two up). In an open chat the bell has moved into the ⋮ menu as
  "Notifications", with a dot on ⋮ while something is unread, so the chat's title
  has room again.
- **Permissions are asked for when they're needed, not at startup.** A fresh
  install used to open with thirteen system permission dialogs in a row —
  contacts, SMS, call log, camera, microphone, location — before you had asked
  Gotcha for anything, which reads less like setup than like a shakedown.
  Nothing is requested at launch now. The first time a tool actually reaches for
  one, Gotcha says in a sentence what it is about to do with it — *Gotcha needs
  your contacts to turn a name into a number, so asking it to call Priya reaches
  the right Priya* — and only then does Android's own dialog appear; grant it and the
  action you asked for carries straight on, rather than failing and having to be
  repeated. "Not now" is a real answer, and the next request starts fresh. First
  run works with nothing granted at all: every capability is still listed under
  Settings › Permissions, each row now saying whether it is granted, ready to
  switch on ahead of time. Turning one back off is no longer a toast naming a
  four-level path you can't follow before it vanishes — the switch opens the
  system screen that owns the permission. And on Android 13+, notification
  permission is asked for when you switch server messages on, which is the only
  moment it means anything.
- **Settings → AI.** The model and the voice used to sit as two unrelated rows on
  the settings list, as if choosing what Gotcha thinks with had nothing to do with
  choosing what it speaks with. Both now live under a single `AI` row:
  `AI Configuration` for the provider and models, `Speech (TTS / STT)` for voices
  and transcription. The pages themselves are unchanged, and so is everything
  already saved on them.
- **Advanced settings are collapsed by default.** The knobs almost nobody needs —
  sub-agent and navigator model overrides, the agent-loop limits, the API timeout,
  the cache-clearing buttons, the podcast host voices — are now behind an
  `Advanced settings` disclosure on the page they belong to, instead of standing
  between a new install and the Save button. Nothing moved pages, and expanding
  the section is never required to save.
- **Settings → About.** The hub that collects the company page, the legal
  agreements and the app updater is now titled `About` rather than `About Us`:
  it holds more than company information, so the old title undersold it.
  `About Samosa AI` and `Legal` still sit underneath it, unchanged.
- **Settings → Assistive Ball and Wake Word.** The `Hey Gotcha` wake word has
  always lived on the assistive-ball page — its listener runs inside the ball's
  service and cannot outlive it — but the row said only `Assistive Ball`, so
  there was nothing to tell you where the wake word was or why it switched
  itself off. The row now names both, and the page states the dependency whether
  the ball is on or off instead of only once it is already too late.

### Fixed
- **A clear message when Accessibility is off** (#76). A request that needed
  to read the screen or tap in another app, with Gotcha's accessibility
  service off, used to fail with an unrelated error. Gotcha now says the
  service is needed and opens Settings → Accessibility. When the service is
  switched on but Android has stopped it, which can happen after an update,
  it says to switch Gotcha off and on again there, rather than telling you to
  turn on something that is already on.
- **Opening a chat marks its notifications read** (#116). Notifications in the
  bell's list used to stay unread until you tapped them or opened the list.
  Opening the chat they belong to, or coming back to it, now marks them read
  and updates the bell's count; they stay in the list.
- **"Open Android language settings" opens the language list** (#112). On some
  phones the button flashed a blank screen and came back to Gotcha. It now
  opens Android's language settings.
- **Fixes from testing this release on a phone and an emulator.** The mic
  button now asks for the microphone the first time you tap it, and starts
  listening once you allow it; it used to say the permission was missing and
  never ask (#79). A task that hit an error along the way, such as a web page
  that refused to load, and then finished anyway is reported as Done instead of
  Failed (#97). A new chat that Android closes before the first reply now keeps
  your message and gets the "interrupted" note, instead of disappearing (#105).
  Importing a backup whose screen and conversation don't match (a file edited
  by hand) now shows the chat rebuilt from the conversation, so nothing the
  assistant reads is hidden from you; the import preview says when this happens
  (#83). And a setting opened from search stays on screen when the page above
  it finishes loading, such as the Samosa account card on AI Configuration (#92).
  A chat started with an image and no text is called "Image chat" instead of
  having a blank name, and gets a proper title from the first message you write
  in it (#95).
- **Gotcha can change the screen timeout itself.** Asked to keep the screen on
  longer, it used to try a shell command, then open a settings page and describe
  it as if it could see it — on some phones, the wrong page. It now sets the timeout
  directly (15 seconds to 30 minutes) with the same "Modify system settings"
  access it uses for brightness, asks for that access the first time, and says
  what the timeout was before. When it opens a settings page, it now names the
  screen your phone actually opened and says what to look for, instead of
  claiming a control is in front of you.
- **A task keeps running when you swipe Gotcha away** (#111). Swiping Gotcha out
  of your recent apps while it worked on a task, or pressing Back on its home
  screen mid-task on Android 11, used to stop the task as if you had pressed
  Stop. The task now goes on for as long as Android keeps Gotcha running, with
  its "Gotcha is working on …" notification and its Stop button, and ends with
  the usual task-finished notification. Opening Gotcha again mid-task, from its
  icon or a notification, shows the running chat. A question or an "Allow these
  actions?" it asks meanwhile still gets its "Gotcha has a question"
  notification, and tapping it brings the question back; a request for an
  Android permission, which needs Gotcha on screen, is answered "not allowed"
  so the task can go on without it.
- **A model that never answers no longer leaves the chat on "Thinking…"** (#104).
  The API timeout used to default to 0, which meant never give up, so a model
  server that accepted a request and then sent nothing kept the chat on
  "Thinking…" until you pressed Stop. It now defaults to 3 minutes of silence:
  after that the task ends with "The model didn't respond in time" and the
  task-finished notification reports it as failed. A long reply that is still
  arriving is never cut off. If you were on the old default of 0, the update
  moves you to 3 minutes once; a timeout you set yourself is kept, and you can
  still set 0 in Settings → AI → AI Configuration for no timeout.
- **Gotcha remembers what you asked about an earlier photo** (#102). To save
  space, Gotcha drops older images from what it sends the model. It used to
  drop the whole message with them, so a question you sent with a photo, or the
  text of a file you attached next to it, disappeared too. Now only the images
  go, replaced by a short note, and your words and the file's text stay. Your
  own images also no longer compete with the screenshots Gotcha takes while it
  works: your 4 most recent image messages keep their images however many
  screenshots come after them.
- **Readable release notes in the update check** (#70). When Settings → About
  found a new version, its notes were shown as raw Markdown, with `###`, `**`
  and backticks spelled out and lines broken mid-sentence. They are now
  formatted like a chat reply, the Download button sits above them, and long
  notes open as a list of their headlines with "Show all release notes" for
  the rest.
- **The context meter keeps up with the chat** (#71). The row of bars under a
  chat's title, showing how much of the model's context the chat has used, only
  moved when you left the chat and came back; during a reply it stayed where it
  was. It now moves after every step of a reply, and after the chat is
  compacted. The bar being filled now fills gradually rather than in whole
  twelfths, so a short exchange still shows up.
- **Termux commands work when Termux is closed.** Running a command in Termux
  failed with "app is in background" whenever Termux wasn't already running
  (after swiping it away, say), even with Gotcha open on screen, and the
  assistant then wrongly told you Gotcha was in the background. Gotcha now
  starts Termux's command service in a way Android allows while Gotcha is open,
  so the command runs and Termux starts on its own.
- **Questions from Gotcha fit the screen** (#107). When Gotcha stopped to ask
  something, the whole question was used as the dialog's title: a question with
  a few steps filled the dialog in headline-sized type, couldn't be scrolled,
  and pushed its answer button over the answer field. The dialog is now titled
  "Gotcha has a question", and the question sits below as formatted text, with
  lists, bold and commands in copyable boxes, scrolling when it is long. The
  answer buttons and field are spaced out beneath it, and Skip is always there.
- **Screenshots without the Night Light tint** (#78). On some phones a
  screenshot taken from the Assistive Ball, or a Screen Lens capture, kept the
  yellow Night Light tint, so the saved image and what the assistant saw both
  had the wrong colours. A new switch on Settings › Assistive Ball and Wake
  Word, "Night Light off for screenshots", turns Night Light off for a moment,
  waits a few seconds for the colours to settle, captures, and turns it back on.
  The screen shows its normal colours meanwhile, so the switch starts off. It
  needs a one-time grant from a computer, `adb shell pm grant com.gotcha
  android.permission.WRITE_SECURE_SETTINGS` (the page copies the command), or
  root; without either, screenshots work as before. If Gotcha is closed in the
  middle of a capture, Night Light comes back on the next time it starts.
  Captures Gotcha takes on its own, such as scanning the screen for QR codes,
  never touch Night Light.

### Thanks
- **[Techynoob](https://youtube.com/@techynoo1818)** for testing this release.

## [1.2.0]
### Added
- **Podcast generation.** Gotcha can now turn text into listenable audio. Ask
  for a topic, an article or your notes as a podcast and the assistant writes
  the script and speaks it through your configured text-to-speech API — as a
  single narrator (`synthesize_podcast`) or as two hosts in conversation with
  distinct voices (`synthesize_podcast_dialogue`; pick the host voices in
  Settings → Speech). The assistant paces the conversation as it writes it,
  choosing the silence after each turn — a quick interjection runs straight
  into the reply, a revelation gets a beat first — so an episode breathes
  the way the script intended instead of ticking along on a fixed gap.
  Long scripts are synthesized in segments and joined on the device, episodes
  land under `Gotcha/Podcasts` as `.m4a` (or `.mp3` when Termux's ffmpeg is
  available), and `share_podcast` opens the system share sheet to send one
  anywhere. A voice memo can become an episode too: `transcribe_file` turns a
  saved recording into text — reading the file without ever modifying or
  deleting it — for the assistant to script and re-voice. Speech synthesis and
  transcription use your configured TTS/STT endpoints; the audio assembly never
  leaves the phone. Android's built-in TTS cannot write files, so these tools
  need Samosa AI or an External API selected under Settings → Speech.
- **Audio format conversion.** A new `media_convert` tool converts audio between
  MP3, M4A, AAC, OGG, Opus, WAV and FLAC using Termux's ffmpeg — still entirely
  on the device, with nothing uploaded anywhere. This is the only way to get an
  MP3 out of Gotcha: Android ships no MP3 encoder at all, so `media_edit` cannot
  write one however it is asked. The tool appears only when Termux is installed,
  and if its ffmpeg package is missing the error says exactly what to run.
- **Audio & video editing.** A new `media_edit` tool edits media entirely
  on-device: trim a window out of a clip, pull a video's audio into its own
  file, mute a video, shrink one to a smaller resolution, speed it up or slow it
  down, and join several files end to end, plus an `info` read for duration,
  resolution and tracks. Video and audio files work the same way, so trimming a
  voice memo and trimming a 4K video are the same request. Trimming, extracting
  and muting copy the streams rather than re-encoding, so they finish in seconds
  and lose no quality at all; compressing, re-timing and joining do re-encode,
  and Gotcha now says which of the two happened so you know whether a file was
  degraded. Every operation writes a new file and leaves the original alone.
  Adding music, overlaying text and editing what is inside a frame are not
  possible, and DRM-protected media cannot be opened at all — a bundled
  `media_editing` skill teaches the assistant to say so rather than attempt a
  workaround.
- **PDF editing.** A new `pdf_edit` tool reshapes PDFs entirely on-device: merge
  several files into one, split into single pages, extract or delete a page
  range, and rotate pages, plus an `info` read for the page count. Encrypted
  files open with a password you supply — but because the edited copy cannot keep
  that protection, Gotcha now refuses the edit until it has told you the copy
  will open without a password and you have agreed. Every operation writes a new
  file and leaves the original alone unless you ask for it to be replaced. Editing the
  text or images printed on a page is not possible — PDF stores glyphs at fixed
  coordinates, so there is nothing to reflow — and a bundled `pdf_editing` skill
  teaches the assistant to say so rather than fake it.

## [1.1.1]
### Fixed
- The influencer program card now appears in release builds. 1.1.0 was assembled
  without its form configuration, so the card was hidden and there was no way to
  apply from inside the app.

### Changed
- The download on GitHub Releases is now named `Gotcha.apk` instead of
  `app-release.apk`. Existing installs are unaffected — "Check for Updates"
  follows the link in the update manifest, whatever the file is called — and
  the older releases keep their original filename.

## [1.1.0]
### Added
- **Referral program.** You can now share your referral code from a dedicated
  in-app dialog (with one-tap copy), and accounts that joined through a code
  show a referral badge. Referral codes are accepted on their own, without
  requiring the referrer's full account details.
- **Account tiers and tags.** Sign-in now carries your tier and tags through to
  the app, so tier-gated features can be surfaced correctly rather than failing
  with an opaque error.
- **Influencer program card**, with in-app handling of the program link.
- **Local HTML serve.** When you ask Gotcha to build an app, game or page
  without naming a runtime, it now defaults to a self-contained HTML file in the
  chat's folder and serves it on a local port, handing you back a
  `http://127.0.0.1:PORT` link instead of detouring through a heavier setup. It
  asks a single clarifying question when the request is genuinely ambiguous.
- **Five bundled skills targeting Termux** (`termux_operations`,
  `termux_repositories`, `termux_filesystem`, `termux_background`,
  `termux_proot`) so the model can speak authoritatively about Termux's limits
  instead of rediscovering them one failure at a time. See
  `docs/termux-setup.md` for the user-facing summary.
- Expanded `run_termux_command` tool description with realistic limits (no
  interactive prompts, 32KB output cap, 600s timeout, 4-command concurrency,
  Android 12+ background rule) and pointers to the bundled skills.
- `TermuxMessages.timedOut` and `startFailed` now point at the relevant skill via
  `search_skills` so the model recovers with the right pattern on mirror failures
  and backgrounded-start refusals.

### Changed
- Tier-restricted responses now show a generic, readable message instead of a
  raw permission error, and the referral dialog has a skinned backdrop.
- Termux commands are noticeably faster and more reliable on long jobs:
  adaptive timeouts, non-interactive mirror switching, APT tuning, quieter
  output handling, and a wake-lock so background work is not killed mid-run.
- When Termux is available, longer-running local servers now run there rather
  than through the lighter in-app fallback, avoiding redundant probing.

### Fixed
- Fixed a layout crash caused by the intrinsic-size rail calculation; long text
  is now truncated rather than breaking the screen. (#55)
- Interrupting an agent mid-run no longer breaks the rest of the chat. Cancelled
  tool calls left the conversation in a state the provider rejected, which made
  every later message in that chat fail with an HTTP 400.
- The chat's working folder is now stable for the whole run, so the agent no
  longer loses track of paths when a chat is renamed after its title is
  generated.
- The agent is now told how to stop a stuck Termux command: a `run_termux_command`
  cannot kill a previously running one, so the instructions guide it to open the
  notifications shade and tap Exit on the Termux notification (asking the user to
  do so when it cannot reach it), instead of failing or starting more commands.

## [1.0.2]
### Fixed
- Release builds now ship with the correct Samosa AI service configuration. The
  published 1.0.1 APK was assembled without it and silently fell back to inert
  placeholder endpoints, leaving AI chat, Google sign-in and in-app feedback
  unable to reach the backend. Users on 1.0.1 should update.

### Changed
- Release builds are now verified before publication: the APK must be signed
  with the official Gotcha release key, must not be debuggable, must include
  native libraries for all supported device architectures, and must contain no
  placeholder configuration. The published download is re-checked against the
  update manifest so a corrupted upload can no longer reach devices.

### Note for existing users
- If "Check for Updates" downloads this release but installation fails with
  "App not installed", the copy on your device was signed with a different key
  and Android will not replace it. Uninstall Gotcha, install this release
  manually once, and future in-app updates will apply normally.

## [1.0.1]
### Changed
- Simplified the setup-recommendation copy on the AI Configuration and Speech
  settings screens; the Speech screen now recommends the Android built-in
  engine for mixed-language text (e.g. Hinglish) and Samosa AI for
  single-language speech.

### Fixed
- Corrected the About screen's GitHub link and contact email (and the matching
  legal/company docs) to point at the real repository and address.
