# Walkie-talkie development roadmap

This file is the implementation checklist and source of truth for the staged build.

## Product target
- Native Android app; minimum Android 6.0 (API 23).
- Internet-free local voice over reachable Wi-Fi/hotspot, then Wi-Fi Direct.
- Private one-to-one voice sessions and named group channels.
- Target capacity: 50 room members including host, subject to real-device load tests.
- Multi-hop mesh is a later, separate feature; range is never unlimited and every relay needs power and a working link.

## Phases

| Phase | Scope | Status |
|---|---|---|
| 1 | Stabilize LAN transport, connection lifecycle, audio resource handling and room limits | In progress |
| 2 | Nearby device discovery and host address discovery | Implemented (LAN broadcast; device testing pending) |
| 3 | Channel creation, join/leave, member roster and channel identity | Planned |
| 4 | Push-to-talk floor control: one active speaker, queue and priority | Planned |
| 5 | Private one-to-one voice calls | Planned |
| 6 | Opus voice codec, jitter buffer, echo/noise handling and reconnect | Planned |
| 7 | Wi-Fi Direct discovery and peer connections | Planned |
| 8 | Secure multi-hop mesh relay with hop limits, duplicate suppression and route expiry | Planned |
| 9 | Pairing, identity, encrypted sessions and replay protection | Planned |
| 10 | Android foreground service and screen-off/background operation | Planned |
| 11 | Premium responsive UI, accessibility and localization | Planned |
| 12 | Multi-device tests, performance tuning, release build and APK artifact | Planned |

## Current implementation notes
- Phase 1 now rejects room joins beyond the configured 50-member target, including the host.
- Microphone and playback objects are checked and released more defensively.
- Push-to-talk is disabled until the host socket is ready or a client is connected.
- Host address display is best-effort; hotspot manufacturers use different subnets and may isolate clients.
- The current audio protocol is raw 16 kHz mono PCM over TCP. It has no speaker arbitration yet; simultaneous speakers can overlap. Phase 4 must replace this with explicit floor control.
- Phase 2 adds UDP broadcast room discovery on the local LAN, with manual IP as fallback. Discovery can be blocked by hotspot client isolation/AP settings and needs real-device verification.\n- The current network is host-and-spoke only. No Wi-Fi Direct or multi-hop mesh exists yet.

## Verification policy
A phase is marked complete only after its code is committed and the Android CI build passes. Features that require physical phones (hotspot reachability, audio quality, 50-member load, Wi-Fi Direct and mesh) must also be tested on real devices before being described as verified.
