# WinterLink

A nearby chat for two travellers when winter fog delays their trip and data is unavailable. Built by Team SnowStack for [Winter Hacks](https://www.wemakedevs.org/aws/winter).

## Phase 2 • Saved conversations and reconnection

Two nearby Android phones can discover each other, compare pairing codes and exchange short text through Google Nearby Connections. Both phones must accept the connection. A receipt means the receiving app processed a message. It does not mean the other person read it.

**One phone available?** Open **Practice chat** and tap **Pause delivery**. Use the sample message and tap **Queue**. Close and reopen the app, then open **Practice chat** again. Check the queued item, tap **Reconnect** and **Switch to B**. The message should appear once. Practice uses two separate local inboxes and no radios.

**Both phones need version 0.2.0 for a real chat.** After a first successful pairing, use the same Host and Join roles to resume. From **Saved chats**, open a conversation to read or queue messages offline. Home leaves history intact. Clear asks before removing the selected chat and unsent messages on this device. In practice it clears both simulated inboxes.

Keep both apps open while exchanging messages. If the connection drops, discovery restarts for up to 60 seconds. The joining rider must choose the device again and both people must verify the pairing code. If either app was backgrounded or the timer expired, use **Reconnect** in the saved chat on both phones. Unacknowledged messages are retried with the same ID after the device key is checked. A disconnected phone cannot reach a faraway recipient until a transport is available. Cloud sync and multi-hop relaying are not in this build.

### Storage and trust

Room stores text in the app's local database. The app excludes it from Android backups and device transfer. Messages are not encrypted separately at rest, so use fictional test data. The connection code confirms the new pairing. A fresh challenge signed with each installation's Android Keystore key helps avoid sending queued data to a different device. The short suffix shown in Saved chats identifies a device key for convenience. It does not verify a person's identity. Reinstallation or clearing app data can break access to the previous pairing. No custom cryptographic protocol here has been independently audited.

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
| One phone | Pause practice, queue a line, open B before resuming, then reconnect | B sees nothing before reconnection and one message afterward |
| Two phones | Turn off mobile data, disconnect from internet Wi-Fi but keep Bluetooth and Wi-Fi radios enabled. On A choose **Host**, on B choose **Join**, allow nearby access, select Rider A | The same pairing code appears on both devices |
| Consent | Check the codes together. Reject a mismatch. On a fresh attempt confirm both if they match | Rejection ends pairing. Confirmation opens the chat |
| Delivery | Send a short check-in, then reply from B | Both sides see the messages. The sender sees a receipt after the other app acknowledges |
| Lost receipt | If the receipt is missing, let the app retry after 3, 6 and 12 second intervals or tap **Retry** | Repeating the original ID should produce a new receipt without another row |
| Reconnect | Separate the phones, queue on A and bring them together again. Repeat selection and code confirmation | Only the saved peer gets the queued check-in |
| Restart | Reopen both apps and select the saved conversation on each | History survives, even before the next connection |

If discovery fails, check Google Play services, Bluetooth, Wi-Fi and nearby permissions. Older versions of Android may need location permission and location services for discovery. This app does not collect coordinates. End both sessions and retry. Use fictional messages during testing.

## Where to read the code

All main Kotlin files live in [the app package](android/app/src/main/java/org/snowstack/winterlink).

- **MainActivity** renders Compose screens, requests permissions and lets users accept or decline pairing.
- **NearbyLink** manages advertising, discovery, authentication, transfer callbacks and disconnects.
- **TripViewModel** serializes storage, consent, transport callbacks and delivery retries.
- **ChatStorage** and **Mailbox** persist rows in Room before transmission and acknowledgement. [Database tests](android/app/src/test/java/org/snowstack/winterlink/ChatStorageTest.kt) reopen the database and check idempotency. [Practice tests](android/app/src/test/java/org/snowstack/winterlink/PracticeTest.kt) exercise the one-phone flow.
- **PeerProof** checks a fresh, role-bound device challenge after pairing. [JVM tests](android/app/src/test/java/org/snowstack/winterlink/PeerProofTest.kt) cover retries, reordering and invalid controls.
- **[TwoRidersTest](android/app/src/test/java/org/snowstack/winterlink/TwoRidersTest.kt)** connects two app models through simulated radios with test keys. It checks that a returning peer receives its queue once and a different device cannot collect it. This does not exercise real Bluetooth, Wi-Fi or Android Keystore hardware.
- **MessageLog** validates a six-field JSON payload, assigns a UUID, tracks receipts and filters replays. [JVM tests](android/app/src/test/java/org/snowstack/winterlink/MessageLogTest.kt) cover both directions, Unicode, duplicate delivery and invalid input.

## Credits

We used OpenAI Codex for planning, implementation assistance, artwork and testing. This project uses [Google Nearby Connections](https://developers.google.com/nearby/connections/overview), [AndroidX and Jetpack Compose](https://developer.android.com/compose), [Room](https://developer.android.com/jetpack/androidx/releases/room), [Kotlin](https://kotlinlang.org/), [KSP](https://github.com/google/ksp) and the [Gradle wrapper](https://gradle.org/). Tests use [Robolectric](https://robolectric.org/), [JUnit](https://junit.org/junit4/) and [JSON-java](https://github.com/stleary/JSON-java). Third-party components remain subject to their respective licences and terms.
