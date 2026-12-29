# Walkie Talkie

A native Android push-to-talk project focused on internet-free local communication.

## Current foundation
- Native Kotlin Android app (minimum Android 6.0 / API 23).
- Host a TCP voice room on a phone connected to Wi-Fi or running a hotspot.
- Join the host using its local IP address.
- Hold-to-talk audio using 16 kHz mono PCM.
- Host relays incoming audio to other connected room members.
- Configured room limit: 50 devices including host (a target limit, not a proven 50-device performance guarantee).

## Try it
1. Install the app on two or more Android phones.
2. Connect all phones to the same Wi-Fi network, or connect clients to the host phone's hotspot.
3. On the host, tap **Start a Channel** and note the host IP shown in the app.
4. On each client, enter that IP address and tap **Join Channel**.
5. Hold **Hold to Transmit** to speak.

The app currently uses a manual host IP. Automatic discovery, private calls, speaker queue/floor control, Wi-Fi Direct and mesh routing are not implemented yet.

## Development plan
See [DEVELOPMENT_ROADMAP.md](docs/DEVELOPMENT_ROADMAP.md) for the 12-phase implementation checklist and verification policy.

## Network limits
Local Wi-Fi/hotspot communication does not require mobile data or internet access. All participants must be on a reachable local network. The current design is a host-and-spoke relay. Extending communication through multiple phones requires a separate mesh-routing protocol and compatible radio/network behavior; it is not unlimited range and cannot be assumed to work through every Android hotspot.

## Build
Open the project in Android Studio with JDK 17 and Android SDK 35, or build with Gradle:
`gradle :app:assembleDebug`.
