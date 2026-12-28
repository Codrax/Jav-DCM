# Jav-DCM

Part of **Jav** ("YOU-DEVICE"). Device control module: runs on each device and executes actions for the
**CAP** (client access proxy, `../Jav-CAP`). Architecture: `../CLAUDE.md`. Wire format and the capability
table: **PROTOCOL.md** (keep it in sync with the code).

## Layout
```
link/        KMP (jvm + android). Link protocol: Frame, TlsIdentity (BouncyCastle self-signed EC cert, PKCS12),
             Auth (keys, nonces, channel-bound HMAC), Link (handshake, req/res, ping, duplicate rule). Used by Jav-CAP too.
  src/jvmShared  plain folder compiled into both jvmMain and androidMain (javax.net.ssl is the same on both)
core/        KMP. Capability model, DcmConfig + dcm.conf (INI), DcmEngine (listen + dial, one link, runs actions,
             action log), FilesystemCapability (shared). Same jvmShared pattern.
debug-ui/    Compose: DcmDebugScreen + DebugTabs (public: Jav-CAP uses it)
app-desktop/ JVM host for Linux + Windows: DesktopCapabilities.kt, Main.kt (headless / --debug-ui / --render-png)
             Release (owner: a CLI, natively) = createDistributable tarred as jav-dcm-<v>-linux-x64.tar.gz (own runtime,
             -Djav.release=true: no --debug-ui / --render-png; `dcmVersion` in app-desktop/build.gradle.kts), `gh release
             create v<v>`; --update / --version (jav.link.SelfUpdate, like the proxy). cliZip = the same as plain jars.
             Settings: --name, --proxy <url>, --listen, saved in dcm.conf.
app-android/ FGS DcmService + DcmHolder (dcm.conf in the app's private files, owner), AndroidCapabilities.kt, ShizukuShell, Grants/SpecialAccess,
             MainActivity (Compose, the debug UI: owner, the release has the debug version's UI too), NotificationLook.
             Release signing: local.properties `dcm.signing=<keystore.properties>` (key in the owner's Signing Keys
             folder, com.codrutsoft.jav.dcm), else the debug key.
```
Jav-CAP consumes this repo through `includeBuild("../Jav-DCM")`: the coordinates are `jav.dcm:<module>`
(`subprojects { group = "jav.dcm" }` in the root build file). Changing `link` changes both.

## Commands
```bash
./gradlew :link:jvmTest                     # handshake, wrong key, unknown device, MITM relay, both dial directions
./gradlew :app-desktop:runDebug
java -cp "$(./gradlew -q :app-desktop:printClasspath | tail -1)" jav.dcm.desktop.MainKt --dir /tmp/d2 --listen 0 --proxy https://127.0.0.1:7720
./gradlew :app-android:installDebug
```
`--render-png out.png` renders the debug UI offscreen.

## Decisions
- **The device config is optional.** uuid and key are generated on first start. The proxy's `cap.conf`
  is the only place a device has to be registered. The proxy URL (`proxy=https://host[:port]`, owner: one URL, no
  separate port; `DcmConfig.withProxyUrl` / `proxyUrl`, old proxy_host + proxy_port still load) is only for devices that dial out
  (behind NAT, roaming phones).
- **Levels** (owner): Disable / Ask / Enable per capability and per action (`DcmConfig.levels`, dcm.conf `[levels]`,
  on Android the same dcm.conf; the old `[capabilities]` true/false still read). An action is never above its capability.
  Defaults (`Levels.DEFAULTS`, owner): Ask for filesystem.delete / write, process.kill / end, services, packages,
  poweroff, reboot; Disable for terminal, process.run, android-install. Disabled actions aren't announced. Ask =
  `DcmEngine.confirm` (the host shows a popup: Javy on the PC and phone; 60 s without an answer = no). The standalone DCM
  (owner: "for that make it enable/disable") has no popup: switches only, and every Ask default is off there (owner:
  delete / write / kill … stay off until switched on; dcm.conf shows them as `#filesystem.delete=off`, never "ask");
  an "ask" written into dcm.conf by hand is refused there, saying why.
  `filesystem.delete` takes `paths` (several, one popup: "Delete these 3 files and folders?").
  The Ask defaults apply only with a popup (`level(c, ask)`): without one, an unset capability falls back to its own
  default (poweroff / reboot used to count as on in the CLI). dcm.conf writes unset capabilities as comments
  (`#poweroff=off`), so one host's default is never pinned for another.
- `sleep.now` (owner: not only shutdown/reboot): PC only, on by default, `systemctl suspend` / SetSuspendState 1.5 s after
  the reply (so it still reaches the proxy).
  Desktop CLI files (owner: "in the same dir, like the CAP app and the others"): dcm.conf, dcm-tls.p12, dcm-actions.log
  in the folder it runs from (`--dir` to change), no ~/.config folder; nothing is moved from older places (owner: no
  other users yet). Javy on the PC
  has its own device control in `~/.config/javy/dcm/`, apart from the CLI.
- Capabilities: an owner switch (config/app) AND available (tools present, permission, Shizuku). Only
  those are announced. poweroff/reboot/services/packages/android-* default to off.
- **No root capability** (owner's call). Elevation comes from how the DCM runs: sudo/root/Windows admin
  (Android: Shizuku as root) → `DcmEngine.elevated` → `requiresElevation` capabilities (services, packages)
  become available. Under sudo the user's config dir is reused and chowned back.
- Add a capability: subclass `Capability` (desktop) or `AndroidCapability` (permissions, needsShizuku), name
  actions `cap.verb`, use `act { }` for the suspend lambdas, and add it to PROTOCOL.md.
- Android:
  - background activity starts are blocked. browser/launch use Shizuku `am start`, else the overlay
    permission, else a tap-to-open notification.
  - Shizuku 13 made `newProcess` private. `ShizukuShell` calls it by reflection, which is fine for short
    commands. If it ever breaks, move to a UserService + AIDL.
  - **Android 17 needs `ACCESS_LOCAL_NETWORK`** (runtime) for any LAN traffic. Without it, connections
    from the LAN time out silently while localhost works. The activities ask for it first.
  - `clipboard.get` (owner: "android has an api to read it"): only the focused app may read the clipboard, so
    `ClipReader` (an invisible, exported activity) opens through `openActivity`, reads it with ClipboardManager once
    it has focus and closes. Android 17 has no `cmd clipboard`: the old Shizuku shell read always came back empty.
    Text only; screen has to be on (5 s timeout).
  - Notification: the ongoing one names the last action in both builds (the device-control rule: the
    owner can always see it).
- `media.info` (what's playing): Linux `playerctl -a metadata`; Windows WinRT GlobalSystemMediaTransportControls
  from PowerShell 5.1 (untested on Windows); Android MediaSessionManager, which only works for an enabled
  notification listener: `MediaListener` exists just for that, and the owner grants notification access once.
- Shizuku's remote Process throws IllegalArgumentException from exitValue() while running, which breaks
  `Process.waitFor(timeout)`: ShizukuShell polls exitValue itself.
- `launch.app {name}` is what the brain uses: name lookup only, no shell (the old `{command}` runs a shell line).
  Errors say what's there ("no app called … (similar: …)") so Jav can tell the owner.
- `android-call.dial {to}` / `android-message.send {to}` take a contact's name or a number: names are looked
  up in the contacts (mobile preferred); several matches → an error listing them. A name used to be dialled as
  if it were a number ("Alex"), and reported ok.
- Closing apps: `launch.close {name}` on Android (Shizuku `am force-stop`), `window.close {match}` on the PC.
- App ID `com.codrutsoft.jav.dcm`, same for debug and release (labels "Jav DCM (debug)" / "Jav DCM"; other signatures,
  so a release can't update a debug install).
- Ports: device listens on **7730**; dials the CAP's HTTPS port **7720** (WebSocket `/device`, `WebSocketDial`),
  or its old raw-TLS device port 7721 when `proxy_port=7721`. Link runs over a `FrameChannel` (socket or WebSocket).

- Desktop input on Wayland: no portal or tool needed if the user can write /dev/uinput (systemd uaccess ACL
  on desktop sessions). `uinput_keyboard.py` (resource, stdlib only) makes a keyboard, types, removes it.
  It types into whatever has focus: `window.focus` first.
- `window` (KDE): KWin `loadScript`/`run` via qdbus6. The script `print()`s a marker + JSON, and the DCM
  reads it back with `journalctl --user -g <marker>`.
- `window` on Windows: `windows_window.ps1` (resource; Add-Type Win32, written for Windows PowerShell 5.1 /
  C# 5). **Untested on real Windows** (owner's call: written without a Windows test). Moving windows
  between virtual desktops is left out: only undocumented, build-specific COM interfaces can do it.

## Next
- Test services/packages under a real `sudo` (only tested with a uid-0 user namespace) and on Windows as admin. Windows media volume without SendKeys, a desktop tray icon as the visible indicator.
- Shizuku: verify screenshot/input/install on the S23 (needs the owner to allow the app in Shizuku).
- Per-device keys rotate? E2E client↔device (planned in ../CLAUDE.md) would sit on top of this link.
- `android-host/` (Android library): the engine holder and platform pieces, used by app-android and by the Javy app (`../Jav-Javy`). Group id `jav.dcm`.

- **Owner's additions (2026-12-26):** `usage.get` (CPU, RAM, GPU, network, temperatures, busiest programs; Usage.kt on both),
  `filesystem.search` (shared), `process.end {name}` (PC; the phone has `launch.close`), `terminal.run` (off by default,
  visible to the brain, unlike the hidden `process.run`), `window.desktop` takes `to` = number, name, next or previous.

- **Tasks.org** (owner: a permission like Shizuku's, actions `android.createtask` / `viewtasks` / `edittask`): capability id
  `android` (off by default), Tasks.org's own runtime permissions READ_TASKS + WRITE_TASKS, its content provider
  `content://org.tasks.api/v0/tasks` (TasksOrg.kt; dates epoch ms there, local `YYYY-MM-DD` / `YYYY-MM-DDTHH:MM` here;
  search is a regex, so the owner's words are escaped). Unavailable when Tasks.org isn't installed or has no API. Empty
  arguments mean "not given" (the brain's grammar sends every key), "none" clears notes / due.
- Tasks.org lists and reminders (owner): new tasks go to the list named, else the one picked in Javy's Settings (next to
  the Tasks switch, `TasksOrg.defaultList`, prefs "dcm_tasks"), else the list with most open tasks. View / edit / complete
  look in every list unless one is named (`list`); edittask `move_to` moves. Due date and reminder are separate (owner): a
  due date also adds a "when due" reminder (relative_due, offset 0: it follows the date); `reminder` = a timed one
  (date_time), replacing the earlier timed ones; "none" clears either.
- `android.deletetask` / `android.viewlists` (owner): delete by name, Ask by default (owner: a popup first); priority words
  (normal = medium, maximum = high …) are mapped.
- **Calendar** (owner: "as feature complete as the tasks one"): capability `calendar` (off by default, READ/WRITE_CALENDAR),
  Calendar.kt (`PhoneCalendar`, CalendarContract: every synced calendar). viewcalendars / viewevents / viewevent / createevent / editevent /
  deleteevent (owner's names, 2026-12-27); events by title (the next one from now, else the latest; a year each way). Reminders are a list per event (minutes before:
  "10m, 1h, 1d"): `reminders` replaces all ("none" = none), `add_reminders`, `remove_reminders` (or "all"). New events: the
  calendar named, else the one picked in Javy (prefs "dcm_calendar"), else the primary one. Delete = the whole event
  (every occurrence of a repeating one), Ask by default.
- **Downloads** (owner: "download the latest CachyOS ISO", in the background with a progress bar and a notification):
  capability `download` (DownloadsCapability, shared): `start {url, to?}` starts it in the background, waits up to 5 s in
  case it finishes, then answers with its progress and keeps going (owner: Jav waited on the old filesystem.download for a
  2.6 GB ISO); `download {url, to?}` waits for the whole file (hidden from Jav, like filesystem.download); `status {id?}`,
  `cancel {id?}`. ~/Downloads by default (an empty `to` too: it once landed in ~ itself), inside home, never over a file,
  web pages refused. Unfinished parts live outside the owner's folders (owner): ~/.cache/jav/downloads on the PC (same
  disk, not /tmp's RAM), the app's cache on the phone (copied over at the end).
  Progress notification, category "Background task" (owner): Android channel `dcm_background`; Linux freedesktop
  notifications via notify-send (KDE, GNOME, …; replaced in place, KDE draws the `value` hint as a bar, the text has the
  percentage for GNOME). Windows: no notification yet. The brain watches it (Jav-Brain: background jobs).
  KDE (owner: "the KDE progress bar and one notification"): Plasma's job tracker instead (KdeJobs.kt, org.kde.JobViewServer
  over dbus-java, the entry Dolphin's transfers get); no notify-send then. Plasma drops an entry when the D-Bus connection
  that made it closes: one connection stays open (one-off gdbus calls lost it at once).
- **Contacts** (owner: "contacts should have the stuff like calendar"): capability `contacts` (Contacts.kt, `PhoneContacts`;
  replaces the old `android-contacts.search`): viewlists (accounts + "Phone"), viewcontacts (search by name, number,
  email, company), createcontact (Ask), editcontact (Ask), deletecontact (off by default). New contacts: the list named,
  else the one picked in Javy (prefs "dcm_contacts"), else the biggest. `android-call.dial` / SMS still look names up.

- **Screenless devices ask through the brain** (the CalDAV / email / Matrix servers): `DcmEngine.askThroughClient` makes
  "ask" levels usable without a `confirm` hook: such an action without `_confirmed: true` fails with "CONFIRM: <what>";
  the brain asks on the owner's screen and sends it again with `_confirmed`.
- **Notifications** (owner: the proxy's notification bucket): `DcmEngine.notify(source, title, text, key)` sends a
  `notification` event on the link (queued, newest 200, while it's down). `NotifySettings` reads a module's `[notifications]`
  section (enabled, every); `DcmConfigFile.save(extra = …)` keeps such a section when the conf is rewritten.
- **Debug UI levels** (owner: "replace the switch with a select dropdown like for the main Javy app"): each capability has a
  Disable / Ask / Enable dropdown, and its actions (tap "N actions") one each. Ask is offered where it works
  (`DcmEngine.canAsk`: a popup, or `askThroughClient`). Server modules (email, Matrix, CalDAV, knowledge, workflows) all run
  with `askThroughClient` and write the normal defaults, Ask included (owner: "the server side things can indeed have ASK,
  but the ask prompts will be done on the client device").

- **Forgiving search** (owner, 2026-12-27: "and and & are the same thing, spaces don't matter, uppercase does not matter,
  symbols can usually be ignored"; "same for contact names"; "all searches in general, even files"): `SearchText` (core
  jvmShared): `words` (lowercase, no accents or symbols, "&" / "and" dropped, "RnD" = "R&D"), `key` (run together),
  `matches(text, query)` (every word somewhere in the key: order and spaces don't matter), `same`, `contains`. Used by
  filesystem.search (+ the old plural rule), phone calendar / contacts / Tasks.org, app names (launch.app on both, the
  phone's app list), PC window matching (the KWin script's `jk()` mirrors it; `A.mk` = the match's key), and the server
  modules (CalDAV, Matrix, workflow names; email turns the words into one IMAP key each). The brain has the same rule
  (`searchKey`, commonMain + an actual for the accents). Windows' window script doesn't have it yet.
- **Contact details + relations** (owner, 2026-12-27): viewcontacts returns everything (labelled phones / emails, nickname, job
  title, birthday + other dates, addresses, relations, websites, chat, notes). `Relations` (core jvmShared) maps relation
  words ("my mom", "boss", "wife") to kinds; "my mom" = the phone's "Me" profile relations that fit, else a contact named or
  nicknamed so (CardDAV: the card named by `me =` in caldav-accounts.conf). Used by viewcontacts, edit/delete, dial and SMS.
- `DcmHolder.extraCapabilities` (android-host): the host app's own capabilities, set before the engine is made (Javy: `voice`).
- **SMS read** (owner: "I received a 2fa code, give it to me"): `android-message.list {from?, search?, minutes?, limit?}` gives the
  contact's name with the number, "N min ago" and `code` (`OneTimeCode`, core jvmShared: the number after a code word, else a lone
  5–8 digit one in a message about codes; years, amounts, phone numbers left alone; OneTimeCodeTest). SMS only: RCS chats aren't in
  Android's SMS provider.
- Android `location` capability (owner, 2026-12-27, for places nearby): `location.get` → lat, lon, accuracy_m, age_s (a fresh fix in
  10 s, else the last known). email.delete / message.delete are OFF in Levels.DEFAULTS (owner: "no by default").
- **Alarms** (owner, 2026-12-28: "like Bixby, Google Assistant … on Samsung clock, google clock or that stock clock app"; view,
  edit, delete (ask), create, "each enabled / grayed out if supported"): capability `alarm` (Alarms.kt, `PhoneAlarms`, on by
  default). Android's AlarmClock intents are the only way open to other apps: Samsung Clock's alarm provider is
  signature|privileged (Shizuku's shell is refused too), its command provider needs Samsung's permission, and AppFunctions
  (`EXECUTE_APP_FUNCTIONS`) is internal|privileged. So createalarm = SET_ALARM with SKIP_UI, deletealarm = DISMISS_ALARM by
  time / label / all (Ask), editalarm = both, viewalarms = `AlarmManager.nextAlarmClock` + what Jav set (prefs "dcm_alarms";
  may be stale). Started through `openActivity`. Per-action availability: `Capability.actionUnavailable(verb)` →
  `CapabilityInfo.unavailableActions` (not announced, refused, greyed out in Javy).
  Each alarm's ring time and "in 2 hours 20 minutes" (owner) come from `AlarmTimes` (core jvmShared: nextRing with repeat days,
  inWords, whenText; AlarmTimesTest) in viewalarms, createalarm and editalarm.
  Dates and repeats (owner: "unless I ask them to repeat every Mon/Tue/Thu, they should not … if I don't specify the date, make it
  the next time that hour happens … I can also specify the date … for repeating alarms specifying the date does not make sense"):
  `date` (once; `AlarmTimes.parseDate`: today, tomorrow, monday = the next one after today, 3 january, 2027-01-03, 3.1, the 5th, in
  3 days) and `repeat` (was `days`, still read; the model put "today" / "Monday" in days and got a weekly alarm); both = refused; a
  day put in repeat counts as the date. The AlarmClock intents have no date: a date more than a day away is kept (prefs "later")
  and put in the clock app the day before by `AlarmLater` (receiver; AlarmManager.setWindow 23 h → 3 h before, no exact-alarm
  permission; rescheduled on boot / update / every start). Past = refused.
- **Timers and the stopwatch** (owner, 2026-12-28: "start timer/stopwatch too"): capability `timer` — phone: the clock app
  (`PhoneTimers` in Alarms.kt: SET_TIMER + SKIP_UI; Samsung Clock has no stopwatch or timer-cancel API for other apps, only
  DISMISS_TIMER for a ringing one, so stoptimer on a running timer opens SHOW_TIMERS and says so; viewtimers = what Jav set,
  prefs "dcm_alarms" "timers"); PC: `OwnTimersCapability` (core ClockTools.kt) with `DesktopTimerRing` (notify-send critical
  + alarm-clock-elapsed ×3). `StopwatchCapability` (core, Jav's own, one per device) on both; the phone's notification shows a
  running chronometer (`PhoneStopwatchNote`). Lengths ("10 minutes", "1h30m", bare number = minutes) in `Lengths`. ClockToolsTest.
- **Like / shuffle / repeat** (owner, 2026-12-28: "if available, like on android, the media playing notification may offer these"):
  `media.like` / `media.shuffle {on}` / `media.repeat {mode}`. Android (`MediaInfo` in MediaListener.kt): the playing session's own
  custom actions matched by name (Spotify's Like / Shuffle / Repeat, YouTube Music's thumbs), else a heart / thumbs rating or
  MediaSessionCompat's SET_SHUFFLE_MODE / SET_REPEAT_MODE commands. PC: playerctl shuffle / loop (MPRIS has no like, so no
  `like` there); without playerctl they're unavailable actions.
