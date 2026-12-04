# Issue #49 · User J review handoff

[Issue #49](https://github.com/theguardianofthebed/Time-Capsule/issues/49) · [PR #55](https://github.com/theguardianofthebed/Time-Capsule/pull/55)

User J owns the 4 December 2026 correction pass. The original reminder foundation #48 merged
in #50. The reviewed main baseline `6136fba` also includes native recovery (#51) and system
camera support (#54). This pass concerns the #49 reminder stretch and its interaction with
FR-01, FR-10, NFR-02, ARC-06, DD-09, DD-18 and DD-24.

- The Android registration work stores the installation and confirmed binding in no-backup
  storage. Cold delivery uses the account manager’s ordinary restoration and cleanup path.
  Sign-out queues owner-authenticated unregister, rejects the retired binding locally, and
  persists the token-revocation obligation across offline logout and process restarts.
- The Android cleanup work keeps first-unlock notification invalidation independent of push
  failures. The client prunes old receipts and preserves live duplicate claims at capacity.
- The sender checks a committed metadata/content pair server-side. It limits retries to a
  live event and lease, and discards a permanently rejected token only if the registration has
  not been replaced. Firestore TTL handles expired server receipts.
- Cloud push is opt-in. A separately supplied approved project ID must match both the selected
  build variant’s configuration and the active Firebase app. Ordinary builds keep cloud push disabled.

## Verification

- Backend — 53 passing checks. The seven dispatcher cases cover leases, stale binding snapshots, permanent token rejection and retries. Firestore/Storage emulator and wire-format suites add 46. A separate Admin SDK test verified that an orphaned document cannot send and a committed pair is sent only once to the recording sender.
- Android — 37 targeted JVM tests passed for registration, reminder handling and sign-out ordering. Fourteen Gradle gate checks covered debug and release configuration, missing and mismatched projects, variant precedence, and configuration-cache reuse.
- Android — `:app:assembleDebug` passed. `:app:testDebugUnitTest` passed 552 tests across 52 suites with zero skips or failures. `:app:lintDebug` reported 0 errors and 171 warnings. Environment: JDK 25, Gradle 9.6.0, Android SDK 37.

## Device evidence still needed

Use [the reminder device procedure](../../../push/README.md). Record receive, display and tap
separately in foreground, background and a normally recreated process. Exercise offline logout,
account switch, denied notification permission, and the mandatory foreground unlock flow.
Real FCM transport, billing and deployed TTL/index behavior were outside this run. The scheduler
continues to enumerate eligible due capsules during its 24-hour retry window, so verify the
expected Firestore read volume before a production rollout. Gemini and a teammate still need
to review the final PR.
