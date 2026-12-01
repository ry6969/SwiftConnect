# SwiftConnect

**Switch fast. Stay connected.**

SwiftConnect is an Android app (Kotlin, Jetpack Compose) that moves a Bluetooth audio accessory, such as earbuds, from one of your devices to another **with one tap**, without opening Bluetooth settings or unpairing and re-pairing. It works between your own devices, regardless of brand, with **no internet connection and no server**.

> Course project: Mobile Computing (CS 312), Group 7.
> Team members: _add names here_

<!-- Add screenshots here, e.g.
![Home screen](docs/screenshots/home.png)
![Handoff](docs/screenshots/handoff.png)
-->

---

## Contents

- [Features](#features)
- [How it works](#how-it-works)
- [Project structure](#project-structure)
- [Requirements](#requirements)
- [Build and run](#build-and-run)
- [Testing](#testing)
- [Known limitations and risks](#known-limitations-and-risks)
- [Tunable settings](#tunable-settings)
- [Contributors](#contributors)
- [License](#license)

---

## Features

- **Mobile Devices list** with live status: `Connected to <earbuds>`, `Nearby` or `Offline`.
- **Bluetooth Peripherals list** with status (`Connected to <phone>` or `Offline`) and a **Switch Here** button.
- **One-tap handoff**: the phone that wants the earbuds asks the phone holding them to let go, waits for a signed confirmation, and only then connects.
- **Add a phone** with a one-time 6-digit code and a 10-second countdown on both phones. This creates a unique shared secret for that pair of phones.
- **Add earbuds** from the list of devices already paired with the phone.
- **Device details popup**: name, status, Bluetooth address (earbuds) or device ID (phones), with Close and Delete.
- **Background listening**: a foreground service keeps the phone reachable while the app is closed, including a notification that shows the pairing code if another phone tries to add this one.
- **Status sync without polling**: presence is detected from Bluetooth advertisements, and a phone is only queried when its advertised state changes (see [Status sync](#status-sync-without-polling)).
- **Failure handling**: retries, clear error messages and a shortcut to Bluetooth settings when a handoff fails.

Not implemented yet: a settings screen, restarting the background service after a phone reboot, BLE link-layer encryption.

---

## How it works

### Architecture

SwiftConnect is **serverless and peer-to-peer**. Every device runs the same app.

| Layer | Responsibility |
|---|---|
| UI | Jetpack Compose screens, dialogs, countdowns |
| Handoff logic | State machines for the phone that wants the earbuds and the phone that holds them |
| BLE communication | Advertising, scanning, GATT server and client; discovery and signed request/reply messages |
| Bluetooth control | The actual audio link (A2DP and headset profiles) between a phone and the earbuds |
| Data | Room database of registered phones (with shared secrets) and earbuds |

### Connecting and disconnecting the earbuds (Android 13 to 16)

There is no public API to connect or disconnect a classic audio accessory on these Android versions. The app:

1. Gets the **A2DP** and **HEADSET** profile proxies through the public `BluetoothAdapter.getProfileProxy`.
2. Calls their non-public `connect` and `disconnect` methods through **Java reflection**.
3. Verifies every result through the public `getConnectionState()` and `ACTION_CONNECTION_STATE_CHANGED` broadcasts.

Disconnect uses both proxies. Connect uses the A2DP proxy only; the headset profile reconnects on its own. `BluetoothDevice.connect()` and `disconnect()` were rejected on Android 16 (they need privileged permissions), and so was the Companion Device Manager route, which is why reflection is used.

### BLE transport

- Each phone **advertises** a SwiftConnect service UUID. The scan response carries the phone's app-generated `deviceId` (16 bytes) plus a one-byte **state version**. A random device ID is used because BLE hardware addresses are randomized on Android.
- Each phone runs a **GATT server** with one characteristic (write + notify). The requester writes a message and the responder answers with a notification on the same connection, giving a simple request/reply.
- Messages are kept under about 180 bytes (negotiated MTU 185 minus 3). The largest message is about 140 bytes.

| Item | Value |
|---|---|
| Service UUID | `6e5a1b10-8c4f-4f3e-9a21-5b7c0d3e9a42` |
| Characteristic UUID | `6e5a1b11-8c4f-4f3e-9a21-5b7c0d3e9a42` |
| Advertise mode | Balanced (about 250 ms between advertisements) |

### Messages

Every message has the layout `[version][type][senderId 16][timestamp 8][nonce 8][bodyLen 1][body][tag 16]`. The tag is a truncated **HMAC-SHA256** of everything before it, using the pair's shared secret.

| Message | Code | Body | Signed with |
|---|---|---|---|
| `STATUS_QUERY` | 1 | empty | shared secret |
| `STATUS_REPLY` | 2 | which earbuds it holds (address, name) or nothing | shared secret |
| `RELEASE_REQUEST` | 3 | earbuds address | shared secret |
| `RELEASE_CONFIRMED` | 4 | earbuds address | shared secret |
| `RELEASE_REFUSED` | 5 | reason: not registered, stale, bad signature, replay, release failed, malformed | shared secret (unsigned only when the sender is unknown) |
| `PAIR_REQUEST` | 10 | public key and name | unsigned (no secret yet) |
| `PAIR_OFFER` | 11 | public key and name | unsigned |
| `PAIR_CONFIRM` | 12 | empty | derived pairing key |
| `PAIR_DONE` | 13 | empty | derived pairing key |
| `PAIR_DECLINED` | 14 | reason: busy, malformed, expired, bad confirm | unsigned |

### Handoff flow

```mermaid
sequenceDiagram
    participant D1 as Device 1 (wants earbuds)
    participant D2 as Device 2 (holds earbuds)
    participant E as Earbuds
    D1->>D1: Tap "Switch Here", scan for registered phones (max 3 s)
    D1->>D2: STATUS_QUERY (signed)
    D2-->>D1: STATUS_REPLY (holds the earbuds)
    D1->>D2: RELEASE_REQUEST (signed)
    D2->>D2: Verify sender, signature, timestamp and nonce
    D2->>E: Disconnect A2DP + HEADSET
    D2-->>D1: RELEASE_CONFIRMED (after both profiles report DISCONNECTED)
    D1->>E: Connect A2DP (headset reconnects on its own)
    D1->>D1: Wait for A2DP CONNECTED, show "Connected"
```

Device 1 states: `IDLE, SEARCHING, QUERYING, REQUESTING, WAITING_FOR_CONFIRMATION, CONNECTING, DONE, FAILED`.
Device 2 states: `LISTENING, VERIFYING, DISCONNECTING, CONFIRMING, DONE`.

Rules and failure handling:

- Device 1 **never connects on a blind timer**. It connects only after a signed `RELEASE_CONFIRMED`.
- If the other phone is not found within 3 s, it reports "Other device not found".
- If the other phone doesn't hold the earbuds, Device 1 skips straight to connecting.
- If a phone can't be asked for its status, the handoff stops instead of guessing.
- No confirmation: the request is **resent once**, then the handoff fails and the earbuds are left as they were.
- A refusal (not registered, stale clock, bad signature, release failed) is final.
- Connect fails: **retry once** after 1 s, then report failure.
- Every failure offers a shortcut to Bluetooth settings.

### Adding a phone (pairing)

1. Phone A finds a nearby phone it hasn't added yet and sends `PAIR_REQUEST` with a fresh **ECDH (P-256) public key**.
2. Phone B replies with its own key, and shows `"<A> wants to add this phone"` with a **6-digit code** and a 10-second countdown. Phone A shows a code-entry box with its own countdown.
3. Both phones derive the same code from the two public keys, so a man in the middle sees mismatched codes. The user types B's code on A.
4. The shared secret is `SHA-256(label || ECDH result || both public keys)`. A sends `PAIR_CONFIRM` signed with it, B verifies and saves A, then replies `PAIR_DONE`, and A saves B.

If the app is closed on phone B, the background service shows the code in a notification.

### Status sync without polling

- **Presence**: while the screen is on, the app runs one low-duty BLE scan. A registered phone silent for **20 s** is marked Offline. This catches Bluetooth turned off, the app or service stopped, or out of range, with no queries.
- **Change detection**: each phone advertises a one-byte **state version** that changes whenever its earbuds connect or disconnect. Other phones send one signed `STATUS_QUERY` only when they see the number change, when a phone first appears (or reappears), or after a handoff or pairing.
- **Backoff**: failed queries retry after 5, 10, 20, 40 and then 60 s.
- **Startup**: a short "Syncing..." label shows for up to 3 s after the screen opens.
- Nothing scans or queries while the screen is off. The phone's own earbud status comes straight from Bluetooth events.

### Security

- Only **registered** phones are accepted. Each registration has its own random 32-byte secret.
- Every request and reply is signed. Unregistered, unsigned or stale messages are rejected and **never disconnect the user's earbuds**.
- Replay protection: a ±30 s timestamp window plus a cache of recently seen nonces. Both phones need roughly correct clocks (keep automatic date and time on).
- BLE link-layer encryption is a planned improvement.

---

## Project structure

```
app/src/main/java/com/swiftconnect/
├── MainActivity.kt          UI: home screen, rows, dialogs (Jetpack Compose)
├── HomeViewModel.kt         UI state, pairing and handoff entry points
├── Models.kt                Device, DeviceStatus, DeviceType
├── AppContainer.kt          Shared singletons for the UI and the service
├── SwiftConnectService.kt   Foreground service: keeps the phone reachable
├── ui/theme/                Compose theme
├── data/
│   ├── Entities.kt          Room tables: mobile_devices, peripherals
│   ├── Daos.kt
│   ├── AppDatabase.kt
│   └── DeviceRepository.kt
├── bluetooth/
│   ├── BluetoothController.kt   A2DP/HEADSET proxies, reflection connect/disconnect
│   └── CompanionAssociation.kt  CDM helper (kept, not used by the current flow)
├── ble/
│   └── BleTransport.kt      Advertising, scanning, GATT server and client
└── comm/
    ├── Protocol.kt          Message format, HMAC signing, replay guard
    ├── Pairing.kt           ECDH key agreement and pairing code
    ├── PairingResponder.kt  Pairing, phone being added
    ├── PairingInitiator.kt  Pairing, phone adding
    ├── HandoffResponder.kt  Device 2: verifies and releases the earbuds
    ├── PeerClient.kt        Sends one signed request and checks the reply
    ├── HandoffCoordinator.kt  Device 1 state machine
    └── PeerStatusTracker.kt   Presence and status sync

app/src/test/java/com/swiftconnect/comm/
├── ProtocolTest.kt
└── PairingTest.kt
```

---

## Requirements

- Android Studio with the Android SDK and Gradle (the project uses the Kotlin 2.1.x toolchain and KSP `2.1.10-1.0.31`; Room `2.7.2`).
- **At least two Android phones** running Android 13 to 16 (API 33 to 36) to test a handoff end to end.
- Earbuds that are **already paired with both phones**.
- Minimum SDK 33. Target SDK 36 (retest pending on newer builds).

Out of scope: iOS, iPadOS, Windows and Android 17 (which has public `connect()` and `disconnect()`).

### Permissions

| Permission | Why |
|---|---|
| `BLUETOOTH_CONNECT` | Control the earbuds, list paired devices |
| `BLUETOOTH_SCAN` (`neverForLocation`) | Find other SwiftConnect phones |
| `BLUETOOTH_ADVERTISE` | Let other phones find this one |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE` | Keep listening while the app is closed |
| `POST_NOTIFICATIONS` | Show the listening notification and pairing codes |

---

## Build and run

1. Open the project in Android Studio and let Gradle sync.
2. Enable Developer options and USB debugging on each phone.
3. Run the `app` configuration on each phone, one at a time.
4. Allow all Bluetooth permissions and notifications on first launch. A persistent **"SwiftConnect is ready"** notification confirms the service is running.
5. On some phones (for example Infinix and other Transsion devices) the system stops background apps aggressively. Set the app's battery usage to **No restrictions** and allow autostart.

### First-time setup on two phones

1. Pair the earbuds with both phones in the normal Bluetooth settings.
2. In SwiftConnect on each phone, tap **+** under Bluetooth Peripherals and pick the earbuds.
3. On phone A, tap **+** under Mobile Devices. When phone B shows a code, type it on phone A within 10 seconds.
4. Connect the earbuds to one phone, then tap **Switch Here** on the other.

---

## Testing

### Unit tests (no phone needed)

Cover the message format, signing, tamper and replay checks, pairing key agreement and code, message sizes.

```
./gradlew testDebugUnitTest
```

### Manual test checklist

- [ ] Add a phone with the correct code: a row appears on both phones.
- [ ] Wrong code: an error shows and the code can be retried.
- [ ] Let the countdown run out: nothing is added.
- [ ] Pairing while the other phone's app is closed: a notification shows the code.
- [ ] Handoff from phone B to phone A, and back.
- [ ] Other phone's Bluetooth off: "Other device not found" with a working settings shortcut.
- [ ] Other phone's Bluetooth turned off while the screen is on: its row becomes Offline within about 20 s.
- [ ] After a handoff, both phones show the new holder without any manual refresh.
- [ ] Turning Bluetooth off or the permission denied: a clear message, not a silent failure.

### Results

Fill in after testing.

| Test | Result |
|---|---|
| Phone A: model, Android version | |
| Phone B: model, Android version | |
| Earbuds | |
| Handoff time, tap to audio playing (target under 10 s) | |
| Release confirmed time (target under 3 s) | |
| Offline detection time | |

---

## Known limitations and risks

- **Relies on non-public Android methods** reached through reflection. They may fail on other manufacturers, Android versions or after updates.
- **Tested on a limited set of devices** (an Infinix X6852 on Android 16, plus a second Android phone). Android 13 to 15 are not yet tested.
- **Earbud behavior varies.** Auto-reconnect and multipoint can pull the earbuds back to the previous phone, so a handoff may need a retry. The earbuds used so far connect to one device at a time.
- **Both phones need the app installed** and must be within BLE range. A phone whose app or Bluetooth is off can't answer, so its earbuds can't be taken from it.
- **Earbuds nobody reports holding** show as Offline and hide the Switch Here button.
- **A phone that vanishes shows Offline after up to 20 s**, not instantly.
- **Clocks must be roughly in sync** (within 30 s) or messages are rejected as stale.
- **Pairing edge cases:** if the final confirmation message is lost, one phone may have saved the other but not the reverse (delete and add again). Deleting a phone only removes it on the phone where you delete it.
- **Short pairing code:** a 6-digit code is the same strength as Bluetooth's own numeric comparison, but an active attacker could in theory grind keys to collide with it.
- **BLE traffic is signed but not encrypted.** Link-layer encryption is planned.
- **Android limits BLE scan starts** (about five per 30 seconds), so very rapid repeated taps can cause a temporary scan failure.
- **The Companion Device Manager** didn't list the unpaired test device on the tested phone, so earbuds are added from the paired list instead.

---

## Tunable settings

| Setting | Where | Default |
|---|---|---|
| Handoff search time | `HandoffCoordinator.SEARCH_MS` | 3 s |
| Request and confirmation timeout (per attempt) | `HandoffCoordinator.RELEASE_TIMEOUT_MS` | 4 s |
| Connect timeout | `HandoffCoordinator.CONNECT_TIMEOUT_MS` | 5 s |
| Phone considered Offline after | `PeerStatusTracker.PRESENCE_TIMEOUT_MS` | 20 s |
| Startup sync window | `PeerStatusTracker.SYNC_MS` | 3 s |
| Replay window | `ReplayGuard(windowMs)` in `Protocol.kt` | 30 s |
| Pairing code window | `HomeViewModel.CODE_WINDOW_MS` | 10 s |
| Advertising rate | `BleTransport.startAdvertising()` | Balanced (about 250 ms) |

---

## Contributors

| Contributor Name                 | Role / GitHub                                                    |
|----------------------------------|------------------------------------------------------------------|
| **[Canalita, Harry D.]**         | _[Lead Developer / ry6969]_                               |
| **[Gupilan, Shanlee Yvonne T.]** | _[UI Design, Documentation, Experience Testing / Shanleegupilan8]_ |
| **[Mendoza, Laurence ]**         | _[UI Asset Design, Documentation, Presentation / laur0819codes]_ |

---

## License

This application is created solely for the purpose of the **Final Project in Mobile Computing (CS-312)**.

* **Project Scope**: The contributions of all project members and contributors conclude with the submission and evaluation of this course project.
* **Independent Continuation**: If any team member or contributor chooses to continue developing this project beyond CS-312, they must do so in a separate repository. They reserve the right to own and maintain their separate repository independently, which shall operate as a distinct project separate from this original base project repository.