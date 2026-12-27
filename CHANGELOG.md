# Changelog

Changes to the MeshParty Android app, newest first. Each version that reaches Google Play also gets a [GitHub release](https://github.com/Limited-Underground/MeshParty/releases) tagged on the commit it was built from.

## 0.3.0 (version code 22), in progress

- Send to both networks at once: with a destination chosen on Meshtastic and on MeshCore, **Send to both** appears between the two send buttons and sends the message once on each. Both networks are checked first, so a message that is too long for one of them is sent on neither. If one radio still fails, MeshParty says which network took the message and keeps the text. A message sent to both shows as one card, with a delivery line and its own **Resend** for each network.
- Reconnecting: after five quick tries MeshParty now waits for the radio, for as long as it takes, and connects again when it is back in reach. Before, it gave up after about half a minute (I-450). The Radios screen shows "Waiting for radio…"; **Disconnect** or the "Reconnect after a connection drops" setting ends the waiting. With the screen off it waits this way from the start, because quick tries do not run while the phone sleeps. If the radio answers but its session cannot start, or its pairing was removed, MeshParty stops after five tries.
- Switching the phone's Bluetooth off shows on the radio card at once, instead of a connection that is no longer there, and MeshParty reconnects when Bluetooth is on again (I-560).
- Changing the app language or appearance with no radio connected keeps the radio's name and last notice on the Radios screen (I-561).

## 0.2.10 (version code 21), 2026-12-27

- Route check: tap a node on the Radios screen, or choose **Route to sender** in a message's actions, to see the way to it. On Meshtastic, **Check route** asks the mesh (a traceroute) and lists each radio on the way there and back with its signal. MeshParty sends this one small request only when you tap the button, with at least 30 seconds between requests and your radio's own hop limit. On MeshCore the window shows how many repeaters are on the route your radio keeps, and nothing is sent.
- MeshCore: contacts whose route uses longer path entries (newer firmware) show their hop count too, instead of none.
- More room for messages: the Messages filters (All, Meshtastic, MeshCore, Favourites, Conversations) sit in one row that scrolls sideways, the radio status is one line under the title, and the filters hide while you type.
- After a change of app language, the last status line on a radio card (for example "Meshtastic reported an acknowledgement.") shows in the new language too, instead of the one it arrived in (I-451).
- The Cancel and OK buttons in MeshParty's windows follow the app language. On some phones they stayed in the phone's language (I-449).

## 0.2.9 (version code 20), 2026-12-21

- Mark channels and direct contacts as favourites on Meshtastic and MeshCore. Favourites come first when choosing a destination. The Favourites filter in Messages shows just their messages.
- Open Conversations in Messages to see unread counts and pick a conversation to read. The Messages tab shows the total, leaving out muted channels.
- Favourites and unread counts stay on the phone across restarts and are excluded from Android backup. Nothing changes on the radios.
- After a change of app language, the names of MeshParty's notification categories in Android's settings follow the new language straight away (the categories are renamed, so their settings are kept). On Android 12, the two messages that refuse a send (chat rules not accepted, destination blocked) also follow the new language without a restart (I-387).
- MeshCore: a channel mute is kept with the channel that was muted (its slot and name). Before, if another app put a different channel in the same slot, the new channel was muted too and its messages were hidden (I-356).

## 0.2.8 (version code 19), 2026-12-14

- Quick replies: short messages you save once and use again. **Quick replies** beside the message box lists them; picking one puts it in the message box, after anything already typed. You then send it with the Send button of the network you want, like any typed message. Picking a reply sends nothing.
- **Edit list** in that window, or **Quick replies** in Settings › Sending, adds, changes and deletes replies. MeshParty starts with six in your language (Yes, No, On my way, Running late, All OK here, Where are you?) until you change the list. You can keep up to 12, each up to 120 UTF-8 bytes, so any of them fits any destination on both networks.
- Quick replies are kept with the app's settings on your phone and, like the other settings, are left out of Android backup. Nothing changes on the radios.

## 0.2.7 (version code 18), 2026-12-14

- Create a channel and leave a channel, on Meshtastic and MeshCore (D-244). **Create a channel** on a connected radio's card asks for a name, makes a random key on the phone (Meshtastic: 32 bytes, AES-256; MeshCore: a 16-byte secret) and, after you confirm, adds the channel to the first free channel slot with the same write and read-back as joining by code. Once the radio has it, MeshParty offers its QR code to share. **Leave a channel** lists the channels you can remove and removes the one you pick after you confirm: Meshtastic writes that slot as disabled (set_channel, no restart), MeshCore writes it with an empty name and secret (CMD_SET_CHANNEL), and MeshParty reads the slot back. The primary channel (Meshtastic's primary, MeshCore slot 0) is never offered, and the other channels keep their slots. Nothing else on the radio changes.
- Names are checked before anything is sent: not empty, at most 11 bytes on Meshtastic and 31 on MeshCore, not already used on the radio, and on MeshCore not starting with # (those are public hashtag channels whose key comes from the name).
- MeshCore: before adding or removing a channel, MeshParty reads that channel slot from the radio again and stops, with nothing written, if it changed since the channels were last read (for example, another app added or replaced a channel there). Meshtastic already worked this way.
- A muted MeshCore channel stays muted until the radio confirms the channel was removed. Before, the mute was dropped as soon as the removal was sent, even if the radio then refused it.
- After a reconnect, the three-minute delivery timer of an earlier message could mark a newer message Not delivered. Each timer now settles only its own message.
- A release build stops unless it is given the reporting service address (`-PmeshPartyReportUrl`), so a build cannot ship with abuse reports and direct feedback unavailable.

## 0.2.6 (version code 17), 2026-12-04

Code 16 went to the internal test track on 2026-12-04; its scanner did not read codes on a Galaxy Note20 (I-226), so 0.2.6 ships as code 17.

- Contact QR codes, on Meshtastic and MeshCore. **Share my contact** on a connected radio's card shows a QR code and link for your own radio (its name and public key; nothing secret). **Add a contact** scans a contact code with the camera or takes a pasted link; MeshParty shows who it will add and adds them to the radio after you confirm. Nothing else on the radio changes. Contact links opened from the phone's camera app or another app (`meshcore://contact/add…`, `https://meshtastic.org/v/…`) open the same window.
- Formats are the networks' own: MeshCore `meshcore://contact/add?name=…&public_key=…&type=…`, added with the companion command that adds a contact (no route yet, so the radio floods until it learns one); Meshtastic `https://meshtastic.org/v/#…` (a SharedContact, as the Meshtastic app shares it), added with the radio's add-contact admin message. Codes are checked strictly: a wrong key length, an empty or too long name, an unknown contact type or a bad node number is refused with a message. MeshParty never replaces a key the radio already has for a node, and does not mark scanned keys as verified.
- The in-app privacy policy explains contact codes.
- MeshParty is now licensed under the GNU General Public License version 3 (GPL-3.0). Releases up to 0.2.5 were Apache License 2.0.
- Settings › About MeshParty and the privacy policy show the Meshtastic trademark statement and that MeshParty is not affiliated with or endorsed by the Meshtastic project or MeshCore.
- Faster, steadier QR scanning on phones whose camera image is noisy in dim light (I-187, I-226). The camera keeps focusing continuously and measures light on the centre of the picture, where the code is; the whole width of the picture is searched, so a large code fits; and each picture is also read at half size, which averages out sensor noise. The scan screen logs one line when it closes (pictures tried, reads, average time; never the code's content).

## 0.2.5 (version code 15), 2026-12-02, internal test only

Signed and checked on phones on the internal test track. It was not sent to the closed test because the QR scan was slow on a Galaxy Note20; its features reached testers with 0.2.6.

- Channel QR codes, on Meshtastic and MeshCore. **Share a channel** on a connected radio's card shows a QR code for one of its named channels, with **Share link** to send the link. **Join a channel** scans a code with the camera or takes a pasted link; MeshParty shows what it will add and adds it to a free channel slot after you confirm, then reads it back from the radio. Nothing else on the radio changes. Links from the phone's camera app or another app (`meshcore://channel/add…`, `https://meshtastic.org/e/…`) open the same window.
- Meshtastic links use the Meshtastic app's own "add" format (`?add=true`, no LoRa settings), so scanning one never replaces channels or retunes a radio. A channel joined from a code shares no position, as in the Meshtastic app. If a code does carry LoRa settings that differ from your radio's, MeshParty says so before adding.
- The camera is used only while the scan screen is open, and images stay on the phone. QR codes are drawn and read with the open-source ZXing library (core 3.5.3, zxing-android-embedded 4.3.0), with no Google Play services.
- The in-app privacy policy is written in the first person and has a new section on channel codes and the camera.

## 0.2.4 (version code 14), 2026-11-30

- Radio status under each connected radio on the Radios screen. Meshtastic: battery percent (or External power), voltage, uptime, channel use and airtime, from the radio's own device metrics at connect and its telemetry after that. MeshCore: battery voltage and storage used, asked at connect and every 5 minutes (older firmware that does not answer is no longer asked).

## 0.2.3 (version code 13), 2026-11-28

- Each message you send shows how far it got: Sending…, Sent, Delivered ✓ or Not delivered. Direct messages reach Delivered when the recipient confirms (Meshtastic routing acknowledgement, MeshCore send confirmation); a channel message is Sent once the radio took it. A message with no confirmation after 3 minutes, or still waiting when the radio disconnects, shows Not delivered.
- **Resend** on a message that was not delivered sends it again to the same destination; the new copy replaces the old one.

## 0.2.2 (version code 12), 2026-11-28

- Nodes list on the Radios screen, under each connected radio: every node the radio heard (Meshtastic) or keeps as a contact (MeshCore), most recently heard first. Each row shows the name, ID, hops (or Direct), signal (SNR, Meshtastic only) and when it was last heard; MeshCore rows also show the type (companion, repeater, room server, sensor). The first 8 show, with Show all for the rest.

## 0.2.1 (version code 11), 2026-11-28

- The chat rules open in a window when the app starts. They must be accepted once before using MeshParty; Close app leaves without accepting. The "Review chat rules to write a message" button in the message box is gone.
- After the rules are accepted, MeshParty asks once for Android notification permission, so message alerts work right away.
- When Android notifications are blocked, the alert switches in Settings show off and greyed out, with a note and the Allow button.
- Radio status words (Connected, Offline, Reconnecting…) follow a language change at once.
- A What's new window lists the changes in the current version series, newest first. It opens once after an update and from Settings › About MeshParty.

## 0.2.0 (version code 10), 2026-11-28

- MeshCore radio setup: pick your region's preset (USA / Canada, EU / UK, Australia, New Zealand), name your radio and announce it nearby or across the mesh.
- Ten languages: English, Español, Italiano, Français, Deutsch, Hrvatski, Srpski, Српски, Русский and Українська, in Settings › Language. The translations are first drafts.

## 0.1.8 (version code 9), 2026-11-25

- First-time Meshtastic radio setup: region, modem preset, long and short name, with a warning when the region is outside the radio's band.
- The app version shows in Settings, and the radio settings are explained more clearly.

## 0.1.7 (version code 8)

- Send feedback goes straight to Limited Underground over HTTPS and shows a receipt; the email draft stays as an option.

## 0.1.6 (version code 7), 2026-11-20

- Send feedback from the app as an email draft.
- Radio picker device details follow the phone's language.

## 0.1.5 (version code 6), 2026-11-20

- First public source: one Android inbox for a Meshtastic radio and a MeshCore radio.
