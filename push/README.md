# TIME reminder device verification

Use the Firebase test project approved by the team for this device run. Put its Android
configuration in `app/src/debug/google-services.json`. Supply the approved project ID
independently when building. The build checks the file and the app checks the active Firebase
project before using cloud services. Ordinary debug builds continue to use the emulators.
An explicitly enabled release build applies the same identity check to its own configuration.

```sh
bash ./gradlew -PenableCloudPush=true -PapprovedPushTestProjectId=TEAM_TEST_PROJECT_ID :app:assembleDebug
```

The `reminders` Functions codebase uses the Admin runtime identity. Its due-time query
requires the checked-in Firestore index. The `pushDeliveryReceipts.expiresAt` TTL policy
removes expired send receipts asynchronously. Confirm the target project, permissions,
index readiness and test budget before a cloud run.

Use two test accounts and a TIME capsule due a few minutes ahead. Record Android version,
notification permission, app state, server send acceptance, device receive/display, and
tap behavior separately. Repeat in foreground, background, and after normal process
recreation. For the latter, background the app and use `adb shell am kill com.example.timecapsule`.
A force-stop changes Android delivery behavior and is a separate scenario.

Check that a tap opens the ordinary authenticated entry, a duplicate produces one alert,
and permission denial leaves access unchanged. Test offline sign-out, reconnect, switch to
the other account, and sign back in to the original UID. Earlier bindings must no longer
display. Registration can outlive a day without reopening the app. Each event expires 24
hours after its due time, and a permanently invalid token is retired. Accepted, displayed,
and opened are separate observations.
