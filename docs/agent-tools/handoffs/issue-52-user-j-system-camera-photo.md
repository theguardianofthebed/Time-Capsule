# Issue #52 system-camera photo handoff

[Draft PR #54](https://github.com/theguardianofthebed/Time-Capsule/pull/54) continues on `feature/52-system-camera-photo`. User J owns this approved Stretch feature. User G's requested changes are addressed for re-review. The physical-device walkthrough and independent approval are pending.

The third correction session on 30 November 2026 KST started at `2610d8ff69c042369df51f208f4d1311b39cf81c` and used `e14e94a9f4f252c47ccc4e32aae9e0fb6b2c8c08` as the working reference. #22 remains the direct prerequisite through #51 at `9fa1151b3f43ee0f0d9029785102c69faf9728a9`. The existing #23 MVP dependency list is unchanged. Contract references are FR-04, ARC-06/07, DD-04/18/25/27, AC-02/10/13/14 and T-05/31/44.

## Third review

**Tested code revision** [07036095eedbef23b283b51dcbdb8818ba910a28](https://github.com/theguardianofthebed/Time-Capsule/commit/07036095eedbef23b283b51dcbdb8818ba910a28). Its repository tree is `d0e39a93b71121012f3efc170d7604c661f7ef1b`. The follow-up handoff commit changes documentation only.

| Finding | Correction and observed regression |
|---|---|
| The importer accepted a missing provider MIME and a denied stream. URI generation could manufacture an unusable output. | `AndroidPhotoInput.retain` again uses the reference ContentResolver path. `CameraStaging.create` requires FileProvider to resolve the configured root. The normal camera tests attach the manifest provider and verify its URI and JPEG bytes through the real importer. Only the negative tests inject a missing declaration or denied read. On the reviewed code both reads succeeded, and a missing provider returned a launch request. All three are rejected in the corrected code. |
| Revocation and deletion were coupled, and an absent path hid pending revocation from cleanup. | A lease stays in memory until final revocation and unlink both succeed. A failed revoke preserves an existing output. Foreground and account sweeps examine leases even if the directory is gone. The active-lease tests reproduce premature deletion and successful account cleanup despite a pending grant. Repeated failure now retains the durable account marker, and successful retry clears it. Foreground cleanup preserves an unrelated live capture. |
| A finished importer could strand account retirement. | Reader completion is signaled independently of final cleanup. In the bounded regression, a real journal commit is held while account cleanup starts. Failed cleanup previously timed out. It now returns an unavailable result, keeps the marker and succeeds on retry. |
| Explicit cancellation could leave an import current in the same session and draft. | `endCamera` advances the operation token. A per-capture StorageSession handle is invalidated under the same lock that guards original retention and the atomic journal commit. The reviewed importer changed the canceled draft, and a paused journal write crossed its commit boundary after both cancellation and disposal. The corrected tests observe zero candidate commits in those two cases. A late read error also leaves a newer capture busy with its own error state. |
| A disposed model could repaint itself on return from a committed save. | A successful disk commit before disposal belongs to the journal. The retired model exits without repainting or compensating that commit. The regression restores a fresh model before releasing the old save, then verifies both models, the journal, retained bytes and SHA-256. The reviewed model changed its retired UI even though the fresh model had already restored the attachment. |

During the narrow overlap where a replacement has committed and the original model is disposed before its save returns, the retired model also leaves the predecessor's private bytes to account cleanup. This avoids deleting an original on behalf of a model that no longer owns the draft. Ordinary successful replacement continues to release the superseded original.

### Verification on 30 November 2026 KST

Linux x86_64, Temurin 25.0.3 daemon, checked-in Gradle 9.6.0 wrapper, AGP 9.3.0, SDK 37.0, and Robolectric API 35 for the camera cases. Builds used the repository's credential-free debug configuration.

| Command or evidence | Observed result |
|---|---|
| `bash gradlew --no-daemon --max-workers=2 :app:testDebugUnitTest --tests '*SystemCameraPhotoTest' --tests '*Issue21FunctionalCorrectionsTest.camera*' --tests '*CapsuleDraftViewModelTest'` | The identical tests ran in a separate checkout with production at `2610d8f`. 100 ran, 10 failed, 90 passed. After correction all 100 passed. The selection includes 34 camera/storage cases, 3 real Activity/registry cases and 63 draft regressions. |
| `bash gradlew --no-daemon --max-workers=2 :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintDebug` | 505 JVM tests across 48 suites, zero failures, errors or skips. Both APK tasks succeeded. Lint completed with 0 errors and 171 warnings. The JVM test task was also forced to execute again on the exact published code SHA with `:app:testDebugUnitTest --rerun`. |
| `python -B -m unittest discover -s tests -p 'test_*.py'` | 20 passed. |
| `python -B tools/check_readiness.py --validate-manifest` and `python -B tools/check_readiness.py --issue 52 --evidence docs/agent-tools/readiness-evidence-issue52.json` | MANIFEST_VALID and PREFLIGHT_RECORD_VALID on the named feature branch, zero blockers. |
| `git diff --check origin/main...HEAD` | Full feature comparison passed against `9fa1151b3f43ee0f0d9029785102c69faf9728a9`. Two trailing blank lines in the weekly log were removed. No log entry was added or rewritten. |
| `adb devices -l` | No devices listed. Connected instrumentation and physical camera checks remain pending. |

The denied-read and missing-MIME fixtures use a controlled provider only after reading a valid JPEG through the genuine manifest provider. An intermediate missing-MIME fixture lacked Android authority metadata. Correcting the fixture produced the same ten baseline failures and a clean corrected run. The final focused replay also covers failure of a real journal write after valid retention, preservation of the previous attachment, discard and account invalidation.

## Earlier review evidence


### First review

The [first-review handoff](https://github.com/theguardianofthebed/Time-Capsule/blob/e14e94a9f4f252c47ccc4e32aae9e0fb6b2c8c08/docs/agent-tools/handoffs/issue-52-user-j-system-camera-photo.md) contains the full finding-to-test mapping. The following results belong to that session.

Tested application and test sources are published at [243d8d1](https://github.com/theguardianofthebed/Time-Capsule/commit/243d8d1f1d9d76182f64261cb0b03f0afebd9556). The published Git tree `49082464e166d5aab2e161a209ad6a2eaa5b699b` matches the local build checkout `fc5990232dbeca36090e669ee3b9b5252a4be9d2`. The following handoff and manifest updates contain no app or test changes.

The build ran on Linux x86_64 using the checked-in Gradle 9.6.0 wrapper, Temurin 25.0.3 daemon, AGP 9.3.0 and Android SDK 37.0. Camera JVM tests used Robolectric API 35. Debug builds used the repository's credential-free configuration.

| Command or comparison | Observed result |
|---|---|
| `bash gradlew :app:testDebugUnitTest --tests '*SystemCameraPhotoTest' --tests '*cameraRegistryRecreationAndLateCancellation'` on reviewed `d658ea4dd3d6ac59e737eb9e8e6e30a89ad1a623` with regression tests added | 15 ran. Nine failed in the clean replay using the manifest provider. The second preparation returned a URI, draft discard and same-UID session replacement still allowed launch, the output did not exist before launch, duplicate success started two reads, stale cancellation cleared the newer request, two text saves both wrote the second value, failed enumeration was reported as successful, and an import exposed completion before releasing its source. All corresponding cases pass in the final run. |
| `bash gradlew :app:testDebugUnitTest --tests '*disposalBetweenRetainAndAdoptionReleasesOriginalAndStaging'` on the tree of `471337e655596daeb71f23e37c593a358a33abb3` with the test added | 1 ran and failed. The private candidate still existed after disposal. The same case passes in the final run. |
| `bash gradlew --no-daemon --max-workers=2 :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintDebug` | 492 JVM tests across 48 suites. Zero failed, errored or skipped. Both APKs assembled. Lint completed with 0 errors and 171 warnings. This includes the existing gallery, photo-only, publication freeze/retry, locked self-send and account-isolation regressions. |
| `python -m unittest discover -s tests -p 'test_*.py'` | 20 passed. |
| `python tools/check_readiness.py --validate-manifest` and `python tools/check_readiness.py --manifest docs/agent-tools/dependencies.json --issue 52 --evidence docs/agent-tools/readiness-evidence-issue52.json` | MANIFEST_VALID and PREFLIGHT_RECORD_VALID on the named branch. Zero blockers. |
| `git diff --check` and `git diff d658ea4 --check` | Clean for the correction. Checking the entire feature against the #22 merge also reports one trailing blank line in the weekly log introduced by the initial feature commit. The correction session did not edit agent logs. |
| `adb devices -l` | No devices listed. Connected instrumentation did not run. |

Early setup attempts encountered a wrapper network error and concurrent Gradle cache locks. The regression runs used the pinned toolchain after provisioning. A first test harness reused provider roots across isolated application directories. The clean replay explicitly attached the manifest provider for each test. An intermediate full run also exposed a missing JUnit TemporaryFolder rule getter, which has been corrected. Neither setup failure counts as a behavioral reproduction.

### Second review

The [second-review handoff](https://github.com/theguardianofthebed/Time-Capsule/blob/2610d8ff69c042369df51f208f4d1311b39cf81c/docs/agent-tools/handoffs/issue-52-user-j-system-camera-photo.md) reported the following results on the branch. That record did not establish genuine provider routing or the active-lease failure path. Its disposal test resumed the old importer before creating its replacement.

| Command or comparison | Observed result |
|---|---|
| `gradlew :app:testDebugUnitTest --tests '*SystemCameraPhotoTest'` | 23 ran, 23 passed (0 failed). Covers camera preparation, cancellation, stale session rejection, double-tap guard, EXIF orientation, account cleanup, disposal after durable save, and URI revocation failure. |
| `gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintDebug` | 494 JVM tests across 48 suites. Zero failed, errored or skipped. Both APKs assembled cleanly. Lint completed with 0 errors. |
| `python -m unittest discover -s tests -p 'test_*.py'` | 20 passed. |
| `python tools/check_readiness.py --validate-manifest` and `python tools/check_readiness.py --manifest docs/agent-tools/dependencies.json --issue 52 --evidence docs/agent-tools/readiness-evidence-issue52.json` | MANIFEST_VALID and PREFLIGHT_RECORD_VALID on `feature/52-system-camera-photo`. Zero blockers. |
| `git diff --check` | Clean (0 whitespace errors). |
| `adb devices -l` | No physical device attached; connected instrumentation NOT RUN. |

## Remaining work

User J should record the tested SHA, device/API, camera app and backend configuration for real portrait and landscape captures, cancellation and replacement, photo-only and text-plus-photo send, locked self/recipient access, and authorized S-07 viewing. The JVM restart test restores Android's registry bundle into a fresh Activity/ViewModel and leaves an orphan on disk. OS process termination with a real external camera and OEM grant behavior still require device evidence. User G's independent approval is pending.
