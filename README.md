# WinterLink

A nearby chat for two travellers when winter fog delays their trip and data is unavailable. Built by Team SnowStack for [Winter Hacks](https://www.wemakedevs.org/aws/winter).

## Day 1 • Offline prototype

Two nearby Android phones can discover each other, compare pairing codes and exchange short text through Google Nearby Connections. Both phones must accept the connection. A receipt means the receiving app processed a message. It does not mean the other person read it.

**One phone available?** Choose **Try a practice chat**. This switches between two in-memory riders on one device and exercises the same message and receipt logic. No radio connection is made in practice mode.

Messages exist only for the session. Leaving the conversation, a disconnect or a process restart clears the session. Keep the app in the foreground on both phones. There is no remote delivery, long-range mesh, location tracking or emergency service. Persistence and AWS synchronization are planned for subsequent stages.

## Build and run

1. Install Android Studio with Android SDK Platform 36, Build Tools 36.0.0 and Platform Tools. Use Android 8.0+ devices with Google Play services for Nearby.
2. Open the **`android`** directory in Android Studio. Select the bundled JDK and allow Gradle sync to finish while online.
3. Choose a test device and press Run. For another device, install the same APK on it or select it and run again.

Windows PowerShell from the repository root, with Android SDK configured locally and a compatible JDK (tested build toolchain uses JDK 25):

```powershell
Set-Location android
.\gradlew.bat testDebugUnitTest assembleDebug lintDebug
```

On macOS or Linux use `./gradlew`. The debug APK is generated at `android/app/build/outputs/apk/debug/app-debug.apk`. Keep device keys, local SDK paths, build outputs and credentials out of Git.

## Test the demo

| Scenario | Steps | Expected result |
| --- | --- | --- |
| One phone | Open practice, tap **Use a sample message**, **Send**, **Switch to B**, reply and switch back | A and B see one copy of each message with simulated receipts |
| Two phones | Turn off mobile data, disconnect from internet Wi-Fi but keep Bluetooth and Wi-Fi radios enabled. On A choose **Host**, on B choose **Join**, allow nearby access, select Rider A | The same pairing code appears on both devices |
| Consent | Check the codes together. Reject a mismatch. On a fresh attempt confirm both if they match | Rejection ends pairing. Confirmation opens the chat |
| Delivery | Send a short check-in, then reply from B | Both sides see the messages. The sender sees a receipt after the other app acknowledges |
| Retry | If the receipt is missing, tap **Retry** while still connected | The original ID is reused, so an identical copy is acknowledged without creating another row |

If discovery fails, check Google Play services, Bluetooth, Wi-Fi and nearby permissions. Older versions of Android may need location permission and location services for discovery. This app does not collect coordinates. End both sessions and retry. Use fictional messages during testing.

## Where to read the code

All main Kotlin files live in [the app package](android/app/src/main/java/org/snowstack/winterlink).

- **MainActivity** renders Compose screens, requests permissions and lets users accept or decline pairing.
- **NearbyLink** manages advertising, discovery, authentication, transfer callbacks and disconnects.
- **TripViewModel** connects the screen to the radio or a separate practice partner.
- **MessageLog** validates a six-field JSON payload, assigns a UUID, tracks receipts and filters replays. [JVM tests](android/app/src/test/java/org/snowstack/winterlink/MessageLogTest.kt) cover both directions, Unicode, duplicate delivery and invalid input.

## Credits

We used OpenAI Codex for planning, implementation assistance, artwork and testing. This project uses [Google Nearby Connections](https://developers.google.com/nearby/connections/overview), [AndroidX and Jetpack Compose](https://developer.android.com/compose), [Kotlin](https://kotlinlang.org/), the [Gradle wrapper](https://gradle.org/), [JUnit](https://junit.org/junit4/) and [JSON-java](https://github.com/stleary/JSON-java) for JVM tests. Third-party components remain subject to their respective licences and terms.
