# TIME reminder device verification

Use an approved test project with Auth, Firestore, Storage and FCM configured for
the Android package. Keep its Android configuration in `app/src/debug/google-services.json`.
Build with `bash ./gradlew -PenableCloudPush=true :app:assembleDebug`.
This opt-in build uses the configured cloud services. The usual Debug build uses local emulators.

Deploy the Firestore rules, index and the scheduled function together to the approved project.
Check project permissions and Cloud Scheduler billing before deployment. The function uses
Firebase Admin's runtime identity. Keep server credentials out of the app.

On a test phone, sign in, allow notifications, and leave the app in the background.
Publish a TIME capsule with a near-future due time. Verify generic alert display, ordinary
authenticated app entry on tap, duplicate suppression, and cancellation on logout.
Check Android 13 permission denial and account switching where possible.

The local binding rotates on process recreation. Delivery to a cold process may be dropped
until the user opens the app and registration is refreshed. The server skips registrations
that have not refreshed for 24 hours. A delivery acceptance record does not prove device display.
