# Walkie Talkie

A native Android push-to-talk project focused on internet-free local communication.

## Current foundation

- Native Kotlin Android app (minimum Android 6.0 / API 23).
- Host a TCP voice room on a phone connected to Wi-Fi or running a hotspot.
- Join the host using its local IP address.
- Hold-to-talk audio using 16 kHz mono PCM.
- Host relays incoming audio to other connected room members.

## Try it

1. Install the app on two or more Android phones.
2. Connect all phones to the same Wi-Fi network, or connect clients to the host phone's hotspot.
3. On the host, tap **Start a Channel**.
4. On each client, enter the host's local IP address (commonly `192.168.43.1` on some Android hotspots) and tap **Join Channel**.
5. Hold **Hold to Transmit** to speak.

The hotspot IP differs by phone/manufacturer. This first LAN build does not yet perform automatic peer discovery.

## Roadmap

1. **LAN MVP:** reliable room protocol, device discovery, room membership, audio focus and lifecycle handling.
2. **Wi-Fi Direct:** discover and connect nearby devices without a router/hotspot where supported.
3. **Mesh relay:** authenticated multi-hop forwarding with hop limits, duplicate suppression, route expiry and loop prevention.
4. **Private calls:** one-to-one sessions, invitations and busy state.
5. **Groups:** channels, moderators, floor control, speaker queue and emergency priority.
6. **Quality:** Opus codec, jitter buffer, echo/noise handling, adaptive bitrate and reconnect.
7. **Security:** per-room identity, pairing, encrypted transport and replay protection.
8. **Polish:** premium UI, accessibility, localization, diagnostics and Android background operation.

## Important network limits

Local Wi-Fi/hotspot communication does not require mobile data or internet access. All participants must be on a reachable local network. A normal hotspot is usually a star topology: clients can reach the host, but may not be able to reach one another directly. The host relay can distribute audio within that room. Extending communication through multiple phones requires a separate mesh-routing protocol and compatible radio/network behavior; it is not unlimited range and cannot be assumed to work through every Android hotspot.

## Build

Open the project in Android Studio with JDK 17 and Android SDK 35, or build with Gradle:
`gradle :app:assembleDebug`.
