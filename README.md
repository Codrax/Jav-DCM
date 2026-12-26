# Jav-DCM: device control module

Part of **Jav**, a local-first voice assistant. The DCM runs on each of the owner's devices and lets the
Jav proxy (**CAP**, repo `Jav-CAP`) act on them: PCs (Linux, Windows), phones and tablets (Android, with
optional **Shizuku** for shell-level actions), servers.

- Encrypted link to the proxy: TLS with self-signed certificates plus a pairing key that both sides
  prove they hold (channel-bound HMAC). Either side can dial. See [PROTOCOL.md](PROTOCOL.md).
- **No setup needed on the device.** On first start it makes up its uuid and key and shows the block to
  paste into the proxy's `cap.conf`. Add `host=` there and the proxy connects to the device.
- **Capabilities** the owner turns on or off, announced to the proxy: `filesystem`, `process`, `browser`,
  `launch`, `poweroff`, `reboot`, … plus `android-install`, `android-contacts`, `android-call`,
  `android-message` on phones. Risky ones are off by default.
- **Run it elevated** (`sudo`, or as administrator) and the admin capabilities (`services`, `packages`) unlock.
- On Android, one UI in both builds: Dashboard / Settings / Logs. On the desktop the release is a CLI.

![debug UI](docs/debug-ui.png)

## Run
```bash
./gradlew :app-desktop:run                 # headless; prints the pairing block on first start
./gradlew :app-desktop:runDebug            # with the debug window
./gradlew :app-desktop:cliZip              # the desktop release: app-desktop/build/dist/jav-dcm-<version>.zip
./gradlew :app-android:installDebug        # Android; assembleRelease for the signed release
```
The desktop release is `jav-dcm-<v>-linux-x64.tar.gz` (`./gradlew :app-desktop:createDistributable`, tar the `jav-dcm`
folder): `bin/jav-dcm` with its own Java runtime, no window. `--update` installs the latest release over that folder,
`--version` prints it. `cliZip` makes the same program as plain jars (`bin/jav-dcm`, `bin/jav-dcm.bat`) for a machine
with Java 21+; Windows has to be built on Windows (jpackage can't cross-build) and is untested.
```bash
jav-dcm --name "Office PC" --proxy https://proxy.example --listen 7730   # saved in dcm.conf, used on every start
```
Desktop files live in the folder it runs from (`--dir` to change; like the proxy and the knowledge server): `dcm.conf`, `dcm-tls.p12`,
`dcm-actions.log`. Flags: `--name`, `--proxy <url>` (the port goes in the URL; `""` = only wait for the proxy),
`--listen <port>` (0 = off), `--pairing`, `--dir`. `dcm.conf` keeps `proxy=<url>`; the old `proxy_host` + `proxy_port` still load.
Windows executables (`.exe`/`.msi`) have to be built on Windows: jpackage can't cross-build.
