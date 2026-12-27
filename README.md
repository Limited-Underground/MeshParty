# MeshParty by Limited Underground

MeshParty is a standalone Android app for one Meshtastic radio and one MeshCore radio. It uses two independent Bluetooth LE connections and shows messages from both in one inbox. Each send button has its own channel or direct-message destination.

MeshParty is an independent alternative for using both networks from one screen, not affiliated with or endorsed by the Meshtastic project or MeshCore (see [Trademarks](#trademarks)). It is not intended to replace the official MeshCore or Meshtastic apps. I encourage you to use both official apps. [MeshCore Android app](https://play.google.com/store/apps/details?id=com.liamcottle.meshcore.android) · [Meshtastic downloads](https://meshtastic.org/downloads/#apps)

What changed in each version: [CHANGELOG.md](CHANGELOG.md). Released versions: [GitHub releases](https://github.com/Limited-Underground/MeshParty/releases).

## Try the debug build

1. Use a phone with Android 12 or newer, a Bluetooth-enabled Meshtastic radio, and a radio running MeshCore Bluetooth Companion firmware.
2. In **Radios**, choose each radio separately and grant **Nearby devices** access when Android asks. Wait for both status indicators to read **Connected**.
3. A new Meshtastic radio has no region and does not transmit until one is set. On the Meshtastic card in **Radios**, tap **Set up radio**, choose your region (MeshParty never picks one for you), and optionally change the modem preset and the radio's long and short names. MeshParty reads the settings back to confirm them; the radio may restart and reconnect while it does.
4. In **Messages**, choose a destination beside each send button. Type a message and tap the button for the network you want. With a destination chosen on both networks, **Send to both** sends it once on each. The **Reply** action selects the corresponding destination for an incoming message. **Quick replies** beside the message box puts one of your saved short messages in the box; **Edit list** there, or Settings, changes the list.
   - **Favourites** in either destination list or **Settings › Display and inbox** lets you mark channels and direct contacts. They appear first with a star. Tap **Favourites** in Messages to see only their messages, or set it as your default inbox.
   - **Conversations** lists chats and their unread counts. Open one to read it and clear its count. **Back to inbox** returns to the feed. Reading the combined feed or choosing a send destination leaves counts alone. The Messages tab shows the total across both networks, excluding muted channels.
   - Favourites and unread counts stay on your phone across restarts. Android backup excludes both. Existing messages start as read when you upgrade. Nothing changes on the radios.
5. On a connected radio's card in **Radios**, **Share a channel** shows a QR code and link for one of its named channels. **Join a channel** scans a Meshtastic or MeshCore channel code with the camera, or takes a pasted link, and adds that channel to a free slot after you confirm. Nothing else on the radio changes. Channel links opened from the phone's camera app or another app go to the same window. **Create a channel** asks for a name, makes a random key and adds the channel to a free slot after you confirm, then offers its QR code to share. **Leave a channel** removes a channel you pick after you confirm; the primary channel always stays, and the other channels keep their slots.
   **Share my contact** shows your own radio as a contact QR code and link, and **Add a contact** scans or takes someone else's, then adds them to your radio after you confirm.
6. In **Settings**, choose the language (English, Spanish, Italian, French, German, Croatian, Serbian in Latin or Cyrillic, Russian or Ukrainian; the translations are unreviewed drafts, see [docs/LANGUAGES.md](docs/LANGUAGES.md)), the theme, default inbox, message alerts, Bluetooth reconnect, and optional channel-send confirmation. On Android 13 and newer, Android notification permission is required for message alerts.

## Build locally

Use JDK 17 and an Android SDK with Platform 36 installed. Set `ANDROID_HOME` to the SDK directory or set `sdk.dir` in an untracked `local.properties`.

~~~sh
./gradlew :app:assembleDebug :app:lintDebug
~~~

On Windows, run `.\gradlew.bat :app:assembleDebug :app:lintDebug` in PowerShell. The debug APK is written to `app/build/outputs/apk/debug/` by default. To keep generated output outside the source tree, pass `--project-cache-dir` and `-PmeshPartyBuildRoot` with paths on your workstation.

To build offline, run the build once online with the Gradle home you will use, so it downloads the Android Gradle Plugin (8.10.1) and the other dependencies. After that, `--offline` works from that Gradle home. A different or empty Gradle home needs one online build again. To keep the cache on another drive, set `GRADLE_USER_HOME` before each build:

~~~powershell
$env:GRADLE_USER_HOME = 'D:\gradle-home'
$env:ANDROID_HOME = 'D:\android-sdk'
.\gradlew.bat --offline :app:assembleDebug :app:lintDebug
~~~

The SDK under `ANDROID_HOME` must hold Platform 36 and the build tools; Gradle cannot download them while offline.

`./gradlew :app:testDebugUnitTest` runs the language layout check (Robolectric; the first run downloads Android runtime files). The plain-Java checks in `tests/host` compile with `javac -encoding UTF-8` against the debug classes and `android.jar`.

A release build (`:app:bundleRelease`, `:app:assembleRelease`, `:app:lintRelease`, `:app:testReleaseUnitTest`) needs the reporting service address, `-PmeshPartyReportUrl=https://<host>/v1/reports`, and stops without it: the app would otherwise ship with abuse reports and direct feedback unavailable. Debug builds may leave it out.

For Google Play testing, see [Google Play internal testing](docs/PLAY-INTERNAL-TESTING.md). For local reporting tests or to configure your own reporting service, see [report-service/README.md](report-service/README.md).

## Licence

MeshParty is free software under the [GNU General Public License version 3](LICENSE) (GPL-3.0), from version 0.2.6. Releases up to and including 0.2.5 were published under the Apache License 2.0. See [NOTICE](NOTICE) for the copyright notice and third-party licences.

The Meshtastic and MeshCore support is MeshParty's own code: it reads and writes the radios' Bluetooth formats directly and copies no Meshtastic `.proto` files or MeshCore source.

## Trademarks

Meshtastic® is a registered trademark of Meshtastic LLC. Meshtastic software components are released under various licenses, see GitHub for details. No warranty is provided - use at your own risk.

MeshParty is an independent app, not affiliated with or endorsed by the Meshtastic project or MeshCore.

Public contact [admin@limitedunderground.com](mailto:admin@limitedunderground.com).
