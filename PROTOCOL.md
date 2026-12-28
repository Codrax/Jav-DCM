# Jav link protocol v1 (device ⇄ proxy)

Between a **DCM** (device control module) and the **CAP** (client access proxy). Clients never speak
this; they use the CAP's HTTPS API (Jav-CAP/PROTOCOL.md).

## Transport
- TLS 1.2+/1.3 over TCP. Each side has a **self-signed EC P-256 certificate**, made on first start
  (desktop: `dcm-tls.p12` next to `dcm.conf`; Android: app files; CAP: `cap-tls.p12`).
- Either side may dial:
  - **device → proxy**, port **7721**: the device has `proxy_host` set;
  - **proxy → device**, port **7730**: the proxy's `cap.conf` gives the device a `host=`.
- Each side dials only while it has no link. If both links come up at once, both ends keep the
  device-dialed one (`Link.replaces`).
- Frames: one JSON object per line (UTF-8, `\n`).

## Authentication (pairing key, channel-bound)
Certificates are not trusted by themselves. Both sides prove they know the device's **key** (32
random bytes, base64url, made by the device on first start), and the proof is bound to this TLS
connection:

```
→ {"t":"hello","v":1,"role":"device","uuid":…,"name":…,"platform":…,"caps":[…],"nonce":N_d}
← {"t":"hello","v":1,"role":"proxy","uuid":<proxy id>,"nonce":N_p}
both: {"t":"auth","mac": HMAC-SHA256(key, "jav-link/1|<own role>|N_d|N_p|<server cert SHA-256 fingerprint>")}
both: {"t":"ready"}
```
- The proxy looks the key up by the device's uuid in `cap.conf`. Unknown uuid →
  `{"t":"error"}` and the connection closes. The CAP lists recent unknown devices, for pairing.
- The fingerprint is the TLS **server** certificate as each side saw it. A man in the middle
  presents its own certificate, so the MACs don't match and both sides refuse. Test:
  `LinkTest.relayInTheMiddleIsDetected`.
- The key never crosses the wire. Each nonce is used once.

## After `ready`
| frame | direction | meaning |
|---|---|---|
| `{"t":"req","id":n,"action":"cap.verb","args":{…}}` | proxy → device | run an action |
| `{"t":"res","id":n,"ok":true,"data":{…}}` / `{"t":"res","id":n,"ok":false,"error":"…"}` | device → proxy | its result |
| `{"t":"event","action":"capabilities","data":{"active":[…]}}` | device → proxy | the capability set changed (toggled, permission granted, Shizuku started) |
| `{"t":"event","action":"notification","data":{"source":"email","title":"…","text":"…","key":"…","at":ms}}` | device → proxy | something new for the owner, into the proxy's notification bucket (`DcmEngine.notify`; queued while the link is down) |
| `{"t":"ping"}` / `{"t":"pong"}` | both | every 20 s; no traffic for 65 s = dead link |

## Capabilities
A device announces its **capabilities**: groups of actions the owner has enabled (desktop: the
`[levels]` section of `dcm.conf`, `off` / `ask` / `on` per capability or per action; Android and Javy: a Disable / Ask /
Enable select in the app) that are usable right now. `ask` actions wait for the owner's OK in a popup on the device
(60 s, else refused); a device with no screen refuses them. Disabled actions are left out of `actions`; the
`capabilities` action also returns `level` and `actionLevels` per capability.
- The list is sent in `hello.caps`, again in a `capabilities` event whenever it changes, and in full
  through the built-in `capabilities` action. That action returns every capability with `enabled`,
  `available`, the `reason` if unavailable, and its actions. `unavailableActions` lists the actions this device can't do
  (action → why, e.g. the clock app takes new alarms but can't delete them): they aren't in `actions` and are refused.
- Actions are named `<capability>.<verb>`. A disabled or unavailable capability refuses with an error
  that says why.
- Platforms add their own capabilities (Android has the `android-*` ones).

| capability | actions | desktop (Linux / Windows) | Android |
|---|---|---|---|
| `info` | `get` | OS, host, user, CPU, memory, battery | model, Android, battery, storage, LAN addresses, Shizuku state |
| `notify` | `show {title?, text}` | notify-send / balloon | notification |
| `browser` | `open {url}` | default browser | Shizuku `am start`, else directly with "display over other apps", else a tap-to-open notification |
| `launch` | `app {name}` everywhere: an installed app by its name, matched against .desktop entries (Linux, `gio launch`), app names (Android), a plain program name (Windows `Start-Process`); never a shell. Android `close {name}` (Shizuku: am force-stop). Also `app {command}` (desktop, shell) / `open {path}` (desktop), `list {query?}` / `app {package}` (Android) | | |
| `clipboard` | `get`, `set {text}` | wl-copy/wl-paste or AWT | Android get: a moment's invisible screen reads it (Shizuku or "display over other apps" to open it; screen on) |
| `media` | `key {key: play\|pause\|play_pause\|next\|previous\|stop}`, `volume {level?, change?, mute?}`, `info` → `{players:[{app,state,title,artist,album,positionMs,durationMs}], playing}`, `like`, `shuffle {on: true\|false\|toggle}`, `repeat {mode: off\|one\|all\|toggle}` | playerctl (MPRIS: shuffle / loop; no like), wpctl / media keys + Windows.Media.Control (untested) | AudioManager; `info` / `like` / `shuffle` / `repeat` need notification access (MediaListener): the player's own custom actions, else rating / the compat shuffle / repeat commands |
| `torch` | `set {on}` | – | flashlight |
| `location` | `get {}` → `{lat, lon, accuracy_m, age_s}` | – | Android: ACCESS_FINE / COARSE_LOCATION; a fresh fix (10 s), else the last known one; never stored |
| `process` | `run {command, cwd?, stdin?, timeoutMs?}`, desktop also `list`, `kill {pid, force?}`, `end {name}` (every process of that program: SIGTERM, then forced after 3 s; never the DCM or its parents) | as the user | shell user with Shizuku, else app sandbox (`as` in the result) |
| `terminal` | `run {command, cwd?, timeoutMs?}` → `{exit, output, errors?}` (last 4000 / 1500 chars). **Off by default**; the brain may use it (unlike `process.run`). Refuses wiping commands (rm -rf of / or home, mkfs, dd to a disk, fork bombs) | shell as the user, in home | Shizuku's shell, else the app sandbox |
| `usage` | `get` → cpuPercent, busiest (top 3 programs), memory used/total/percent, gpu, gpuPercent, gpu memory, temperatures, download / upload rate; measured over 1 s | /proc + /sys (amdgpu) or nvidia-smi; Windows: performance counters (untested) | CPU from each core's idle time (no /proc/stat for apps), Adreno kgsl, TrafficStats; busiest apps need Shizuku (top) |
| `filesystem` | `search {query, path?, limit?}` (words of the name or `*.pdf`; default home; hidden folders and caches skipped; newest first; 8 s / 300 000 entries at most), `list`, `stat`, `read {path, maxBytes?}`, `write {path, text\|base64, append?}`, `create {path, text}` (a new text file, inside home, never overwrites), `append {path, text}` (adds a line to an existing text file inside home), `download {url, to}`, `mkdir`, `move {from, to}` (inside home only, never overwrites; `to` may be a folder), `delete {path | paths: [..], recursive?}` | home = `~` | needs All files access (Shizuku can grant it) |
| `screenshot` | `take {maxWidth?}` → PNG base64; `save` → saves to ~/Pictures/Screenshots, returns `path` (PC) | spectacle/grim/gnome-screenshot (Wayland), AWT (X11/Windows) | Shizuku `screencap` (`save` too) |
| `input` | `text {text, delayMs?}`, `key {key: "ctrl+s"}` (Android also `tap {x,y}`, `swipe`) | Linux: temporary /dev/uinput keyboard (bundled python3 helper, US key positions), else ydotool/wtype/xdotool; Windows: SendKeys. Types into the focused window | Shizuku |
| `window` | `close {match}` (every window of the app, like clicking X; KDE + Windows), and: `list`, `focus {match\|id}`, `desktop {match\|id ("this" = the active window), to: number\|name\|next\|previous (or desktop), follow?}`, `minimize {…, on?}`, `maximize {…, on?}`, `geometry {…, x?, y?, width?, height?}` | KDE Plasma: KWin scripts over D-Bus (result read back from the journal). Windows: Win32 through a bundled PowerShell script; `desktop` is refused (no public API to move other apps' windows); `list` marks `otherDesktop` | – |
| `desktops` | `list` → `{current, desktops: [{number, name}]}`, `switch {to}` (1-based number, a name, `next` / `previous`, wraps around) | KDE Plasma: KWin script (`workspace.currentDesktop`). Windows: not yet (no public API) | – |
| `lock` | `screen` | loginctl / LockWorkStation | Shizuku |
| `sleep` | `now` | `systemctl suspend` / SetSuspendState, 1.5 s after the reply — on by default | – (lock is the phone's) |
| `poweroff`, `reboot` | `now` | systemctl / shutdown — **off by default** | Shizuku — **off by default** |
| `services` **(admin)** | `list`, `status {name}`, `control {name, op: start\|stop\|restart\|enable\|disable}` | systemctl / sc — **off by default** | – |
| `packages` **(admin)** | `install {package\|packages[]}`, `remove {…}`, `upgrade` | pacman / apt-get / dnf / zypper / winget — **off by default** | – |
| `android-install` | `apk {base64\|path}`, `uninstall {package}` | – | Shizuku `pm` — **off by default** |
| `calendar` | `viewcalendars {}`, `viewevents {from?, to?, search?, calendar?, limit?}` (default today + 7 days), `viewevent {event, calendar?}` (one event, notes in full), `createevent {title, start, end?, location?, notes?, reminders?, calendar?}`, `editevent {event, calendar?, title?, start?, end?, location?, notes?, move_to?, reminders?, add_reminders?, remove_reminders?}`, `deleteevent {event, calendar?}` (Ask by default) | – | READ_CALENDAR + WRITE_CALENDAR — **off by default**; dates local `YYYY-MM-DD` (all day) / `YYYY-MM-DDTHH:MM`; reminders "10m, 1h, 1d" before (`reminders` replaces all, "none" removes all; `remove_reminders` "all" too); new events: the calendar named, else the one picked in Javy, else the primary one |
| `alarm` | `viewalarms {}` (the next alarm, the ones Jav set, `later`: ones kept for a later day; each with `rings` + `in`), `createalarm {time, date?, repeat?, label?, vibrate?}` (date = once on that day, repeat = weekdays; never both; neither = once, the next time that hour comes), `editalarm {time? or label?, newTime?, newDate?, newLabel?, repeat?}` (dismiss + set), `deletealarm {time? \| label? \| all?}` (Ask by default) | – | the clock app's AlarmClock intents (SET_ALARM silent, DISMISS_ALARM by time / label / all), so Samsung Clock, Google Clock or a stock clock; each action only where the clock app answers it (`unavailableActions`). Android lets apps read only the next alarm; `time` "07:30" / "7am", `days` "mon, wed" / "weekdays" / "weekends" |
| `timer` | `settimer {length, label?}` (length: "10 minutes", "1h30m", "90s"; up to 24 h), `viewtimers {}` (left, endsAt; the phone: only the ones Jav set), `stoptimer {label? \| all?}` (none = the next / ringing one) | – | phone: the clock app (SET_TIMER; only a ringing timer can be stopped by other apps, a running one opens SHOW_TIMERS); PC: Jav's own, a critical notification + the freedesktop alarm sound |
| `stopwatch` | `start {}` (from zero), `lap {}`, `stop {}` (keeps the time), `resume {}`, `reset {}`, `status {}` → running, time "1:05.3", inWords, laps | – | Jav's own (clock apps have no stopwatch API); the phone shows a notification with a running clock |
| `download` | `start {url, to?}` (background: waits up to 5 s in case it finishes, then answers with its progress `{id, name, path, state, done, size, percent, speed, left}` and keeps going), `download {url, to?}` (waits for the whole file; hidden from Jav, like `filesystem.download`), `status {id?}` (`downloads: [{id, name, path, state downloading/done/failed/cancelled, done, size, percent, speed, left, error}]`), `cancel {id?}` (the latest running one) | – | to ~/Downloads unless `to` (inside home, never over a file; unfinished parts in the cache: ~/.cache/jav/downloads, the phone app cache); web pages refused ("not a file"); progress notification on the device ("Background task": Android channel, Linux freedesktop notifications via notify-send) |
| `voice` | `record {folder?}` (`{recording, name, path, folder}`), `stop` (`{saved, seconds, length}`), `discard` (the note being recorded, else the last saved one), `status` (`{recording, name, path, seconds, for, last_note, transcriptions}`), `transcribe {path?, to?}` (background; empty path = the last note; `{id, file, transcript, name, state, percent}`), `transcribestatus {id?}`, `transcribecancel {id?}` | – | Javy only (not the standalone DCM): voice notes from voice activation's mic, ~/Documents/Voice Notes (PC) / Recordings/Voice Notes (phone) unless `folder`, one at a time; transcripts "[mm:ss] text" in a .txt with the audio's name beside it unless `to` |
| `android` (Tasks.org) | `createtask {title, notes?, due?, reminder?, priority?, list?}` (a due date also adds a "when due" reminder), `viewtasks {search?, done?, list?, limit?}`, `viewlists {}` (names, open tasks, where new ones go), `deletetask {task, list?}` (for good; Ask by default), `edittask {task, list?, title?, notes?, due?, reminder?, priority?, move_to?, done?}` (a due date set adds the "when due" reminder, which follows the date; `reminder` = an extra time), `completetask {task, done?}` (done true by default; false = open again) | – | Tasks.org's READ_TASKS + WRITE_TASKS — **off by default**; due = local `YYYY-MM-DD` (all day) or `YYYY-MM-DDTHH:MM`, priority high / medium / low / none, `task` = title (part) or id |
| `contacts` | `viewlists {}` (accounts + "Phone", counts, where new ones go), `viewcontacts {search?, list?, limit?}` (name, number, email or company), `createcontact {name, phone?, email?, organization?, notes?, birthday?, list?}` (Ask by default), `editcontact {contact, list?, name?, phone?, email?, add_phone?, remove_phone?, add_email?, remove_email?, organization?, notes?, birthday?}` (Ask by default; `phone` / `email` replace all, "none" clears), `deletecontact {contact, list?}` (**off by default**) | – | READ_CONTACTS + WRITE_CONTACTS — **off by default**; several values "a, b"; new contacts: the list named, else the one picked in Javy, else the biggest |
| `android-call` | `dial {number}`, `end` | – | CALL_PHONE — **off by default** |
| `android-message` | `send {to, text}`, `list {from?, search?, minutes?, limit?, box?}` (newest first: `{from "Name (number)", text, at, ago, code?, unread?}`; `code` = a one-time code found in it) | – | SMS — **off by default** |

### Elevation (no "root" capability)
There is no root capability. Rights come from how the DCM was started:
- **Started elevated** (desktop: `sudo` / root, or "Run as administrator" on Windows; Android: Shizuku running
  as root): every action runs with those rights, and the **admin** capabilities (`services`, `packages`)
  become available.
- **Not elevated:** admin capabilities report `needs the DCM to run elevated` and refuse.

The `capabilities` action returns `elevated: true|false` and marks admin capabilities with `admin: true`.
`info.get` includes `elevated` too. Under `sudo`, the DCM keeps using the files in
the folder it runs from (same uuid, key and TLS identity) and gives them back to the invoking user.
Root has no access to the user's desktop session, so notifications and the clipboard may not work while
elevated.

Every action the proxy runs is logged on the device. Desktop: `dcm-actions.log`, with arguments only,
never results. Android: the ongoing notification names the last action, and the debug UI lists them.

## Transports
The link (hello → auth → ready, then newline-free JSON frames) runs over either:
- **WebSocket on the proxy's HTTPS port** (default): the device dials `wss://<proxy>:7720/device`; one text message per
  frame. The proxy's certificate fingerprint (captured by the device) goes into the auth MAC as on TLS.
- **Raw TLS**, one frame per line: the proxy dialing a device's listen port (7730), or a device dialing the proxy's
  old separate device port 7721 (`proxy_port=7721`; the proxy listens there only while `device_port` is set).
