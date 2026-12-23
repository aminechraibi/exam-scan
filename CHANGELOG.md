# Changelog

All notable changes to ExamScan are documented in this file.
The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [1.3.1] - 2026-12-22

### Added
- Persistent `processed_scan_batches` table (Room schema v4 with incremental `MIGRATION_3_4`, retaining `3.json` and exporting `4.json`) so scan recovery retries are strictly idempotent inside the same database transaction.
- Explicit backup restore conflict handling (`BackupConflictPolicy`: `FAIL`, `RENAME_DUPLICATES`, `SKIP_EXISTING`) with a conflict dialog in Settings instead of silently skipping existing exams.
- Shared `mutationMutex` across `ExamRepository`, `BackupManager`, and startup cleanup so backups, restores, exports, and mutations cannot race concurrently.
- Legacy v1 edited-image preservation during relabeling (`movePageToPaper`, `mergePapers`, `splitPaper`, and collision-safe `undo`), including safe fallback when `originalPath` is missing.
- Fault-injection and regression test suite (`DataIntegrityFaultInjectionTest`, 15 tests) covering post-commit edit failure safety, protected startup cleanup, idempotent batch retries, missing-target failures, mid-group bulk rollback without orphans, post-commit ZIP restore safety, conflict handling, shared mutex locking, Undo validation, legacy edit preservation, `MIGRATION_3_4`, empty-dir/temp-file rollback on failed imports, and durable ML Kit pending request recovery.

### Fixed
- Replaced post-commit in-place file swaps with immutable versioned image filenames and atomic Room reference updates across edits, moves, merges, splits, retakes, and Undo, so process termination never leaves DB rows pointing to missing or swapped images.
- Updated `deleteExam`, `deletePaper`, `deletePage`, `deletePapersWithUndo`, and `deletePageWithUndo` to commit Room deletions (after copying to trash for Undo) before removing original files from disk.
- Hardened `ImageProcessor.cleanupStaleTempFiles` to query DB-referenced paths inside the lock and never delete any referenced image (or touch `scans/` when referenced paths are unavailable).
- Fixed partial bulk import orphan leak inside `addBulk` by recording every created file immediately upon creation in a flat rollback list.
- Fixed `copyAndLabel()` and `pruneEmptyParentDirs()` so missing, deleted, or corrupted source images leave no database rows, orphaned files, temp/swap files, or empty paper/exam directories.
- Closed the scan recovery gap between receiving ML Kit results and durably staging images by persisting `requestId` and `resultUris` synchronously before async staging, staging idempotently by `requestId`, and clearing `active_request` atomically only after staging commits.
- Fixed `ComposeSmokeTest.diagnosticsSettingsAreReachable` by waiting for Settings composition and scrolling the `LazyColumn` to the Diagnostics header, master switch, and share button so controls are verified on small screens.
- Resolved the Kotlin reified-type inference warning in `AppDatabase.MIGRATION_2_3` (`arrayOf<Any>(newNumber, paperId)`).
- Fixed `replacePage` and `insertPage` to throw `NoSuchElementException` instead of silently succeeding when the target page or paper no longer exists.
- Fixed ZIP and JSON restore so failures after Room commits (such as DataStore settings updates) can never delete restored image files, and checked actual uncompressed ZIP size against free storage before copying.
- Validated Undo snapshots before restoring database rows (rejecting missing/corrupted trash and duplicate Undo calls).
- Restored Room schema `3.json` alongside `1.json`, `2.json`, and `4.json` under `app/schemas/com.example.examscan.data.AppDatabase/`.

## [1.3.0] - 2026-12-22

### Added
- Full portable ZIP backup and restore (alongside lightweight JSON metadata backup) bundling unmodified original scans, labeled pages, edit metadata, and app settings with SHA-256 verification, entry/size limits, and safe path validation before restore.
- Persistent scanner request store and recoverable staged scan batch banner so interrupted or failed single, bulk, retake, and insert scan results are never silently discarded across activity recreation or process death.
- Explicit confirmation dialogs before merging papers or moving a page between papers.
- Room database schema v3 with `MIGRATION_2_3` deduplicating any legacy duplicate `(examId, paperNumber)` entries and enforcing a unique composite index.
- Automatic, pixel-preserving SHA-256 hash backfill for legacy pages missing `contentHash`.
- Restored Android emulator instrumented testing (`instrumented-tests` job) in `.github/workflows/release.yml`, gated alongside unit tests, lint, and R8 checks before publishing signed releases.
- Regression tests covering A4 PDF page sizing, strict missing/corrupt export failure, `v2 -> v3` migration, Undo paper-number collision handling, persistent scan recovery, legacy hash backfill, edit failure rollback, filtered reorder safety, full ZIP backup/restore round trips, invalid ZIP rejection, rotated crop geometry, and disabled cloud backups.

### Changed
- Standardized PDF export page dimensions to A4 (`595 x 842` pt) independently of JPEG quality presets.
- Updated image decoding to enforce a heap-aware decoded pixel budget and sized Coil image requests explicitly for lower memory usage.
- Disabled Android cloud backups and device transfers (`allowBackup="false"`, `fullBackupContent="false"`, `data_extraction_rules.xml`).
- Updated diagnostics file writes to use atomic temp-file swaps while preserving the private, deduplicated 500 KB cap.

### Fixed
- Made database and filesystem mutations serialized (`Mutex`), non-cancellable at commit points, and staged via temporary files and swap backups so previous valid images are never overwritten or deleted before replacements are safely committed.
- Fixed Undo paper restoration to assign a unique paper number when the original number was reused, and scoped Undo Snackbar dismissal so dismissing a stale Snackbar cannot clear a newer Undo action.
- Fixed paper reordering under active filters/search by disabling reorder when filtered and swapping within the full custom-order list.
- Fixed image editor crop coordinates to align strictly with actual rotated image bounds, stabilized crop drag gestures using `rememberUpdatedState` + `pointerInput(Unit)` with corner and edge handles, clipped non-crop previews to match saved output, and preserved existing page edits when opening the editor.
- Fixed exports to fail cleanly instead of silently skipping missing or corrupted pages, and verified full ZIP entry decompression during validation.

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
