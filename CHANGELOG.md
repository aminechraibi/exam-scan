# Changelog

All notable changes to ExamScan are documented in this file.
The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [1.2.0] - 2026-12-22

### Added
- Room database schema v2 with tested `MIGRATION_1_2` preserving all existing user exams, papers, and pages.
- Paper management: search by number or display name, filter chips (`All`, `Complete`, `Incomplete`, `Excess`, `Duplicates`), sorting (`Newest`, `Paper number`, `Custom order`, `Most/Fewest pages`), live exam statistics strip, batch selection, rename, reorder, merge, split, and move pages between papers.
- Safe Undo via Snackbar for deleted papers, batch deletions, and deleted pages using temporary trash recovery.
- SHA-256 duplicate page detection with warning indicators on papers and pages.
- Upgraded image editor with pinch-to-zoom, pan, double-tap zoom, interactive drag-to-crop overlay, straighten slider (-15° to +15°), contrast/brightness adjustments, live before/after comparison, revert, and reversible metadata persisted in Room.
- Configurable PDF & ZIP export dialog supporting selected papers vs complete exam, PDF quality presets (`Compact`, `Standard`, `High`), labeled vs original images toggle, customizable filename, progress indicator, and output integrity validation (`%PDF-` header / ZIP entry verification).
- Pre-operation free-storage checks, transactional bulk-scan rollback, atomic JPEG/export temp-file writes, double-action guards, and startup cleanup of stale temp files.
- Comprehensive Robolectric tests covering Room migration, duplicate detection, paper management, Undo, reversible edits, configurable exports, rollback, and filtering/sorting.

### Changed
- Modularized `MainActivity.kt` into focused UI screens (`HomeScreen.kt`, `ExamScreen.kt`, `PaperScreen.kt`, `PageImageEditorScreen.kt`, `Components.kt`).
- Updated image decoding to sample large bitmaps safely and prevent out-of-memory errors during rendering and PDF generation.
- Included optional `displayName` and `sortOrder` fields in JSON backups while staying compatible with v1 backups.

### Fixed
- Fixed `deletePaper` to remove exact file paths referenced by each paper's pages instead of deleting by mutable `paperNumber` directory.
- Fixed silent failures in `replace()` and `insert()` actions by surfacing progress and error feedback.
- Fixed Coil thumbnail caching after page edits/relabeling using keyed `ImageRequest`s.

## [1.1.0] - 2026-12-22

### Added
- Settings screen accessible from the home and exam screens with Jetpack DataStore persistence.
- Theme selector supporting Light (default), Dark, and System modes with matching light startup theme and edge-to-edge system bars.
- Configurable defaults for pages per paper and initial page editor image filter.
- Storage Access Framework JSON backup and restore for exam metadata and settings with strict validation and credential exclusion.
- Clear all local data action with confirmation dialog.
- In-app About section reading the actual app name and versionName from PackageManager, plus repository and release links.
- Support card linking to Ko-fi via external browser intent without adding INTERNET permission.
- Adaptive, monochrome, and legacy PNG launcher icons with a minimalist flat design.
- Robolectric unit tests covering JSON backup validation, diagnostics redaction/deduplication/size limits, and PackageManager metadata.
- Automated version-based GitHub CI/CD release pipeline with APK signature verification, credential scanning, and SHA-256 checksum publishing.

### Changed
- Upgraded Diagnostics with a strict 500 KB storage cap, occurrence-count deduplication with first/last timestamps, foreground-only stall watchdog, formatted in-app report viewer, copy, SAF save, share error handling, and credential pattern redaction.
- Enabled R8 resource shrinking and added targeted ProGuard keep rules for release builds.
- Polished Material 3 Light/Dark theming, adaptive centered layouts for wide screens, localized string resources, and auto-mirrored navigation icons.

### Fixed
- Fixed PageImageEditor to load the selected page directly instead of observing an empty paper stream.
- Handled missing browser and share target apps gracefully without crashing.
