# Transfer: PC and Android file transfer (v1.0)

Phone and PC on the same Wi-Fi, one connection, one file system.

```
android/   Kotlin + Jetpack Compose app (Gradle 8.9, minSdk 24, compileSdk 35)
pc/        Tauri 2 app for Windows (Rust backend, plain HTML UI)
.github/   One workflow per app; a v* tag publishes both to a GitHub Release
```

## Using it

**Pair once.** The PC window shows a QR code (Phones button). Scan it in the Android app. The PC asks you to **Allow** the phone; after that the phone reconnects by itself, even if the PC's address changes (the PC announces itself with mDNS).

**Simple mode (phone).** One big **Send to PC** button, or Share from Gallery/Files and choose Transfer. Files land in `Downloads/Transfer` on the PC and the PC shows a notification.

**Pro mode (phone).** Tabs *This phone*, *My PC* and *Transfers*. Breadcrumb bar, list or grid, thumbnails for photos and videos, search, new folder, rename, delete. Long-press to select, **Copy**, switch tab, **Paste**. Folders are copied whole.

**PC window.** Two panes: this PC and the phone. Click, Ctrl/Shift-click to select; drag between panes, or Ctrl+C then Ctrl+V; right-click menu; F2 rename; Delete; search box per pane; phone photos show thumbnails.

**Transfers.** Both screens show progress, speed and time left, with Pause, Resume, Cancel and Retry. A transfer interrupted by Wi-Fi dropping resumes from where it stopped. While files are moving, a foreground service with a Wi-Fi lock and wake lock keeps them going with the screen off.

## How it works

* The phone opens `wss://host:port/` (pinned self-signed certificate from the QR code) and says hello with its device id and a key.
* First time: the key is the QR pairing key. The PC shows an approval prompt, then issues a personal token that replaces the key. After that the phone authenticates with the token. **Remove** in the PC's Phones dialog revokes a device at once (connection dropped, token dead).
* Requests go both ways as `{"t":"req","id":N,"op":...}` / `{"t":"res","id":N,"ok":...}`. Operations on either side: `list`, `stat`, `mkdir`, `rename`, `delete`, `search`. On the PC side also `begin_upload`, `abort_upload`. On the phone side also `thumb`, `fetch` (download these PC paths into this phone folder), `send` (upload these phone paths to this PC folder), `t_pause`, `t_resume`, `t_cancel`, `t_retry`, `t_clear`.
* The phone is always the HTTPS client for file bytes (the phone never runs a server):
  * `PUT /upload/<id>` with `X-Offset` and `Content-Length`: appends to a `.part` file on the PC; names may include folders.
  * `GET /download?path=...` with `Range: bytes=N-`: the phone resumes from its own `.part` file.
  * Both need `Authorization: Bearer <device token>`.
* The phone sends its queue to the PC as `evt` messages so the PC window shows it.

For installing and using the apps, see [docs/INSTALL.md](docs/INSTALL.md).

## Build

Android (JDK 17):

```
cd android
gradle wrapper --gradle-version 8.9   # creates gradlew and the wrapper jar once
./gradlew assembleRelease
```

PC (Rust stable, Node for the CLI):

```
cd pc/src-tauri
npx @tauri-apps/cli@2 dev      # or: build
```

## Releasing

```
scripts/set-version.sh 1.0.0      # sets PC and Android versions together
git commit -am "Release 1.0.0"
git tag v1.0.0 && git push --tags
```

Pushing the tag runs `release.yml`: it checks the tag against the versions in the code (`scripts/check-version.sh`), builds the APK and the Windows installers in parallel, and publishes one GitHub Release with both, a `SHA256SUMS.txt`, and generated release notes. Ordinary pushes and pull requests run `android.yml` and `windows.yml` only. The APK has an 8 MB size budget that fails the build if exceeded. Dependabot proposes monthly updates for Actions, Gradle and Cargo.

Release signing for the APK comes from the secrets `ANDROID_KEYSTORE_B64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`. Without them the release APK is signed with the debug key. The Windows installer is unsigned, so SmartScreen will warn until a code-signing certificate is added.

## Known limits

* Phone browsing uses All files access (Android 11+) or the storage permissions (Android 7-10). The Storage Access Framework route is not built.
* Android 12+ may refuse to start the foreground service when the app is in the background (for example when the PC starts a transfer while the phone is locked). The transfer still runs, but the phone may pause it; opening the app lets it continue. Allow background activity when the app asks.
* Android 15 stops data-sync services after about 6 hours in total; very long jobs resume when reopened.
* Empty folders are not copied. A transfer queue is kept in memory only, so it is lost if the app process is killed (partial files stay and a re-sent file resumes).
* PC thumbnails are not shown on the phone (the phone shows icons for PC files). Phone thumbnails are shown on the PC.
* Only one phone is connected at a time. Any approved phone can browse the whole PC; there is no per-folder restriction.
* The PC window shows files received from the phone in a notification only when the app is allowed to send Windows notifications.
