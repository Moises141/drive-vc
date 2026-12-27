# Project Plan

Drive_VC: Open-source, anonymous, Bluetooth voice chat for cars.

Features:
- Scan for nearby rooms using Bluetooth Low Energy (BLE) advertisements
- Open rooms: public, anyone in range can join
- Private rooms: protected by a PIN (4 to 6 digits)
- Anonymous by design: random ephemeral aliases (e.g. "Blue Fox 42"), no accounts, no logging
- Low-bandwidth voice using the Opus codec / low-latency audio transport over Bluetooth
- Driving-friendly UI: large buttons, push-to-talk, steering-wheel button support
- Works offline: no cellular or Wi-Fi needed

Architecture:
- UI: RoomListScreen, CreateRoomScreen, InRoomScreen, PinDialog
- Discovery: RoomScanner, RoomAdvertiser (BLE advertising/scanning with app service UUID)
- Transport: HostServer, ClientConnection (BLE L2CAP / Classic RFCOMM carrying Opus audio)
- Audio: MicCapture, OpusEncoder, OpusDecoder, AudioMixer, Speaker
- Security: PinAuth, SessionCrypto (PBKDF2, HMAC, encrypted room key)
- Service: VoiceRoomForegroundService
- Model: Room, Member, Packet

## Project Brief

# Project Brief: Drive_VC

## App Overview
Drive_VC is an open-source, anonymous, offline Bluetooth voice chat application tailored for vehicles. It enables drivers and passengers in nearby cars to communicate via local Bluetooth Low Energy (BLE) room discovery and low-latency audio transport—without requiring cellular data, Wi-Fi, or user accounts.

---

## Features

1. **BLE Room Discovery & Creation**
   - Scan for and host nearby voice chat rooms using Bluetooth Low Energy (BLE) advertising and scanning, operating completely offline without cellular or Wi-Fi connectivity.
2. **Driving-Optimized Hands-Free & PTT UI**
   - A distraction-free, driver-friendly interface featuring large touch targets, Push-To-Talk (PTT) interaction, and hardware steering-wheel button integration.
3. **Anonymous Ephemeral Voice Channels**
   - Instant voice communication using randomly generated ephemeral aliases (e.g., "Blue Fox 42") without account creation, sign-ins, or data logging.
4. **Secured PIN Access & Encrypted Audio Transport**
   - Support for public and PIN-protected private rooms (4–6 digits) with low-bandwidth, low-latency audio using the Opus codec over encrypted Bluetooth transport (RFCOMM/L2CAP).

---

## High-Level Tech Stack

- **Language:** Kotlin
- **UI Framework:** Jetpack Compose with Material 3
- **Navigation & Adaptive Strategy:** Jetpack Navigation 3 (state-driven navigation) and Compose Material Adaptive library
- **Asynchronous Programming:** Kotlin Coroutines & Flow
- **Bluetooth & P2P Transport:** Android Bluetooth Stack (BLE Advertising & Scanning, L2CAP / Classic RFCOMM Sockets)
- **Audio Pipeline:** Android AudioRecord / AudioTrack, Opus Audio Codec
- **Security & Encryption:** Java Cryptography Architecture (PBKDF2, HMAC, session encryption)
- **Background Execution:** Android Foreground Service (`VoiceRoomForegroundService`) with ongoing notification

## Implementation Steps
**Total Duration:** 118h 38m 27s

### Task_1_Core_Networking_Audio_Security: Implement BLE discovery/advertising, encrypted Bluetooth sockets transport (RFCOMM/L2CAP), PIN authentication/crypto, and Opus/AudioRecord/AudioTrack voice streaming pipeline.
- **Status:** COMPLETED
- **Updates:** Implemented models (Room, Member, Packet, AliasGenerator), security (PinAuth PBKDF2/HMAC/Rate-limiting, SessionCrypto AES-GCM), BLE discovery (RoomScanner, RoomAdvertiser), Bluetooth sockets transport (HostServer, ClientConnection star-topology relay), and audio pipeline (MicCapture, Speaker, AudioMixer, Pcm/Opus codecs). All 17 unit tests passed.
- **Acceptance Criteria:**
  - BLE advertising and scanning modules implemented
  - RFCOMM/L2CAP transport with PBKDF2/AES audio encryption implemented
  - AudioRecord and AudioTrack pipeline with Opus audio codec integrated
- **Duration:** 6m 7s

### Task_2_Foreground_Service_Room_State: Implement VoiceRoomForegroundService with ongoing notification, state management for active voice channels, PTT toggles, and audio streaming orchestration.
- **Status:** COMPLETED
- **Updates:** Implemented VoiceRoomForegroundService with ongoing notification (PTT toggle, mute/unmute, leave actions), VoiceRoomManager state machine Flow orchestration, MediaSession hardware media/headset button handler (PttKeyHandler), and updated AndroidManifest.xml permissions. Build and 26 unit tests passed.
- **Acceptance Criteria:**
  - VoiceRoomForegroundService running with ongoing notification
  - Room management and state machine for hosting and joining rooms created
  - Background audio stream integration complete
- **Duration:** 118h 32m 20s

### Task_3_Driving_Optimized_Compose_UI: Implement driving-optimized Jetpack Compose UI using Navigation 3, including Room Discovery/Creation screen, Active Voice Chat room screen with large touch targets, PTT button, and hardware button integration.
- **Status:** IN_PROGRESS
- **Acceptance Criteria:**
  - Room Discovery and Creation UI screens created
  - Active Voice Room UI created with large touch targets and PTT controls
  - Navigation 3 state-driven navigation implemented
- **StartTime:** 2026-10-09 13:49:59 PDT

### Task_4_Run_And_Verify: Run and verify the Drive_VC application, execute unit and UI tests, ensure stability without crashes, and instruct critic_agent to verify application stability and user requirement alignment.
- **Status:** PENDING
- **Acceptance Criteria:**
  - build pass
  - app does not crash
  - make sure all existing tests pass
  - application stability and alignment with user requirements confirmed

