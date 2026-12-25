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
- Realtime debug UI in debug builds: Dashboard / Settings / Logs.

![debug UI](docs/debug-ui.png)

## Run
```bash
./gradlew :app-desktop:run                 # headless; prints the pairing block on first start
./gradlew :app-desktop:runDebug            # with the debug window
./gradlew :app-desktop:createDistributable # standalone app with its own JRE: app-desktop/build/compose/binaries/main/app/jav-dcm/bin/jav-dcm
./gradlew :app-android:installDebug        # Android (debug UI); assembleRelease for the plain app
```
Desktop files live in `~/.config/jav-dcm/` (Windows: `%APPDATA%\jav-dcm\`): `dcm.conf`, `dcm-tls.p12`,
`dcm-actions.log`. Flags: `--proxy host[:port]`, `--listen <port>`, `--name`, `--pairing`, `--dir`.
Windows executables (`.exe`/`.msi`) have to be built on Windows: jpackage can't cross-build.
