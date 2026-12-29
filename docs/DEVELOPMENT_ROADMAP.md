# Walkie-talkie development roadmap

## Product target
- Native Android app; minimum Android 6.0 (API 23).
- Internet-free local voice over reachable Wi-Fi/hotspot, then Wi-Fi Direct.
- Private one-to-one voice sessions and named group channels.
- Configured room limit: 50 devices including host; actual capacity requires real-device load tests.
- Multi-hop mesh is a separate future feature; range is never unlimited.

## Phases
| Phase | Scope | Status |
|---|---|---|
| 1 | Stabilize LAN transport, connection lifecycle, audio resources and room limits | Duplicate member names, private-call disconnect cleanup and bounded client reconnect attempts added; CI/device verification pending |
| 2 | Nearby device discovery and host address discovery | LAN broadcast implemented; device verification pending |
| 3 | Channel identity, join/leave and member roster | Basic implementation added; CI/device verification pending |
| 4 | Push-to-talk floor control: one active speaker | Host-authoritative grant/release added; CI/device verification pending |
| 5 | Private one-to-one voice calls | Host-routed full-duplex signaling/audio added; CI and multi-device tests pending |
| 6 | Opus voice compression, bounded playback queue, echo/noise processing and audio tuning | 16 kHz mono Opus VOIP codec, per-peer negotiation and PCM fallback wired for room/private audio; exact 40 ms capture framing and protocol version check added; codec unit/CI/device quality tests pending |
| 7 | Wi-Fi Direct discovery and peer connections | Initial controller/UI added: create group, discover peers, connect selected peer and route TCP voice through group owner; Android 6–12 discovery now checks that Location services are enabled; CI and multi-device verification pending |
| 8 | Secure multi-hop mesh relay with hop limits and duplicate suppression | Encrypted TCP peer overlay on port 47892, manual neighbor connection, UDP nearby-peer discovery on port 47893, 5-second mesh presence heartbeats and 20-second stale-member expiry, 8-hop broadcast forwarding, duplicate suppression and multi-hop integration test added; PTT requests/grants and audio traverse the mesh overlay; host remains the floor arbiter, while network reachability and real-device validation remain outstanding |
| 9 | Pairing, identity, encrypted sessions and replay protection | 128-bit invite-code challenge-response, domain-separated proof/session keys, per-connection AES-GCM audio/control encryption, authenticated packet types and monotonic anti-replay counters added; device identity verification and end-to-end encryption remain planned |
| 10 | Android foreground service and screen-off/background operation | Microphone foreground service added; Activity can reattach to the service-owned voice node after reopening; CI and physical screen-off tests pending |
| 11 | Premium responsive UI, accessibility and localization | Original SVG brand source plus native VectorDrawable icons added for Wi-Fi Direct, search, host/radio, join, private call, call end and PTT microphone; broader UI/accessibility/localization work planned |
| 12 | Multi-device tests, performance tuning, release build and APK | Planned |

## Latest UI and identity settings
- Channel visibility switch: Public starts LAN room advertising; Private stops advertising. This is discovery privacy only; invite-code authentication remains required and there is no host approval queue yet.
- Local member nicknames are stored in SharedPreferences on the assigning phone and do not propagate to other devices.
- A separate display-name visibility switch controls the name sent when joining another room: Public sends the chosen name; Private sends `Private member`. This is a presentation choice, not anonymity or identity verification.

## Current technical limits
- The base room-control transport remains host-and-spoke TCP with negotiated 16 kHz mono Opus or PCM fallback. The new mesh overlay carries PCM voice frames across directly connected/relaying peers with per-link AES-GCM; the host arbitrates PTT through mesh-relayed control packets; mesh-only join is implemented, but same-LAN reachability, relay stability and device-scale validation remain outstanding. Wi-Fi Direct multi-hop group formation is not supported by this overlay.
- UDP broadcast discovery for rooms (47891) and mesh peers (47893) may be blocked by hotspot/AP client isolation. Mesh discovery only lists peers; the user must tap a peer to connect. It does not automatically connect to every discovered device.
- The host controls the speaker floor; clients request permission before sending voice. This is a simple first-come grant, not a priority queue.
- The 50-device cap is only a configured admission limit, not a tested performance guarantee.
- The room protocol sends a version number during JOIN; clients with a mismatched protocol are rejected with an update message.
- Each channel uses a random 128-bit invite secret. Domain-separated HMAC-SHA256 challenge-response authenticates joiners; a fresh per-connection key protects audio and control messages with AES-GCM. Packet types are authenticated and monotonic per-connection counters reject replay/out-of-order frames. The host can decrypt relayed voice, so this is not end-to-end encryption. Outer packet type and frame size remain visible.

## Verification policy
A phase is complete only after code is committed and Android CI passes. Hotspot reachability, audio behavior, concurrency and capacity require physical-device tests.


## Audio playback improvement
- Added a bounded 12-frame PCM playback queue (about 480 ms at the current 40 ms frame size).
- Network receive workers enqueue copied audio frames instead of writing directly to AudioTrack. A dedicated worker performs playback writes.
- If playback falls behind, the oldest queued frame is dropped to limit latency growth. This is a basic jitter/latency safeguard, not a true adaptive jitter buffer.
- Added Concentus Opus VOIP encoding at 16 kHz mono, 24 kbps target, 40 ms frames. Opus is negotiated per connection; devices without an initialized codec continue using PCM. Room and private audio packet types carry an explicit PCM/Opus distinction. The host decodes each Opus sender with a per-peer decoder before playback and relays compressed packets to Opus-capable peers, falling back to PCM for others.
- This is an initial implementation. Verify encoder/decoder behavior, CPU/battery use, packet timing, loss recovery, and audio quality on physical Android devices before considering the codec phase complete.

## Private calling progress
- Added room-member selection and an incoming-call accept/reject prompt.
- Added host-routed private call signaling. Only the selected caller and recipient receive private audio frames; the host relays the frames and does not broadcast them to the group.
- Added full-duplex microphone capture for accepted private calls, plus Android AcousticEchoCanceler and NoiseSuppressor when the device exposes them.
- Private calls currently depend on the existing local host-and-spoke TCP room. They are not internet/PSTN calls, and call signaling/audio are not yet encrypted. Real multi-device testing is required before treating this as reliable.


## Background session implementation
- Added `WalkieTalkieService`, declared as a microphone foreground service with `FOREGROUND_SERVICE_MICROPHONE` permission.
- Hosting/joining starts the service while the Activity is visible and microphone permission is granted. The service retains the active `LocalVoiceNode` after the Activity UI is destroyed.
- The service posts an ongoing low-importance notification and is configured not to stop when the task is removed. The in-app Disconnect action stops the node and service.
- Android 13+ notification permission is requested together with microphone permission. If notification permission is denied, Android may limit where the foreground-service notification is shown, but the service still must comply with system foreground-service rules.
- Physical verification is still required on Android 10 and newer, including screen-off audio, app swipe-away, notification visibility, and vendor battery-management behavior. Force-stop and revoked microphone permission cannot be bypassed.
- LAN discovery/advertising is currently Activity-owned; manual host-IP joining remains the fallback when the UI is not active.


## Reconnection implementation progress
- Client sessions remember the last host IP/port and display name. When an established TCP connection drops, the client attempts a bounded reconnect sequence with increasing delays and re-sends the room JOIN handshake.
- Manual Disconnect stops retries. Reconnect works only while the original host remains available at the same local address; it is not internet discovery or roaming. Physical hotspot/Wi-Fi Direct tests are required.

## Wi-Fi Direct implementation progress
- Added `WifiDirectController` around Android `WifiP2pManager`: receiver registration, peer discovery, group creation, peer connect, and group-owner connection info.
- Added optional Wi-Fi Direct hardware declaration and Nearby devices (Android 13+) / Location (Android 6–12) runtime permission checks.
- Main screen now exposes create-group and discover/connect actions. Once the group forms, the group owner starts the local TCP room and a client joins using the owner address.
- This is still a first integration pass. Test on two physical devices, including Android 10, before marking complete. Devices without Wi-Fi Direct continue using Wi-Fi/hotspot + manual IP.


## Nearby mesh peer discovery
- Added best-effort UDP broadcast discovery on port 47893. Active channel nodes advertise their mesh node ID and TCP mesh port; nearby nodes show discovered IP addresses in the mesh section.
- Discovery never broadcasts the invite secret and never auto-connects. The user taps a discovered peer; the existing encrypted invite-code handshake still authenticates the mesh link.
- Discovery runs while the app UI is active. It stops scanning/advertising when the Activity pauses and restarts advertising on resume if a channel remains active. Manual IP entry remains available when broadcasts are blocked.
- Physical tests are still required across Android versions, Wi-Fi hotspots and Wi-Fi Direct networks.


## Mesh membership liveness
- Mesh-enabled clients (including mesh-only participants) re-announce their node ID and display name every 5 seconds over the mesh overlay.
- The host refreshes the member lease on each announcement and removes mesh-only entries after 20 seconds without a heartbeat, then updates the speaker state and room roster.
- A node that is still connected as a direct TCP room member is not removed by mesh lease expiry; the direct room connection remains authoritative for that member.
- The expiry is best-effort and depends on mesh routing. Physical multi-device tests are still required to tune the timeout and verify that temporary radio loss does not cause unwanted removals.
