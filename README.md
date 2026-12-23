# ExamScan — Offline Android Exam Paper Scanner

[![Android](https://img.shields.io/badge/Android-6.0%2B%20(API%2023)-3DDC84?logo=android&logoColor=white)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.1.10-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Jetpack Compose](https://img.shields.io/badge/Jetpack%20Compose-Material%203-4285F4?logo=jetpackcompose&logoColor=white)](https://developer.android.com/compose)
[![CI & Release](https://github.com/aminechraibi/exam-scan/actions/workflows/release.yml/badge.svg)](https://github.com/aminechraibi/exam-scan/actions/workflows/release.yml)
[![Latest Release](https://img.shields.io/github/v/release/aminechraibi/exam-scan?label=release)](https://github.com/aminechraibi/exam-scan/releases)
[![Privacy](https://img.shields.io/badge/Storage-Local--first%20%7C%20No%20Account-166534)](#privacy--security)

A lightweight, local-first Android application for quickly scanning, grouping, labeling, and exporting exam papers using **Kotlin**, **Jetpack Compose (Material 3)**, **Room**, **Jetpack DataStore**, and **Google ML Kit Document Scanner**.

No accounts, no servers, and no `INTERNET` permission requested by the app.

## Core Features

- **Exam Folder Management**: Create exam folders with a name, date (defaults to today), and expected pages per paper (1–50).
- **Single & Continuous Bulk Scanning**: Scan an exact page limit per paper or scan continuously with progress indicators, pre-operation storage checks, immutable versioned image staging, serialized mutations, persistent scan request recovery across activity recreation, and idempotent recoverable staged batches (Room `processed_scan_batches`).
- **Paper Management & Duplicate Detection**: Search papers by number or custom display name, filter (`All`, `Complete`, `Incomplete`, `Excess`, `Duplicates`), sort (`Newest`, `Paper number`, `Custom order`, `Most/Fewest pages`), view live exam statistics, batch select, rename, reorder, merge (with confirmation), split, and move pages between papers (with confirmation) with collision-safe **Undo** support.
- **SHA-256 Duplicate Alerts**: Automatically flags identical scanned images across an exam and safely backfills missing hashes for legacy pages without altering image pixels.
- **Clean Original + Labeled Copies**: Each scanned page stores an unmodified local copy of the JPEG returned by ML Kit (`*_original.jpg`) alongside a separate labeled JPEG stamped with `Paper N` only in the top-left corner.
- **Interactive Image Editor**: Smooth pinch-to-zoom, pan, double-tap zoom, image-bounds-aligned corner/edge drag-to-crop overlay, 90° rotation, straighten (-15° to +15°), contrast/brightness adjustments, Original/Grayscale/Contrast filters, live before/after compare, revert, and reversible metadata stored in Room.
- **Configurable PDF & ZIP Exports**: Export the complete exam or selected papers as standard A4 PDFs (independent of quality preset: `Compact`, `Standard`, `High`) or images ZIPs, labeled or original images, customizable filenames, progress feedback, and strict validation that fails cleanly if any page is missing or unreadable.
- **Adaptive Material 3 UI**: Polished Light (default), Dark, and System themes with edge-to-edge layout and centered wide-screen layouts for tablets and foldables.
- **Minimalist Adaptive App Icon**: Flat vector adaptive icon with foreground, background, Android 13+ monochrome themed layer, and legacy PNG fallbacks.

## Settings, Backup & Support

Open the **Settings** gear icon from the home screen or an exam screen to configure:

- **Appearance**: Switch between **Light** (default), **Dark**, and **System** themes, persisted with Jetpack DataStore Preferences.
- **Defaults**: Pre-set default pages per paper and the default image filter used in the page editor.
- **Data & Backup**: Export a full portable **ZIP backup** (original scans, labeled pages, edit metadata, and settings with SHA-256 validation) or a lightweight **JSON metadata backup** via Storage Access Framework, restore either format automatically after validation with explicit conflict handling (import as copy, skip existing, or cancel), or clear all local data with confirmation. Android cloud backup and device transfer are disabled (`allowBackup="false"`).
- **Diagnostics**: Opt-in, local-only diagnostic logging (disabled by default) with a strict **500 KB** size limit, automatic deduplication (occurrence counts + first/last timestamps), a foreground-only stall watchdog, and actions to **View**, **Copy**, **Save**, **Share**, or **Clear** reports.
- **About**: Displays the actual app name and version from Android `PackageManager`, minimum Android version, and links to the repository and releases.
- **Support**: Optional Ko-fi link opened externally via `Intent.ACTION_VIEW` with graceful fallback if no browser is installed.

## Download & Installation

Download the latest signed APK from [GitHub Releases](https://github.com/aminechraibi/exam-scan/releases).

- **Current version in source**: `1.3.1` (`versionCode 12`) — expected release artifact: `exam-scan-v1.3.1-release.apk` (with matching `.sha256` checksum file).
- **Latest published release on GitHub**: `v1.0.7` (`ExamScan-v1.0.7.apk`) — the workflow automatically publishes `exam-scan-v1.3.1-release.apk` once pushed to `main` with valid signing secrets.
- **Minimum Android version**: Android 6.0 (API 23) or newer, with Google Play services for ML Kit Document Scanner.

### Install on Android

1. Download the `.apk` and matching `.sha256` file from the release page.
2. Verify the SHA-256 checksum (commands below).
3. Open the APK on your Android device and allow **Install unknown apps** if prompted.

### Verify Checksum (SHA-256)

**Linux:**
```bash
sha256sum -c exam-scan-v1.3.1-release.apk.sha256
```

**macOS:**
```bash
shasum -a 256 -c exam-scan-v1.3.1-release.apk.sha256
```

**Windows (PowerShell):**
```powershell
Get-FileHash .\exam-scan-v1.3.1-release.apk -Algorithm SHA256
Get-Content .\exam-scan-v1.3.1-release.apk.sha256
```

## Important ML Kit Note

ML Kit Document Scanner returns a processed document JPEG and does not expose the raw camera sensor frame. ExamScan therefore stores the unmodified JPEG returned by ML Kit as `*_original.jpg` and generates a separate labeled JPEG for tracking and export. The first scan on a device may take slightly longer if Google Play services downloads scanner components.

## Privacy & Security

- **Local-First Storage**: Exams, papers, images, settings, and optional diagnostic logs stay strictly in app-private storage (`files/scans/`, Room database, DataStore Preferences).
- **No App-Declared Network Permissions**: ExamScan's own `AndroidManifest.xml` requests **no** `INTERNET` or broad storage permissions. Exported files and backups use `FileProvider` and Storage Access Framework (SAF). Note that the bundled Google Play services ML Kit dependency merges `INTERNET` and `ACCESS_NETWORK_STATE` into the final manifest for dynamic scanner module delivery.
- **No Embedded API Keys**: No developer-owned API keys or credentials are hardcoded or bundled in the APK.
- **Sanitized Diagnostics**: Disabled by default. Logs redact URIs, file paths, and common credential patterns, omit exam names and scan images, deduplicate repeated errors, and enforce a strict 500 KB cap.
- **Validated Backups & No Cloud Backup**: Android cloud backup/transfer is disabled (`allowBackup="false"`, `data_extraction_rules.xml`). Portable ZIP backups validate entry paths, entry/size limits, image readability, and SHA-256 checksums before restoring, check real uncompressed storage requirements, handle exam conflicts explicitly, and never delete restored images on post-commit settings errors; JSON backups enforce a 5 MB limit, validate schema version and field ranges, and reject credential-like keys. Room database schemas `1.json` through `4.json` are versioned under `app/schemas/`.

## Technology Stack

- **Language**: Kotlin 2.1.10
- **UI**: Jetpack Compose (BOM 2025.02.00), Material 3, Navigation Compose 2.8.7, Coil 3.1.0
- **Persistence**: Room 2.7.0 (KSP 2.1.10-1.0.31), Jetpack DataStore Preferences 1.1.2
- **Scanning**: Google ML Kit Document Scanner (`play-services-mlkit-document-scanner:16.0.0`)
- **Testing**: JUnit 4, Robolectric 4.14.1, Kotlin Coroutines Test
- **Build & CI**: Gradle 8.10.2, AGP 8.8.2, JDK 21, R8 + Resource Shrinking, GitHub Actions (SHA-pinned `node24` actions)

## Local Build & Testing

### Requirements
- JDK 21 (or JDK 17+)
- Android SDK 35
- Physical Android device with Google Play services for document scanner testing

### Commands

```bash
# Debug build, androidTest compilation, unit + Robolectric tests, lint, and R8 check (no release keystore required)
./gradlew :app:assembleDebug :app:compileDebugAndroidTestKotlin :app:testDebugUnitTest :app:lintDebug :app:minifyReleaseWithR8
```

Instrumented UI and Room/repository integration tests (`:app:connectedDebugAndroidTest`, 30 tests) run on an API 34 Android emulator in GitHub Actions, and live ML Kit Document Scanner capture requires a physical Android device with Google Play services.

Debug APK output:
```text
app/build/outputs/apk/debug/app-debug.apk
```

Signed release build (requires keystore environment variables):
```bash
KEYSTORE_PATH=/path/to/my-upload-key.jks \
ANDROID_KEYSTORE_PASSWORD=... \
ANDROID_KEY_ALIAS=... \
ANDROID_KEY_PASSWORD=... \
./gradlew :app:assembleRelease
```

## Automated GitHub Releases & Required Secrets

`.github/workflows/release.yml` runs CI on every pull request and push to `main`. When a push to `main` increases `versionName` above the latest published release, the workflow automatically validates signing credentials, builds and verifies the signed APK (certificate match, metadata, non-debuggable flag, credential pattern scan), generates a SHA-256 checksum, creates tag `v<versionName>`, and publishes the GitHub Release.

> **Important**: Do **not** manually create the git tag `v<versionName>` before CI runs—the workflow gates automatic publishing on that tag not already existing.

Configure these exact four GitHub Actions repository secrets for release publishing:

- `ANDROID_KEYSTORE_BASE64` — Base64-encoded release keystore (`.jks` / `.keystore`)
- `ANDROID_KEYSTORE_PASSWORD` — Keystore password
- `ANDROID_KEY_ALIAS` — Signing key alias
- `ANDROID_KEY_PASSWORD` — Key password

## Storage Layout

```text
files/scans/
└── exam_<id>/
    └── paper_<number>/
        ├── page_1_<timestamp>_original.jpg
        └── page_1_<timestamp>_labeled.jpg
```

Temporary exports are written to `cache/exports/` and shared safely via `FileProvider`.

## License

No open-source license file is currently assigned to this repository. All rights remain with the repository owner until a license is explicitly chosen.

## Suggested GitHub Topics

`android`, `kotlin`, `jetpack-compose`, `material3`, `document-scanner`, `ml-kit`, `exam-scanner`, `pdf-export`, `offline-first`, `room-database`, `datastore`, `privacy-first`, `open-source`, `github-actions`

---

## Support

Found this useful? A coffee goes a long way ☕

<a href='https://ko-fi.com/P5P21ZQGK2' target='_blank'><img height='72' style='border:0px;height:72px;' src='https://storage.ko-fi.com/cdn/kofi6.png?v=6' border='0' alt='Buy Me a Coffee at ko-fi.com' /></a>
