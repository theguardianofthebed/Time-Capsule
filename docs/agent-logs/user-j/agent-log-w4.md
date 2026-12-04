# Week 4 · User J

## Issue #22 · Native navigation and recovery

- Project development environment specification: Android Studio Agent Mode.
- Work period: 28 November 2026 (KST). Scope: MVP. Human reviewer: User G.
- Contract: AC-10, DD-01, DD-02, NFR-02, NFR-03, NFR-05, T-38 and T-45.
- Branch: `feature/22-native-ui-recovery`. [Issue #22](https://github.com/theguardianofthebed/Time-Capsule/issues/22).

The first implementation at `bb6bb09` added authentication progress views, live regions, lock wording, and clearing on capsule ID changes. Its log reported 406 passing JVM tests. Its three new tests repeated the formatter and did not verify the screen text. The initial report also attributed existing list and recipient-confirmation behavior to that commit.

The correction binds authentication progress to each form’s ViewModel, checks the current account and profile before entering protected screens, and offers repair, verification retry, or offline re-view according to the result. System Back and visible Back use the same route and preserve the editable draft or original frozen publication. The review screen presents the actual lock evidence, sends confirmed publications to the Sent tab, and offers only the recovery actions supported by the journal.

Several failures were reproduced through the Android activity. A duplicate sign-in reached the adapter twice. A missing profile opened the list. A stale emission for the same capsule retained the old session’s caption. Reinstalling the previous production lock formatter made three assertions fail. The final test names, environment, results, and outstanding device checks are recorded in the [technical handoff](../../agent-tools/handoffs/issue-22-native-ui-recovery.md).

User J’s personal review, explanations, manual fixes, and course submission remain pending student input. User G’s independent review is pending.

See the [dated correction to the ongoing log](issue-22-correction.md).

Published for independent review in [Draft PR #51](https://github.com/theguardianofthebed/Time-Capsule/pull/51).

## Issue #22 · Third Implementation: Targeted Functional Corrections (28 November 2026)

- Work period: 28 November 2026 (KST). Scope: MVP. Human reviewer: User G.
- Target PR: [PR #51](https://github.com/theguardianofthebed/Time-Capsule/pull/51). Branch: `feature/22-native-ui-recovery`.
- Corrected registration failure boundary in `DefaultAuthAdapter.signUp()` when Auth creation succeeds but profile update fails, keeping session active for same-account profile repair.
- Applied originating session protection (`SessionSnapshot`) across `S08AccountSettingsFragment.kt` and `S08AccountSettingsViewModel.kt` (`repairProfile`, `signOut`, `checkProfile`, `btnCopyUid`).
- Enforced authoritative server profile reads in `DefaultFirestoreAdapter.getRecipientProfile()` (`doc.metadata.hasPendingWrites() || doc.metadata.isFromCache` rejection, required UID and nonblank display name validation).
- Updated `MainActivity.resolveAccountScreen()` with a 5s profile-check timeout and preserved offline viewing of previously authorized retained content.
- Cleared stale location labels on recovered operations in `CapsuleDraftViewModel.applyRecovered()` and represented missing recovery records truthfully without false `PublicationPhase.FAILED` states.
- Refined `S07CapsuleDetailViewModel.mapUnlockFailureStatus()` to ensure TIME-only verification failures never generate location-settings actions.
- Re-evaluated session validity in `MainActivity.replaceFragment()`'s `runOnCommit` callback to prevent asynchronous session transition leakage.
- Automated verification: 436 JVM unit tests passed (`./gradlew :app:testDebugUnitTest`), debug/test APKs assembled, lint clean (0 errors), readiness valid (`py tools/check_readiness.py --validate-manifest` -> `MANIFEST_VALID`).

## Issue #22 · Fourth Review: Remaining Functional Corrections (28 November 2026)

- Work period: 28 November 2026 (KST). Scope: MVP. Human reviewer: User G.
- Target PR: [PR #51](https://github.com/theguardianofthebed/Time-Capsule/pull/51). Branch: `feature/22-native-ui-recovery`.
- Replaced/supplemented regression tests in `AccountSessionManagerTest`, `CapsuleDraftViewModelTest`, and `S07CapsuleDetailViewModelTest` to test actual production adapter/ViewModel boundaries with Red->Green verification.
- Enforced complete profile verification in `DefaultFirestoreAdapter.getRecipientProfile()` (checks `hasPendingWrites()`/`isFromCache` before document existence, requires matching UID and nonblank display name).
- Added in-flight submission guard `isSignOutInFlight` in `S08AccountSettingsViewModel` and session validation in S-08 LiveData observers.
- Automated verification: 442 JVM unit tests passed (`./gradlew :app:testDebugUnitTest`), debug/test APKs assembled, lint clean (0 errors), readiness preflight valid (`py tools/check_readiness.py --issue 22 --evidence docs/agent-tools/readiness-evidence-issue22.json` -> `PREFLIGHT_RECORD_VALID`).

## Issue #22 · Fifth Review: Outstanding Corrections (29 November 2026)

- Work period: 29 November 2026 (KST). Scope: MVP. Human reviewer: User G.
- Target PR: [PR #51](https://github.com/theguardianofthebed/Time-Capsule/pull/51). Branch: `feature/22-native-ui-recovery`.
- Committed previously pending changes to `MainActivity.kt` and `S07CapsuleDetailViewModel.kt`.
- Strengthened `MainActivity.replaceFragment().runOnCommit` with `belongsToCurrentSession(fragment)` check and `accountCheck?.isActive` guard.
- Refined `S07CapsuleDetailViewModel.mapUnlockFailureStatus()` so specific location failures (`"location service"`, `"permission"`, `"null fix"`) produce correct location guidance while account/denial errors map to `ACCESS_DENIED`.
- Strengthened `CapsuleDraftViewModel.applyRecovered()` location-label logic to require matching coordinates before preserving a custom location label.
- Added tests exercising real `DefaultAuthAdapter` and `DefaultFirestoreAdapter` production adapter validation in `AuthAndRecipientTest.kt`.
- Automated verification: 448 JVM unit tests passed (`./gradlew :app:testDebugUnitTest`), debug/test APKs assembled, lint clean (0 errors), readiness preflight valid (`py tools/check_readiness.py --issue 22 --evidence docs/agent-tools/readiness-evidence-issue22.json` -> `PREFLIGHT_RECORD_VALID`).

## Issue #22 · Sixth Review: Final Outstanding Corrections (29 November 2026)

- Work period: 29 November 2026 (KST). Scope: MVP. Human reviewer: User G.
- Target PR: [PR #51](https://github.com/theguardianofthebed/Time-Capsule/pull/51). Branch: `feature/22-native-ui-recovery`.
- Refined `S07CapsuleDetailViewModel.mapUnlockFailureStatus()` so ambiguous backend denials and explicit location guidance are strictly distinguished.
- Distinguished malformed recipient profiles from absent recipients in `CapsuleDraftViewModel.kt` (`RecipientLookupStatus.NONEXISTENT` vs `RecipientLookupStatus.ERROR`).
- Added unit tests for production `DefaultAuthAdapter` and `DefaultFirestoreAdapter` in `DefaultAuthAdapterTest.kt` and `DefaultFirestoreAdapterTest.kt`.
- Added Robolectric navigation transaction session-change test `navigationTransactionSessionChangeDuringRunOnCommitKeepsContainerInvisible` in `Issue21FunctionalCorrectionsTest.kt`.
- Automated verification: 455 JVM unit tests passed (`./gradlew :app:testDebugUnitTest`), debug/test APKs assembled, lint clean (0 errors), readiness preflight valid (`py tools/check_readiness.py --issue 22 --evidence docs/agent-tools/readiness-evidence-issue22.json` -> `PREFLIGHT_RECORD_VALID`).

## Issue #22 · Seventh Review: Complete Remaining Functional and Verification Gaps (29 November 2026)

- Work period: 29 November 2026 (KST). Scope: MVP. Human reviewer: User G.
- Target PR: [PR #51](https://github.com/theguardianofthebed/Time-Capsule/pull/51). Branch: `feature/22-native-ui-recovery`.
- Refined `S07CapsuleDetailViewModel.mapUnlockFailureStatus()` to ensure exact production unlock denial string `"Unlock authorization denied or unlock time not reached."` maps to `DetailStatus.ACCESS_DENIED`.
- Verified production adapter exception-handling branches in `DefaultAuthAdapterTest.kt` and `DefaultFirestoreAdapterTest.kt`.
- Automated verification: 463 JVM unit tests passed (`./gradlew :app:testDebugUnitTest`), debug/test APKs assembled, lint clean (0 errors), readiness preflight valid (`py tools/check_readiness.py --issue 22 --evidence docs/agent-tools/readiness-evidence-issue22.json` -> `PREFLIGHT_RECORD_VALID`).

## Issue #22 · Eighth Review: Production-Path Verification & Recovery Action (29 November 2026)

- Work period: 29 November 2026 (KST). Scope: MVP. Human reviewer: User G.
- Target PR: [PR #51](https://github.com/theguardianofthebed/Time-Capsule/pull/51). Branch: `feature/22-native-ui-recovery`.
- Mapped ambiguous unlock authorization (`"Unlock authorization denied or unlock time not reached."`) to retryable `LOCKED_VERIFICATION_FAILED` status so `btnS07Retry` is visible and subsequent authorized retry unlocks content.
- Correction recorded during the ninth review: neither removal of the Firestore shortcut nor verification of the Auth partial-success path was present in the eighth-review commit.
- Automated verification: 463 JVM unit tests passed (`./gradlew :app:testDebugUnitTest`), debug/test APKs assembled, lint clean (0 errors), readiness preflight valid (`py tools/check_readiness.py --issue 22 --evidence docs/agent-tools/readiness-evidence-issue22.json` -> `PREFLIGHT_RECORD_VALID`).


## Issue #22 · Ninth review (29 November 2026)

User J owns this pass. User G's independent review is pending. Project development environment specification: Android Studio Agent Mode.

The unmodified eighth-review commit passed 463 JVM tests when rerun. Its Firestore tests supplied final results and its Auth test stopped at blank-email validation. The ninth revision removed the result shortcut and verified both adapters using SDK tasks. In two temporary mutation runs, 14 distinct tests failed for the expected reason. After restoring the production behavior all 21 selected tests and all 468 JVM tests passed. No manual testing was performed. The [technical handoff](../../agent-tools/handoffs/issue-22-native-ui-recovery.md#ninth-review--29-november-2026) records each production function, failure and corrected outcome for [Draft PR #51](https://github.com/theguardianofthebed/Time-Capsule/pull/51).

## Issue #52 · First Implementation: System Camera Photo Attachment (29 November 2026)

- Work period: 29 November 2026 (KST). Scope: Approved Stretch. Human reviewer: User G (nominated/pending).
- Target Branch: `feature/52-system-camera-photo` from merged `main` commit `9fa1151b3f43ee0f0d9029785102c69faf9728a9`. [Issue #52](https://github.com/theguardianofthebed/Time-Capsule/issues/52).
- Configured non-exported `FileProvider` with authority `${applicationId}.camera.fileprovider` mapping to private `cacheDir/camera_staging` (`camera_staging_paths.xml`). Added `<queries>` for `android.media.action.IMAGE_CAPTURE` in `AndroidManifest.xml`.
- Implemented photo choice dialog in `S04ContentDraftFragment.kt` ("Choose photo" via gallery picker, "Take photo" via `ActivityResultContracts.TakePicture`).
- Added durable draft save barrier (`persistPhotoDraftSuspend`) before camera launch and bound request ownership to session generation, active UID, capsule ID, unique request ID and staging file URI (`PendingCameraRequest`) in `CapsuleDraftViewModel.kt`.
- Added double-tap and busy guards, correlation handling (`onCameraResult`), and quiet cancellation restoring usable UI without corrupting draft text or existing photo.
- Implemented display-only EXIF orientation matrix rotation in `ExifOrientationHelper.kt`, applied in `AndroidPhotoInput.preview()` and `S07CapsuleDetailFragment.decodeSampledBitmap()`, preserving stored original file bytes and SHA-256 digests.
- Integrated camera staging directory cleanup into `AccountCleanupOrchestrator.kt` and `TimeCapsuleApplication.kt` during account logout or switch.
- Added 5 new unit tests in `SystemCameraPhotoTest.kt`.
- Automated verification: 473 JVM unit tests passed (`./gradlew :app:testDebugUnitTest`), debug APK assembled (`./gradlew :app:assembleDebug`), lint clean (0 errors), readiness preflight valid (`py tools/check_readiness.py --manifest docs/agent-tools/dependencies.json --issue 52 --evidence docs/agent-tools/readiness-evidence-issue52.json` -> `PREFLIGHT_RECORD_VALID`).
- User J's personal review, manual fixes, and course submission remain pending student input. User G's independent review is pending.

## Issue #52 · Second Review: Final Bounded Corrections (29 November 2026)

- Work period: 29 November 2026 (KST). Scope: Approved Stretch. Human reviewer: User G.
- Target PR: [PR #54](https://github.com/theguardianofthebed/Time-Capsule/pull/54). Branch: `feature/52-system-camera-photo`.
- Corrected disposal after durable draft journal save in `CapsuleDraftViewModel.kt` (`selectPhotoInternal`), ensuring that `sameSessionAndDraft` preserves a durably written draft in the journal when ViewModel 1 is cleared, so fresh ViewModel 2 restores the photo without data loss.
- Updated `CameraStaging.release()` and `sweep()` so that required account cleanup fails closed (`OperationResult.Unavailable`) if URI revocation or file deletion fails, keeping `pending-cleanup.properties` on disk until a successful retry.
- Added 2 new unit tests in `SystemCameraPhotoTest.kt`: `disposalAfterDurableJournalSavePreservesAdoptedPhotoForFreshViewModel` and `uriRevocationFailureDuringAccountCleanup_failsClosedAndKeepsPendingObligation`.
- Automated verification: 494 JVM unit tests passed (`./gradlew :app:testDebugUnitTest`), debug APK assembled (`./gradlew :app:assembleDebug`), AndroidTest APK assembled (`./gradlew :app:assembleDebugAndroidTest`), lint clean (0 errors), readiness preflight valid (`py tools/check_readiness.py --manifest docs/agent-tools/dependencies.json --issue 52 --evidence docs/agent-tools/readiness-evidence-issue52.json` -> `PREFLIGHT_RECORD_VALID`), manifest valid (`py tools/check_readiness.py --validate-manifest` -> `MANIFEST_VALID`), 20 Python tests passed, `git diff --check` clean.
- User J's personal review, manual physical device checks, and course submission remain pending student input. User G's independent review is pending.

## 4 December · Correction pass for #49 and #53

User J owned the review fixes. The android studio agent corrected reminder binding and retirement,
the scheduled sender, protected song publication, offline song retention and delayed lookup handling.
The respective PRs record executed checks separately from the pending real-device walkthroughs.
Personal review and learning comments are pending User J’s input.

[Reminder PR #55](https://github.com/theguardianofthebed/Time-Capsule/pull/55) · [Spotify PR #56](https://github.com/theguardianofthebed/Time-Capsule/pull/56)
