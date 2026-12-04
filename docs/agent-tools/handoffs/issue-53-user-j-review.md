# Issue #53 · User J review handoff

[Issue #53](https://github.com/theguardianofthebed/Time-Capsule/issues/53) · [PR #56](https://github.com/theguardianofthebed/Time-Capsule/pull/56)

User J owns the 4 December 2026 correction pass. The reviewed main baseline `6136fba` includes
the #51 navigation/recovery and #54 camera changes. Issue #53 defines the optional track feature.
Existing publication, offline re-view and isolation requirements apply through ARC-02, ARC-04,
ARC-06, DD-14, DD-18, AC-09 and AC-12.

- The data work moved track fields to the protected document, aligned publication/recovery with
  the reader, and retained song information with already-verified recipient letters. Older
  no-song drafts and letters keep their existing paths.
- The UI work guards the asynchronous lookup against a changed draft or account. It preserves
  a chosen song across screen recreation and camera saves, blocks Continue while a lookup is
  pending, and clears stale links and artwork from the detail view. The Spotify input also exposes
  a localized accessibility hint, and song labels and descriptions use string resources.
- The backend verifies a Firebase ID token, validates a canonical Spotify track link and the
  returned metadata, and only allows a validated track in the protected document.

## Verification

- Backend — all 48 Firestore/Storage emulator tests and six Spotify handler tests passed. Functions lint passed. The exported HTTP handler returned 401 for a signed-out request and reached URL validation with a Firebase Auth emulator ID token.
- Android — all 17 Spotify view bindings and referenced strings were checked against the XML layouts. Tests were added for stale responses, rotation/rebinding, optional sends, protected publication and offline retention.
- Android — `:app:assembleDebug` passed. `:app:testDebugUnitTest` passed 551 tests across 50 suites with zero skips or failures. `:app:lintDebug` reported 0 errors and 170 warnings. Environment: JDK 25, Gradle 9.6.0, Android SDK 37.

## Device evidence still needed

Use two test accounts and sender/recipient Android sessions. With the local emulators, use
the project’s existing setup and forward the Functions port on a USB-connected physical device
with `adb reverse tcp:5001 tcp:5001`. For a credentialed lookup configure the backend’s
Spotify variables privately. Verify invalid lookup, then successful correction or a no-song send.
Rotate during lookup and use the system camera once. Confirm that the locked recipient cannot
see the song, an authorized open shows the title and artists, and offline re-view retains them.
Tap the song with Spotify or a browser available and verify the destination. Old shared test
records written by the pre-fix branch may still contain a track in metadata. The corrected
writer and rules apply to new publications. No existing remote records were modified here.
Gemini and a teammate still need to review the final PR.
