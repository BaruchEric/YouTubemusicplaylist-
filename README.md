# CrateSync (Kotlin Multiplatform)

CrateSync is a local-first music library studio, playlist curation hub, Google Drive Source-of-Truth synchronizer, and YouTube Music playlist publisher built with **Kotlin Multiplatform (KMP)** and **Compose Multiplatform**.

## Supported Platforms

- **Android** (Compose Multiplatform + Media3 / ExoPlayer + SQLDelight Android driver + OkHttp)
- **iOS** (Compose Multiplatform via `MainViewController` + SwiftUI host `iosApp` + AVAudioEngine bridge + SQLDelight Native driver + Darwin)
- **Desktop (macOS, Windows, Linux)** (Compose Desktop JVM + dual-deck JVM audio & PCM loudness decoder + SQLDelight JDBC SQLite + CIO)
- **Web (Kotlin/WasmJs)** (ComposeViewport + File System Access API / directory input + dual-deck Web Audio API & ReplayGain loudness decoder + IndexedDB persistence + Ktor Js engine)
- **Server (`:server`)** (Ktor Netty JVM backend serving the versioned Kotlin/Wasm web app at `/` and proxying authenticated `gemini-4-hydrogen` metadata grounding and genre classification)

## Module Layout

- `:shared` — Pure-Kotlin core engines (`BinaryAudioParser`, `AudioIntegrityScanner`, `DuplicateDetector`, `ScanMatcher`, `SyncEngine`, `LibraryMerge`, `FolderMappingMerge`, `SmartPlaylists`, `SmartSearch`, `SmartShuffle`, `AudioTransitions`, `ReplayGainEngine` ITU-R BS.1770, `AnalyticsEngine`, `YouTubeBulkMatch`, `YouTubePush` LIS optimal reorder, `MatchRefresh` 30-day policy, `GoogleDriveApiClient` 3-phase fair DFS + byte-range tags + resumable upload), SQLDelight schema (`CrateSyncDatabase.sq`), unidirectional `CrateSyncStore`, and platform adapters (`androidMain`, `iosMain`, `jvmMain`, `wasmJsMain`).
- `:composeApp` — Shared Compose Multiplatform UI across all 7 workspaces (`Dashboard`, `Device Storage`, `Playlists`, `Smart Playlists`, `Sync Queue`, `Scan Logs`, `Drive & Transfer`), adaptive navigation shell, live watcher status pill, dual-deck mini-player with crossfade/ReplayGain popovers, 6 native Canvas analytics charts, and platform entrypoints.
- `:server` — Ktor Netty JVM server verifying Firebase ID JWTs via Google JWKS, enforcing `GEMINI_ALLOWED_EMAILS` and per-account rate limits (240 req / 10 min, max 2 in-flight), and calling `gemini-4-hydrogen` strictly server-side using `GEMINI_API_KEY`.
- `iosApp/` — SwiftUI host wrapping `MainViewControllerKt.MainViewController()`.

## Environment Configuration

Copy `.env.example` and configure server-side environment variables when running `:server`:

- `GEMINI_API_KEY` — Server-only Gemini API key (never exposed to clients)
- `FIREBASE_PROJECT_ID` — Optional override (defaults to `firebase-applet-config.json`)
- `GEMINI_ALLOWED_EMAILS` — Optional comma-separated allowlist for AI routes
- `PORT` / `BIND_HOST` — Server bind settings (defaults `3000` / `0.0.0.0`)

## Build & Run Commands

Requires JDK 17+. The Gradle wrapper in the repo (`./gradlew`) downloads Gradle 9.3.1.

```bash
# Run shared multiplatform unit tests
./gradlew :shared:allTests

# Run Desktop app (macOS / Windows / Linux)
./gradlew :composeApp:run

# Build Android debug APK
./gradlew :composeApp:assembleDebug

# Run Web (Kotlin/WasmJs) dev server
./gradlew :composeApp:wasmJsBrowserDevelopmentRun

# Run Ktor Gemini AI proxy server (port 3000)
./gradlew :server:run
```

For **iOS**, open `iosApp/CrateSync.xcodeproj` in Xcode, select the CrateSync scheme and run on an Apple Silicon simulator or a signed device. The build resolves Firebase with Swift Package Manager and embeds the Compose framework.

## Google sign-in

Drive requests read access to the library and write access to files the app creates or opens. Publishing to YouTube requests the YouTube permission when the user confirms the action. Reconnect Google Drive renews access for the current account.

Android uses Google Play services authorization and iOS uses the system browser with PKCE. Both exchange the Google credential for a Firebase session with App Check. For a new development machine, register its Android debug signing certificate and register the simulator's App Check debug token in the matching Firebase app. The iOS simulator also reads its app-specific token from the Firebase CLI host config at `~/.config/configstore/firebase-appcheck.json`. Keep debug tokens private. Signed release builds use Play Integrity on Android and App Attest on iOS. Register the release signing certificate and link the Play project before distributing an Android release.

Desktop opens the system browser and listens for a one-time callback on an available localhost port from 3000 through 3002. The Kotlin web client opens a Firebase Google popup on its own origin. Both use Firebase App Check with reCAPTCHA Enterprise. The web development server uses the authorized origin `http://localhost:8080`.

The iOS targets are `iosArm64` and `iosSimulatorArm64`. See [deployment instructions](docs/DEPLOY.md) for publishing the Kotlin/Wasm client and Ktor server to `music.beric.ca`.

## Privacy & Policies

- OAuth access tokens (Google Drive & YouTube) are held strictly in memory and never persisted to disk.
- Destructive actions and remote YouTube/Google Drive writes always require explicit user confirmation.
- Legal disclosures: [Privacy Policy](docs/privacy.html) · [Terms of Service](docs/terms.html) · [YouTube API Audit](docs/YOUTUBE_AUDIT.md).
