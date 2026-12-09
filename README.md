# Walkie — offline Push-to-Talk (Phase 1 PoC)

**Open. Connect. Talk.** Offline-first, decentralized walkie-talkie for events and nearby teams.
No internet, SIM, router, server, account or password.

> **Current status:** Phase 1–3 of the development order — minimal project, local identity,
> and a **two-device offline connectivity proof of concept**. No audio, QR, Radar UI, groups or
> frequencies yet. Those phases are blocked until this PoC passes on physical devices (see below).

## Implementation plan

| # | Phase | Status |
|---|-------|--------|
| 1 | Minimal Android project (Kotlin, Compose, Gradle KTS, single module) | ✅ done |
| 2 | Nickname + Keystore device identity | ✅ done |
| 3 | Two-device offline discovery, pairing, signed handshake, heartbeat, reconnect | ✅ code + simulated tests · ⏳ **physical validation pending** |
| 4 | QR invitations (offline gen + bundled scanner) and Radar discovery | ⛔ blocked on 3 |
| 5 | Real-time PTT audio (Opus 16 kHz mono, 20 ms frames, jitter buffer, floor control) | ⛔ |
| 6 | Groups + temporary peer coordinator (star hub, coordinator failover) | ⛔ |
| 7 | Virtual frequencies + Frequency Jump | ⛔ |
| 8 | Foreground service, screen-locked RX, Bluetooth headset routing | ⛔ |
| 9 | Reliability/performance validation | ⛔ |
| 10 | UI refinement | ⛔ |

## Architecture (lightweight, one module)

```
app/src/main/java/app/walkie/
├── WalkieApp.kt          composition root (manual DI, single-threaded app scope)
├── MainActivity.kt
├── identity/             who am I
│   ├── IdentityCrypto    deviceId = SHA-256(pubkey)[0..16] hex; ECDSA verify
│   ├── KeystoreIdentity  non-exportable EC P-256 key in Android Keystore
│   ├── Nickname          display-name rules (duplicates allowed)
│   └── ProfileStore      DataStore persistence of nickname
├── transport/            how bytes move (swappable)
│   ├── Transport         interface + events (future: RFCOMM, Wi-Fi Direct)
│   └── NearbyTransport   Nearby Connections, Strategy.P2P_STAR
├── link/                 link-layer protocol + state machine
│   ├── WireCodec         [ver][type][payload] HELLO / AUTH / PING / PONG
│   ├── EndpointName      "1|<shortId>|<nick>" advertisement (untrusted)
│   ├── LinkState         explicit per-peer phases
│   └── LinkManager       pairing, handshake, heartbeat, liveness, reconnect
└── ui/                   low-fidelity Compose (Nickname, Connect, Diagnostics)
```

### Connection state machine

```
REQUESTING → CONFIRM_CODE → AWAITING_PEER → HANDSHAKING → READY
     └──────── reject / failure / timeout / disconnect ─────────→ removed
```

* **CONFIRM_CODE:** both users check that the Nearby authentication code matches on both screens.
  This guards against a man-in-the-middle on the transport.
* **HANDSHAKING:** each side sends `HELLO(nickname, publicKey, nonce)`. It then sends
  `AUTH = sign("walkie-auth-v1" ‖ peerNonce ‖ ownNonce)` with its Keystore key. The receiver derives
  the deviceId from the public key and verifies the signature. Timeout is 10 s.
* **READY:** the peer counts as *reachable* only while it is READY **and** heard from within 6 s.
  A 2 s ping heartbeat gives the RTT, the sequence-gap count and liveness.
* **Recovery:** after an unexpected loss of a verified peer, the discovering side restarts discovery
  and reconnects automatically (3 attempts, 3 s backoff). It accepts without a prompt only when the
  re-signed identity matches the one already verified. A manual disconnect never auto-reconnects.
* **Battery:** discovery stops once a link is READY. Nothing is persisted except the nickname and the
  Keystore key, and trust is kept in memory only.

## Build (debug APK)

Requirements: JDK 17, Android SDK platform 35. On this machine both are under
`%LOCALAPPDATA%\getmeds-build-tools` and `local.properties` already points at the SDK.

```bash
export JAVA_HOME="$HOME/AppData/Local/getmeds-build-tools/jdk-17.0.20.1+1"   # Git Bash
./gradlew testDebugUnitTest          # JVM unit tests (simulated transport)
./gradlew assembleDebug              # -> app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleDebugAndroidTest   # Compose UI test APK
```

```powershell
$env:JAVA_HOME = "$env:LOCALAPPDATA\getmeds-build-tools\jdk-17.0.20.1+1"   # PowerShell
.\gradlew.bat assembleDebug
```

> `gradle.properties` is tuned for a low-memory machine (≈900 MB heap, 1 worker). Raise
> `org.gradle.jvmargs` if you have more RAM.

Install on each phone:

```bash
ADB="$HOME/AppData/Local/getmeds-build-tools/sdk/platform-tools/adb"
$ADB devices
$ADB -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
$ADB -s <serial> logcat -s WT.Link WT.Nearby      # live link log
$ADB -s <serial> shell am instrument -w app.walkie.debug.test/androidx.test.runner.AndroidJUnitRunner  # Compose UI tests (after installing both APKs)
```

## CI, versioning & releases

`.github/workflows/android.yml` (GitHub Actions):

| Trigger | What runs |
|---|---|
| Pull request → `main` | unit tests, debug APK + test APK build, APK uploaded as a workflow artifact |
| Push to `main` (non-docs) | same as above, then the commit is **tagged `vX.Y.Z`** and a **GitHub Release** is published with the APK(s) |
| Manual (`workflow_dispatch`) | build only (no release unless run on `main` by a push) |

**Automatic versioning** (`scripts/version.sh`, from git history, so it's reproducible):

* `MAJOR.MINOR` come from `version.properties`. Bump them by hand for a new release line.
* `PATCH` is the number of commits since `version.properties` last changed. Bumping MAJOR/MINOR resets it to 0.
* `versionCode` is the total commit count on `HEAD`, which only goes up on `main`, so Android upgrades work.
* Local builds without CI properties are `X.Y.0-local` (code 1). Debug diagnostics show the build version.

Example: `minor=1` → pushes produce `v0.1.0`, `v0.1.1`, `v0.1.2`… Change `minor=2` → the next push is `v0.2.0`.

Releases are marked **pre-release** until the physical-device gate passes.

**Stable signing key (required for updates).** CI signs every published `walkie-X.Y.Z.apk` with one
stable key held in these repository secrets. Android only installs an update when it's signed with
the same key as the installed app.

| Secret | Value |
|---|---|
| `WALKIE_KEYSTORE_BASE64` | `base64 -w0 walkie.jks` |
| `WALKIE_KEYSTORE_PASSWORD` | keystore password |
| `WALKIE_KEY_ALIAS` | key alias (`walkie`) |
| `WALKIE_KEY_PASSWORD` | key password |

> ⚠️ **Back up the keystore.** If it's lost, no installed copy can ever be updated again, and every
> user has to uninstall and reinstall. Never commit it.
> Local `./gradlew assembleDebug` builds use your machine's debug key, so they can't be installed over
> a CI build (or the other way round) without uninstalling first.

## In-app updates

The app checks GitHub Releases (`BuildConfig.UPDATE_REPO`, default `jeydweirdough/walkie-talkie`)
**only when the phone happens to have a working internet connection**. Offline, it skips the check
silently, and walkie-talkie features never depend on it.

1. On launch: quiet check. If a newer release exists, the APK downloads automatically on Wi-Fi or
   another unmetered network. On mobile data the app shows a **Download** button instead.
2. Verification: the APK must be our package, have a higher `versionCode`, and match its size and
   SHA-256 (when GitHub provides one). Android then enforces the same signing key.
3. **Install** is one tap, because installing restarts the app and would drop an active link mid-event.
   * The first time, Android asks you to allow "Install unknown apps" for Walkie, plus an
     "Update this app?" confirmation.
   * Android 12+: after Walkie has installed itself once, later updates apply without the system prompt.
4. A "Check for updates" button sits at the bottom of the main screen.

To disable the updater for a build, pass `-Pwalkie.updateRepo=` (blank).

## Device setup checklist

Before Host/Find, the app checks that the phone is ready and shows one-tap fixes:

| Item | Why | Required |
|---|---|---|
| Nearby permissions (Location + Nearby devices / Bluetooth) | Nearby Connections checks location on **every** Android version, including 13+ | ✅ |
| Bluetooth on | Discovery and the base link | ✅ |
| Location on | Android only returns Bluetooth scan results while Location is on | ✅ |
| Wi-Fi on | Faster, longer-range link (no network needed) | Recommended |

Nearby errors are translated into actions. For example, `STATUS_RADIO_ERROR` becomes "Turn Bluetooth
and Wi-Fi on, or toggle them". Permission and radio errors show a **Fix** button that reopens the checklist.

## Automated tests

| Suite | What it covers | Kind |
|---|---|---|
| `IdentityCryptoTest` | deviceId format and stability, signature verify and tamper rejection | JVM |
| `NicknameTest` | trim/collapse, length, control chars, unicode | JVM |
| `WireCodecTest` | round-trips, version/truncation/trailing/oversize rejection | JVM |
| `EndpointNameTest` | advertisement encode/decode, foreign names ignored | JVM |
| `NearbyPermissionsTest` | runtime permission set per API 26 / 31 / 33 | JVM |
| `PeerStatusTest` | UI never shows "Reachable" unless READY and responsive | JVM |
| `LinkManagerTest` (15) | pair/confirm/reject, duplicate nicknames, impostor signature, handshake timeout, RTT/heartbeat, liveness loss and recovery, sequence gaps, malformed frames, discovery stop, auto-reconnect with re-verification, give-up, manual disconnect, stop-all | JVM, **simulated transport** |
| `ScreensTest` (androidTest) | nickname validation, code dialog, connect button, "Not responding" label | Compose UI, needs device/emulator |

⚠️ JVM tests use `FakeNetwork`, an in-memory **simulation**. They do **not** validate radios,
Nearby behaviour, range, or battery. That validation happens only through the physical tests below.

## Physical-device acceptance tests (Phase 3 gate)

**Setup:** two Android phones (API 26+, ideally different vendors) with the debug APK installed.
**Turn mobile data OFF and disconnect from every Wi-Fi network** (Wi-Fi radio and Bluetooth ON).
Location ON on Android ≤ 12. Record the device models, Android versions, and results.

| ID | Steps | Pass criteria |
|---|---|---|
| P1 Identity | Fresh install → enter nickname → kill app → reopen | Nickname persists; the 8-char ID stays the same across restarts and differs between phones |
| P2 Permissions | Tap Host, deny permissions; tap again and grant | Denial shows a banner and no crash; after granting, hosting starts |
| P3 Discovery | A: Host. B: Find | A appears on B within 10 s with A's nickname + ID "(unverified)" |
| P4 Pairing | B taps Connect | Both phones show a dialog with the **same** code |
| P5 Reject | A taps Reject | Both return to idle; nothing shows as linked |
| P6 Verified link | Repeat P4, both tap "Codes match" | Both show "● Reachable" and "Verified ID" equal to the other phone's own ID within 5 s; B's Find turns off |
| P7 Latency | Open diagnostics, wait 30 s, tap Ping | RTT shown (record median); ping counts rising; **gaps = 0** |
| P8 Duplicate names | Give both phones the same nickname, pair | Each still shows the other's distinct verified ID |
| P9 Range loss | Walk B away until the link drops (or toggle B's Bluetooth/Wi-Fi off and on) | A never shows "Reachable" for B while no messages arrive ("Not responding" or removed); B shows "Reconnecting to …" |
| P10 Recovery | Bring B back within range | B reconnects **without a code prompt**, "Verified ID" unchanged; diagnostics reconnect attempts ≥ 1 |
| P11 Give-up | Stop hosting on A, break the link | After 3 attempts B shows "Could not reconnect to …" |
| P12 Manual disconnect | Tap Disconnect on B | Both idle, no automatic reconnect |
| P13 Range | Line-of-sight indoors/outdoors, note the distance at the first drop | Record the distance (no pass/fail yet) |
| P14 Resources | 10 min linked with diagnostics open | Record the memory trend and battery drop; memory must stay flat |
| P15 Offline proof | During P6–P7, confirm in Settings that no network is connected | Link works with zero connectivity |

Capture `adb logcat -s WT.Link WT.Nearby` for every failure.

**Phase 4+ does not start until P1–P12 and P15 pass on at least two physical devices.**

## Diagnostics (debug builds only)

Shows connection state, reachable/linked peers, per-peer RTT, ping counts and sequence gaps,
reconnect attempts, Java/native memory, battery level and current, and a rolling event log.
Active frequency and audio bitrate are explicitly marked **unavailable** because those features
don't exist yet.

## Known limitations of this PoC

* The app declares `INTERNET`, used only by the optional updater. Communication stays fully offline.
* The screen is kept on while the app is open. There is no foreground service yet (Phase 8), so the
  link can drop in the background.
* Trust for auto-reconnect lasts only for the current app session and is not persisted.
* The handshake signing runs on the main thread (about a millisecond for each link).
* The advertised nickname is fixed when Host or Find starts. To change it, stop first.
