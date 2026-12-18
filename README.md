# PocketLedger Android App

Native Android shell for the PocketLedger offline-first expense tracker.

## How it works

- The entire app UI is the single-file web app bundled at
  `app/src/main/assets/index.html`. It is served inside a WebView from the
  secure virtual origin `https://appassets.androidplatform.net/assets/index.html`.
- **User data storage (the core requirement):** on first launch the WebView
  creates its localStorage database as real files inside the app-private data
  directory on the device (`/data/data/com.pocketledger.app/app_webkit/Default/
  Local Storage/`). Each user's data is private, offline, and survives app
  updates. Nothing leaves the device unless the user turns on Google Sheets sync.
- **Export files:** a small JavascriptInterface (`window.AndroidBridge` injected
  in `MainActivity.kt`) saves CSV exports, JSON backups and PDF bills to
  `Download/PocketLedger/` (Android 10+) or the app's `Documents/PocketLedger`
  folder (Android 7-9). WhatsApp share links open in the WhatsApp app.
- **Restore backup:** the in-app file picker is bridged to the Android system
  picker (`onShowFileChooser`).

## Build it

### Option A — Android Studio (recommended)
1. Install Android Studio (bundles JDK 17 + Android SDK).
2. `File > Open` → select this folder. Let Gradle sync finish.
3. Run `Build > Build App Bundle(s) / APK(s) > Build APK(s)` for a testable
   debug APK, or `Generate Signed Bundle / APK` for release.

### Option B — GitHub Actions (no local install)
Push this repo to GitHub, open the **Actions** tab, run **Build Android App**.
Artifacts: `pocketledger-debug-apk` (install directly on phones) and
`pocketledger-release-aab` (unsigned Play bundle).

### Option C — Command line
Requires JDK 17+ and the Android SDK (`ANDROID_HOME` set):
```
gradlew.bat assembleDebug      # → app\build\outputs\apk\debug\app-debug.apk
```

## Google Drive backup (optional)

The app can back all data up to each user's **own Google Drive** (private
`appDataFolder` — the file never shows in normal Drive listings). It is fully
disabled until you paste OAuth client IDs into
`app/src/main/assets/google-oauth.json`:

```json
{
  "webClientId": "xxxx.apps.googleusercontent.com",
  "androidClientId": "com.googleusercontent.apps.YYY.apps.googleusercontent.com"
}
```

One-time Google Cloud Console setup (free):

1. <https://console.cloud.google.com/project> → create a project.
2. **APIs & Services → OAuth consent screen**: External, fill the app name,
   add the scope `https://www.googleapis/auth/drive.appdata`, publish.
3. **Credentials → Create credentials → OAuth client ID**:
   - **Web application** → copy the client ID into `webClientId`. Add your
     hosted PWA origin (e.g. `https://you.github.io`) under *Authorized
     JavaScript origins*. Used when the app runs in a normal browser.
   - **Android** → package name `com.pocketledger.app` + your **SHA-1**:
     - debug SHA-1: `gradlew.bat signingReport` (local `debug` keystore);
     - release SHA-1: from Play Console → *Setup → App signing* (the
       Play App Signing certificate) **before** first release.
     Copy the generated `com.googleusercontent.apps.YYY...` ID into
     `androidClientId`. Used inside the APK (OAuth is not allowed in a
     plain WebView, so sign-in opens in the user's browser and returns via
     a custom scheme — Gradle reads this file at build time and injects the
     scheme into `AndroidManifest.xml`; rebuild after editing the file).
4. Rebuild the APK. The "Google Drive Backup" card appears inside the
   Backup & Cloud Sync sheet automatically when the config is valid.

Notes:

- Tokens (including the refresh token) are stored only in the app's private
  storage on the device. Nothing is sent to any server you run — backups go
  directly from the device to the user's Drive.
- Play Console *Data safety* declaration: "Backup and sync" / data stored in
  the user's own Google Drive, encrypted in transit, not accessible to you.
- Auto-backup: debounced 90 s after any change, at most once per 30 min,
  plus a flush when the app goes to background; all of it only while the
  user is signed in and the toggle is on.

## Ship updates (GitHub Releases)

Release APKs are signed with a private keystore so users can update **over**
an installed version without losing data. One-time setup:

1. Generate a signing keystore once (or reuse `~/.android/debug.keystore`):

   ```powershell
   keytool -genkeypair -keystore ~\keystore\pocketledger-release.jks -alias pocketledger `
     -keyalg RSA -keysize 2048 -validity 10000 -storepass <PASSWORD> -keypass <PASSWORD> `
     -dname "CN=PocketLedger, O=PocketLedger, C=IN"
   ```

   **Back it up somewhere safe.** Losing it means no user can ever update —
   they would have to uninstall (losing their data) and reinstall.

2. In GitHub → repo → **Settings → Secrets and variables → Actions**, add:
   - `RELEASE_KEYSTORE_BASE64` — base64 of the .jks file
     (`[Convert]::ToBase64String([IO.File]::ReadAllBytes("$HOME\keystore\pocketledger-release.jks"))`)
   - `RELEASE_KEYSTORE_PASSWORD` — the store/key password

3. Publish a version:

   ```powershell
   # bump versionCode + versionName in app/build.gradle.kts
   # and APP_VERSION in app/src/main/assets/index.html
   git commit -am "release v1.0.1"
   git tag v1.0.1
   git push origin main --follow-tags
   ```

   The **Publish GitHub Release** workflow builds a signed
   `PocketLedger-<version>.apk` and attaches it to a new Release.
   Share `https://github.com/<you>/<repo>/releases/latest` — that link always
   points at the newest build. Installed APKs check `releases/latest` once a
   day and offer to open it when a newer tag exists.

## Publish to Google Play

1. Change `applicationId` in `app/build.gradle.kts` if you own a domain
   (e.g. `com.<yourdomain>.pocketledger`) — do this BEFORE first release,
   it can never change afterwards.
2. `Build > Generate Signed Bundle / APK` → create an upload keystore →
   build the `.aab`.
3. In Play Console, enroll in **Play App Signing**; upload the AAB signed
   with your upload key. Play re-signs and hosts the real app key.
4. Bump `versionCode` (and `versionName`) with every release.

## Updating the app UI

Replace `app/src/main/assets/index.html` with a new build of the web app.
Keep the four integration points intact (search for `NativeBridge` /
`saveOutputFile`): the helper block plus the calls in `exportJSON`,
`exportCSV` and `shareBillPdf`. No service worker is bundled on purpose —
the APK is the app shell.

## Notes / limits

- Data does NOT migrate automatically from the browser PWA — users moving
  from the web version can use Settings/backup: "Download backup" in the
  browser, then "Restore" in the app.
- Uninstalling the app or "Clear storage" in Android settings deletes the
  user's data — recommend the JSON backup regularly (the app prompts none;
  consider adding one).
- `targetSdk 35` satisfies Google Play's current API-level requirement;
  system-bar insets are handled in `MainActivity.kt`.
