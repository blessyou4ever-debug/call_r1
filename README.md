# CallNote 3.6 Gemini review

This test build is based on the working CallNote 3.5 line. Its debug application ID is
`com.example.callscheduler.review` so it installs next to, not over, an existing installation.
No production release is part of this change.

- Audio and text analysis use the Gemini API only. The default Android speech recognizer
  is no longer used and microphone permission is not requested. Cloud errors stay visible
  and can be retried. The audio and transcript are sent to Gemini for analysis.
- Save a Gemini API key, select a folder if needed, and explicitly enable the automatic
  monitor. Opting out stops background monitoring and cancels queued automatic jobs.
- After a normal reboot and unlock, a previously enabled monitor attempts to start.
  Android can restrict boot launches; when it is known to be blocked or the request fails,
  the app offers a notification if notifications are allowed. Opening the app also attempts
  to restore an enabled monitor. Force-stopped apps may not receive boot broadcasts.
- The API key is encrypted using Android Keystore. New settings exports omit it. Old
  separately exported/automatically generated plaintext backup files are **not** modified
  or deleted by this build and must not be shared.
- Calendar events without a valid start are not inserted and opening the Android calendar
  editor does not mark the event as confirmed. The app cannot tell if another app later saves it.
- This branch does not use the previous production signing key. Changing or removing the
  old key in a branch does not invalidate historical copies. Preserve the installed app
  and its data until you have a separately reviewed production signing/migration plan.

## Test build

JDK 17, Android SDK Platform 34 and Gradle 8.7:

    gradle --no-daemon :app:testDebugUnitTest :app:assembleDebug

GitHub Actions builds a debug-only artifact when pushed to an `apk-review/` branch. The APK
does not require a release key. On a phone, verify opt-in, test a non-sensitive sample
recording, restart and unlock, and check the monitoring indicator before app launch.
Also check that a calendar event with no time is rejected and a calendar draft cancelled
without saving is not listed as confirmed. The debug app has separate settings and history.
