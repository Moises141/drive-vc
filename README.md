# Drive_VC — P2P BLE Voice Chat for Drivers

**Drive_VC** is a native Android peer-to-peer (P2P) voice communications application built specifically for convoy drivers, truckers, and commuters. It provides ultra-low latency, real-time Push-To-Talk (PTT) and Open-Mic voice chat using Bluetooth Low Energy (BLE) discovery and direct Bluetooth Sockets (L2CAP / RFCOMM), requiring **no cellular data, internet connection, or central server infrastructure**.

---

## 📸 Design System

Built on the **Material You Dark Stenography** design system:
- **OLED Dark Surface Elevation:** Optimized for night driving and minimal eye strain (`#12131A` background).
- **Dual-Channel Speaker Identity:**
  - **Channel A (Local Driver):** Electric Cyan (`#80DEEA`) accent with live audio waveform.
  - **Channel B (Remote Drivers):** Soft Lilac (`#D0BCFF`) accent with live audio waveform.
- **Driver-Friendly Controls:** Prominent circular Push-To-Talk target, steering wheel / media key hardware button support, and high-visibility status indicators.

---

## 🏗️ Architecture Overview

```
com.example.drive_vc/
├── audio/          # Hardware mic capture, audio track playback, codec, and PCM mixing
├── ble/            # BLE room advertising, beacon metadata encoding, and room scanning
├── manager/        # VoiceRoomManager coordinator, PTT state machine, and hardware key interceptor
├── model/          # Data models (Room, Member, Packet, PacketType, AliasGenerator)
├── security/       # AES-GCM session key encryption and PBKDF2 / HMAC-SHA256 PIN authentication
├── service/        # Android Foreground Service & Media Key Broadcast Receiver
├── transport/      # Bluetooth socket server (HostServer) and client socket connection (ClientConnection)
└── ui/             # Jetpack Compose UI screens, M3 Dark Stenography theme, and custom components
```

---

## ⚙️ Key Modules & Functions

### 1. Security & Authentication (`security/`)

* **`SessionCrypto.kt`**:
  - `generateSessionKey()`: Generates a cryptographically secure 256-bit AES key using `KeyGenerator`.
  - `encrypt(data, sessionKey)`: Encrypts live voice frames using AES-GCM (`AES/GCM/NoPadding`) with a unique 12-byte random IV prepended to each payload.
  - `decrypt(encryptedData, sessionKey)`: Validates and decrypts incoming encrypted audio payloads.
* **`PinAuth.kt`**:
  - `deriveKey(pin, salt)`: Derives a 256-bit key from a room PIN using PBKDF2 with HMAC-SHA256 (10,000 iterations).
  - `computeHmac()` / `verifyHmac()`: Verifies authentication challenge responses using timing-attack resistant `MessageDigest.isEqual()`.
  - `authenticate()`: Evaluates client handshake responses and enforces rate-limiting (**3 failed attempts trigger a 5-minute block**).

---

### 2. Network Transport & Messaging (`transport/` & `model/`)

* **`Packet.kt` & `PacketType.kt`**:
  - Defines the custom binary framing protocol over Bluetooth sockets.
  - Magic Bytes: Synchronizes on `'D'` (`0x44`) and `'V'` (`0x56`).
  - Supported Packet Types: `JOIN_REQUEST`, `AUTH_CHALLENGE`, `AUTH_RESPONSE`, `JOIN_ACCEPT`, `JOIN_REJECT`, `AUDIO`, `MEMBER_LIST`, `LEAVE`.
* **`HostServer.kt`**:
  - `startServer()`: Listens for incoming client socket connections using L2CAP (`listenUsingInsecureL2capChannel`) on API 29+ with fallback to RFCOMM (`listenUsingRfcommWithServiceRecord`).
  - `handleNewSocket()`: Runs per-client `ClientHandler` coroutines, managing PIN challenge handshakes, member limits, and star-topology audio broadcasting.
  - `broadcastPacket()`: Efficiently relays voice packets to all connected clients.
* **`ClientConnection.kt`**:
  - `connect()`: Connects to a host device over L2CAP/RFCOMM.
  - `executeHandshake()`: Automatically executes the join request, handles PIN challenges, and retrieves the session encryption key.
  - `sendAudioPacket()`: Encrypts and transmits PCM/ADPCM audio frames to the room host.

---

### 3. Bluetooth Low Energy Discovery (`ble/`)

* **`RoomAdvertiser.kt`**:
  - `startAdvertising()`: Transmits BLE advertisements containing compressed room metadata in `ServiceData`.
  - `encodeRoomData()` / `decodeRoomData()`: Encodes and decodes room flags (locked status, member counts, host ID hash, room name) into compact byte payloads.
* **`RoomScanner.kt`**:
  - `startScan()`: Scans for nearby host beacons filtering by `DriveVcConstants.SERVICE_UUID`.
  - `onScanResult()`: Decodes discovered beacons into `DiscoveredRoom` objects and emits them to `discoveredRooms` state flow.

---

### 4. Audio Pipeline & Compression (`audio/`)

* **`AudioCodec.kt` (`OpusAudioCodec` & `PcmAudioCodec`)**:
  - `OpusAudioCodec`: Implements pure Kotlin IMA ADPCM compression (4:1 compression ratio), compressing 16-bit PCM (320 samples / 20ms frame at 16kHz) into 4-bit ADPCM frames for low-latency transmission over Bluetooth RFCOMM/L2CAP.
  - `PcmAudioCodec`: Direct 16-bit PCM pass-through codec option.
* **`MicCapture.kt`**:
  - `startRecording()`: Captures 16kHz mono 16-bit PCM voice input via `AudioRecord` (`VOICE_COMMUNICATION` audio source) on an I/O coroutine scope.
* **`Speaker.kt`**:
  - `start()`, `playAudioFrame()`: Decodes incoming encrypted audio frames and plays PCM voice through `AudioTrack` (`USAGE_VOICE_COMMUNICATION`).
* **`AudioMixer.kt`**:
  - `mixPcmFrames()`: Mixes concurrent audio streams from multiple drivers with soft-clamping clipping prevention.

---

### 5. Room & State Management (`manager/`)

* **`VoiceRoomManager.kt`**:
  - Central manager coordinating state flows (`VoiceRoomUiState`), BLE scanner/advertiser, audio pipelines, and network servers.
  - `hostRoom()`: Launches host server, starts BLE beacon, and initializes mic/speaker audio pipelines.
  - `joinRoom()`: Connects to a discovered room and manages PIN dialog prompts if required.
  - `setPttPressed()`, `setMuted()`, `togglePtt()`, `toggleMute()`: Manages PTT speech state (`TALKING`, `MUTED`, `LISTENING`).
  - `markMemberSpeaking()`: Throttles UI recompositions (10 Hz) and tracks speaking status for connected drivers.
  - `leaveRoom()` / `cleanupCurrentSession()`: Gracefully releases audio hardware, cancels session coroutines, and disconnects sockets.
* **`PttKeyHandler.kt`**:
  - Intercepts steering wheel controls, media keys (`KEYCODE_MEDIA_PLAY_PAUSE`, `KEYCODE_HEADSETHOOK`), and volume mute keys (`KEYCODE_VOLUME_MUTE`) to trigger PTT transmission or mute actions without taking hands off the wheel.

---

### 6. Background Service (`service/`)

* **`VoiceRoomForegroundService.kt`**:
  - Manages a persistent foreground service with notification support (`FOREGROUND_SERVICE_TYPE_MICROPHONE` and `CONNECTED_DEVICE`), keeping P2P voice rooms alive while using navigation or other apps.

---

### 7. User Interface (`ui/`)

* **`RoomListScreen.kt`**:
  - Driver dashboard featuring driver alias customization, BLE room discovery, radar scan animation, and Material 3 bottom navigation bar.
* **`InRoomScreen.kt`**:
  - Active voice room console with live audio waveform visualizers, segmented PTT / Open-Mic mode toggle, hero circular PTT button, and driving action controls.
* **`AudioWaveformVisualizer.kt`**:
  - Composable rendering live animated frequency bars for active speakers (Cyan for local, Lilac for remote drivers).

---

## 🛠️ Building & Running

### Requirements
- **Android Studio:** 2024.1+ (Hedgehog or newer)
- **Min SDK:** API 24 (Android 7.0)
- **Target SDK:** API 35+ (Android 15)
- **Kotlin:** 2.2.10
- **Gradle:** 8.x+ / AGP 9.x

### Build Commands
```bash
# Compile Kotlin sources
./gradlew :app:compileDebugKotlin

# Run Unit Tests
./gradlew :app:testDebugUnitTest

# Skip unit tests in environments where Google Maven or Android SDK services
# are unavailable (the wrapper exits successfully without starting Gradle):
./gradlew :app:testDebugUnitTest -PskipUnitTests=true

# Assemble Debug APK
./gradlew :app:assembleDebug
```

---

## 📝 Recent Updates & Patches

### 1. BLE Discovery & Advertising Fix (Legacy 31-Byte Limit)
- **Problem Resolved:** Previously, BLE advertising failed immediately with `ADVERTISE_FAILED_DATA_TOO_LARGE` (Error Code 1) because the 128-bit `SERVICE_UUID` plus full room metadata payload exceeded the legacy 31-byte advertising frame limit. This caused room creation to appear successful in the UI while never broadcasting any beacon to nearby devices.
- **Dual-Packet Architecture:**
  - Primary advertising packet (`AdvertiseData`) now only broadcasts the 16-byte `SERVICE_UUID` without device name or TX power flags.
  - Room metadata (`ServiceData`) is offloaded to the **Scan Response** packet (`scanResponseData`).
  - Room name payload is strictly clamped to ensure the payload never exceeds the 31-byte limit.
- **Accurate Error Reporting:** Mapped native Android BLE advertising error codes (`ADVERTISE_FAILED_DATA_TOO_LARGE`, `ADVERTISE_FAILED_TOO_MANY_ADVERTISERS`, `ADVERTISE_FAILED_ALREADY_STARTED`, etc.) via `RoomAdvertiser.getErrorMessage()` to provide precise diagnostics on the UI rather than generic Bluetooth alerts.

### 2. Battery Efficiency & Background Room Scanning
- **Lifecycle-Aware Radio Throttling:**
  - **Foreground Mode:** Uses `SCAN_MODE_LOW_LATENCY` for instant room discovery when the app is active and visible.
  - **Background Mode:** When navigating away or when the screen turns off, scanning automatically switches to `SCAN_MODE_LOW_POWER` duty-cycling if background scanning is enabled, or halts completely if disabled.
- **User Preference Toggle:** Added a **Background Room Scanning** toggle in the Settings tab of `RoomListScreen`, giving drivers direct control over background radio consumption while on the road.

### 3. Custom Project & Launcher Icon Integration
- **Asset Resampling:** Integrated high-resolution custom artwork cropped and resampled across all standard Android mipmap densities (`mdpi`, `hdpi`, `xhdpi`, `xxhdpi`, `xxxhdpi`).
- **Standard & Round Launcher Icons:** Generated both `ic_launcher.png` and `ic_launcher_round.png` resources.
- **Manifest & UI In-App Consistency:** Configured `AndroidManifest.xml` to reference `@mipmap/ic_launcher` / `@mipmap/ic_launcher_round`, and updated the in-app brand header in `RoomListScreen` (`placeholder.png`) to align visual identity across the entire app.

