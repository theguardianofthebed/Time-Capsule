# Task handoff: Issue #52 System Camera Photo Attachment

- **Confirmed owner:** User J; supplied directly in initial prompt
- **Scope / period / different human reviewer:** Approved stretch; 29 November 2026 KST; User G (nominated/pending review)
- **Issue / PR:** [Issue #52](https://github.com/theguardianofthebed/Time-Capsule/issues/52) / Draft PR pending creation
- **Branch / base / head:** `feature/52-system-camera-photo` / `9fa1151b3f43ee0f0d9029785102c69faf9728a9` / HEAD
- **State:** AWAITING_REVIEW
- **Boundary:** `S04ContentDraftFragment.kt`, `CapsuleDraftViewModel.kt`, `AndroidPhotoInput.kt`, `ExifOrientationHelper.kt`, `AccountCleanupOrchestrator.kt`, `TimeCapsuleApplication.kt`, `S07CapsuleDetailFragment.kt`, `AndroidManifest.xml`, `camera_staging_paths.xml`, `strings.xml`, `SystemCameraPhotoTest.kt`
- **Predecessors:** Issue #22 -> merged PR #51 -> merge commit `9fa1151b3f43ee0f0d9029785102c69faf9728a9` -> 468 JVM tests passed
- **Contract:** Atlas r55: FR-04, ARC-06, ARC-07, DD-04, DD-18, DD-25, DD-27, AC-02, AC-10, AC-13, AC-14, T-05, T-31, T-44
- **Overlap inspection:** Inspected live repository state on 29 November 2026 KST. Prerequisite #22 merged on main. No competing claims on camera extension.
- **Readiness:** All 8 readiness preflight gates passed. Evidence file: `docs/agent-tools/readiness-evidence-issue52.json`. Command: `py tools/check_readiness.py --manifest docs/agent-tools/dependencies.json --issue 52 --evidence docs/agent-tools/readiness-evidence-issue52.json` -> `PREFLIGHT_RECORD_VALID`.

## Completed work

- Configured non-exported `FileProvider` with authority `${applicationId}.camera.fileprovider` mapping to private `cacheDir/camera_staging` (`camera_staging_paths.xml`). Added `<queries>` intent for `android.media.action.IMAGE_CAPTURE` in `AndroidManifest.xml`.
- Implemented choice dialog in S-04 (`S04ContentDraftFragment.kt`) offering "Choose photo" (PhotoPicker on API 33+, DocumentPicker on API 26-32) and "Take photo" (System camera via `ActivityResultContracts.TakePicture`).
- Added durable draft save barrier (`persistPhotoDraftSuspend`) before camera launch in `CapsuleDraftViewModel.kt`.
- Bound camera request ownership to session generation, active UID, capsule ID, unique request ID and staging file URI (`PendingCameraRequest`).
- Ensured double-tap and busy guards prevent conflicting or multiple camera launches.
- Provided correlation handling (`onCameraResult`) verifying request ownership, staging file existence and size (>0 bytes) before adopting the photo via `OriginalPhotoStore` retention pipeline.
- Handled cancellation quietly without altering draft text or existing photo.
- Implemented display-only EXIF orientation matrix correction in `ExifOrientationHelper.kt`, applied in `AndroidPhotoInput.preview()` and `S07CapsuleDetailFragment.decodeSampledBitmap()`, leaving original file bytes and SHA-256 digest unchanged.
- Integrated camera staging directory cleanup into `AccountCleanupOrchestrator.kt` and `TimeCapsuleApplication.kt` during account logout/switch.
- Added comprehensive unit tests in `SystemCameraPhotoTest.kt` verifying cancellation, stale session rejection, double-tap guard, EXIF orientation helper, and account cleanup.
- Automated verification: 473 JVM unit tests passed (`gradle_build(":app:testDebugUnitTest")`), debug APK assembled (`gradle_build(":app:assembleDebug")`), lint clean (0 errors).

## Remaining work

- Physical device end-to-end verification (real camera capture -> S-04 preview -> S-06 review/send -> authorized S-07 detail display).
- Independent peer review by User G.

## Workspace and recovery

- All implementation files and tests are committed or staged on branch `feature/52-system-camera-photo`.
- On resume, verify branch `feature/52-system-camera-photo` against base `9fa1151b3f43ee0f0d9029785102c69faf9728a9` and rerun `py tools/check_readiness.py --manifest docs/agent-tools/dependencies.json --issue 52 --evidence docs/agent-tools/readiness-evidence-issue52.json`.

## Next action

- Push branch `feature/52-system-camera-photo` and open Draft PR for Issue #52.
- User G to perform independent review. User J ongoing log: `docs/agent-logs/user-j/agent-log.md`.
