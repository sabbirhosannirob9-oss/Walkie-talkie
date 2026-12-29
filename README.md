# Walkie Talkie

Native Kotlin Android app for internet-free voice communication over a reachable local Wi-Fi/hotspot network.

## Branding
- Original Walkie Talkie brand icon is maintained as `app/src/main/assets/walkie_icon.svg` and rendered natively through an Android Vector Drawable for the launcher and main screen.

## Current features in the code
- Host a local TCP voice channel.
- Discover channels using LAN UDP broadcast, where the access point permits it.
- Join by tapping a discovered channel or entering the host IP manually.
- Host-authoritative member roster and room name handshake.
- Random 128-bit channel invite codes, domain-separated HMAC-SHA256 challenge-response pairing, per-connection AES-GCM audio and control-message encryption, packet-type authentication and monotonic anti-replay counters.
- Hold-to-talk floor control: the host grants the speaking turn to one participant at a time.
- Private one-to-one full-duplex voice calls between selected room members, routed by the host; calls require acceptance and can be ended by either side.
- Platform echo cancellation and noise suppression are enabled for private calls when supported by the Android device.
- Host relays accepted voice frames to connected room members.
- Negotiated 16 kHz mono Opus VOIP audio at a 24 kbps target for group and private calls, with PCM fallback when a peer cannot initialize Opus.
- AudioRecord input is accumulated into exact 40 ms frames before encoding; bounded PCM playback queue separates socket receive work from audio output writes.
- An Android microphone foreground service owns an active voice node so a connected room can continue while the app UI is backgrounded or the screen is off; Android displays an ongoing low-importance notification.
- Reopening the app reattaches the UI callbacks to the service-owned voice node rather than creating a second connection.
- Initial Wi-Fi Direct support: create a P2P group, discover nearby P2P devices, select a peer, and connect the existing TCP voice room through the group-owner address.
- Configured room admission cap: 50 devices including host. This is not a measured performance guarantee.
- Channel discovery visibility can be switched between Public (LAN broadcast) and Private (broadcast disabled); Private mode still requires the invite code and does not implement host approval.
- Members can assign local nicknames to other roster entries; aliases are saved on that phone only. Each joining member can separately choose whether their own display name is shared or shown as `Private member`.

## Quick test
1. Install the same app build on at least two Android phones.
2. Connect them to the same Wi-Fi or connect the client phone to the host phone's hotspot.
3. On the host, tap **Start a Channel**.
4. On the client, tap **Find Nearby Channels** and select the host room. If discovery is blocked by the network, enter the host IP and use **Join by IP**.
5. Hold **Hold to Transmit**. The host controls the speaking turn; another participant must wait until the current speaker releases it.

## Important limitations
- An encrypted TCP mesh overlay now runs on each joined phone (port 47892). Add a neighbor by its reachable local IP at TCP port 47892; each node can forward authenticated broadcast packets up to 8 hops with duplicate suppression. Use **JOIN THROUGH MESH · INVITE CODE** for a participant that cannot connect directly to the host. Mesh audio and PTT floor requests are relayed over the overlay. A mesh-only participant can join using only the invite code, then connect to any nearby peer; the original channel host remains the single floor arbiter. Every phone must be on the same reachable local IP network and have at least one peer link. This does not bypass Wi-Fi client isolation or create a Wi-Fi Direct multi-hop radio.
- UDP discovery depends on hotspot/router broadcast behavior and may not work when client isolation is enabled.
- Voice transport uses negotiated Opus packets when both ends support the codec, otherwise it falls back to raw 16 kHz mono PCM over TCP. A bounded playback queue limits latency buildup, but adaptive jitter handling, packet-loss recovery and real-device audio tuning are still needed.
- Floor control is a basic first-come grant. There is no queue or priority system.
- Private calls are limited to members of the same local room. Voice payloads and room control messages/metadata are AES-GCM protected on each member-to-host connection; the host decrypts and re-encrypts frames to route them, so this is not end-to-end encryption against the host. Packet type and frame size remain visible to the local network. Duplicate display names are automatically disambiguated in the room roster. Android echo/noise effects are device-dependent.
- The host displays a random 128-bit invite code. Long-press the host status panel to copy it; every joining phone must enter it. Share it privately and regenerate the room to revoke access. Do not share the code publicly.
- The 50-member cap only limits admission in code. Reliable voice for 50 phones has not been tested.
- All participants must use the same compatible app protocol version. A mismatched client is rejected with an update message during the room handshake.
- Background operation is subject to Android and device-vendor process/battery policies. Force-stop, microphone permission revocation, or system restrictions can still stop the session. Nearby-room UDP discovery currently belongs to the UI lifecycle; use the host IP if discovery is unavailable in background.

## Roadmap
See [docs/DEVELOPMENT_ROADMAP.md](docs/DEVELOPMENT_ROADMAP.md).

## Build
Use JDK 17 and Android SDK 35:
`gradle :app:assembleDebug`

GitHub Actions builds the debug APK and uploads it as the `walkie-talkie-debug` artifact when the workflow runs.
