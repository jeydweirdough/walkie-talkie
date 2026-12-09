# Walkie — offline Push-to-Talk walkie-talkie

**Open. Connect. Talk.** An offline-first, decentralized walkie-talkie for events and nearby teams.
It needs no internet, SIM, router, server, account or password.

> **Status (v0.2):** every feature phase is implemented and passes the JVM test suite, which runs on a
> **simulated** network. **Nothing has been validated on physical phones yet**: real radio range,
> audio quality, latency and battery use are still unknown. Run the acceptance tests below and report
> the results.

## Features

| Area | What it does |
|---|---|
| Identity | Nickname (duplicates allowed) + non-exportable Keystore EC P-256 device key |
| Groups | Create, discover, join, leave, rejoin. Open or invite-only. Roles: Creator, Participant |
| QR invites | Generated offline (ZXing). Scanned offline (CameraX + ZXing). The QR holds a temporary 12 h invite token, **never a group key**, and the token itself never goes over the air (see below) |
| Radar | Lists nearby groups with name, open/invite-only status and whether you're already a member. **No distance, direction or signal strength**, because none of these are measured |
| Frequencies | Five default channels (CH 01 General … CH 05 Security). The creator can add, rename and remove them, and changes sync to everyone |
| Frequency Jump | Previous/next, direct pick, favorites, jump back, busy and listener indicators. Switching releases the floor first and keeps the connection |
| PTT | Half-duplex hold-to-talk, floor control per frequency, busy/denied state, incoming speaker name, 60 s transmission limit with countdown, beeps and vibration (each can be turned off) |
| Audio | 16 kHz mono, 20 ms frames, Opus ~20 kbps (MediaCodec, Android 10+), μ-law fallback on older phones, 60 ms jitter buffer, stale/late-frame rejection, bounded queues. Nothing is recorded or stored |
| Noise reduction | `VOICE_COMMUNICATION` source, platform NoiseSuppressor + AGC + echo canceller when available, plus a 120 Hz high-pass filter and an adaptive noise gate (−18 dB between words) |
| Background | Foreground service (microphone + connected device), wake lock and low-latency Wi-Fi lock, so reception works with the screen locked. The notification has a Leave button |
| Headsets | Routing prefers Bluetooth headset, then wired/USB, then loudspeaker, and reroutes when a headset connects or disconnects. Other audio is ducked while someone talks |

## Architecture (one module, manual DI)

```
transport/  Transport interface · NearbyTransport (P2P_STAR) — swappable for RFCOMM / Wi-Fi Direct later
link/       LinkManager: auto-accept, mutual signed handshake bound to the transport channel token,
            2 s heartbeat, 8 s liveness, opaque App frames for authenticated peers only
group/      GroupSession (membership, coordinator, floor, relay, failover) · GroupCodec · Advert ·
            Invites (QR + HMAC proof) · FloorControl · Election · DataStoreGroupStore
audio/      AudioEngine (capture → effects → VoiceDsp → Opus/μ-law; jitter → decode → AudioTrack) ·
            AudioRouter (headsets, focus) · CueFeedback (tones, vibration)
service/    WalkieService (foreground, locks, notification)
ui/         Home · Radar · Scan · Walkie (PTT) · Group (people, channels, QR, settings, diagnostics)
```

**Threads:** link and group state machines run on a single `walkie-net` thread. Audio runs on two
urgent-priority threads (capture, playback). The UI only observes StateFlows.

### Topology: a star with a temporary coordinator

* The creator's phone starts as **coordinator**. It advertises `G1|<groupId12>|o/i|<epoch>|<coord8>|<name>`,
  admits members, keeps the roster/channel list, arbitrates the floor per channel and **relays voice** only from
  the current floor holder to members tuned to the same channel. There is no multi-hop mesh.
* **Joining:** an open group admits anyone. An invite-only group admits a known member, or a joiner who
  sends `HMAC-SHA256(inviteToken, "walkie-join-v1"|groupId|joinerId|coordinatorId)`. The proof is bound to
  both authenticated identities, so it can't be replayed, and the token is never transmitted.
* **Link security:** each side signs `"walkie-auth-v2" ‖ peerNonce ‖ ownNonce ‖ nearbyAuthToken`. A relaying
  man-in-the-middle sees two different channel tokens and fails verification, so there's no manual code check.
* **Coordinator failure:** members enter *Reconnecting*. The online members, sorted by device ID, take
  over in turn: rank 0 waits 3 s, rank n waits 3 + 5n s, unless a coordinator for the group reappears first.
  The new coordinator advertises epoch + 1, and the others rejoin automatically, keeping their frequency.
* **Partitions:** a coordinator left with no members keeps scanning. If it finds another coordinator of the
  same group with a higher epoch (or the same epoch and a lower ID), it yields and joins it. Two
  coordinators that both still have members aren't merged automatically (see limitations).
* **Honesty:** a peer is shown as connected only after the signed handshake and while heartbeats arrive.
  While recovering, PTT is disabled and the screen says "Reconnecting".

### Voice path

```
mic → AudioRecord(VOICE_COMMUNICATION) → NS/AGC/AEC → HPF + gate → Opus 20 ms
   → [frames buffered until floor granted, max 300 ms] → coordinator → same-channel listeners
   → JitterBuffer(60 ms, cap 500 ms, stale drop, gap skip) → Opus decode → AudioTrack(voice)
```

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

Before you create, join, scan or open the radar, the app checks that the phone is ready and offers one-tap fixes:

| Item | Why | Required |
|---|---|---|
| Nearby & microphone permissions (Location, Nearby devices/Bluetooth, Microphone; Notifications on 13+) | Nearby checks location on **every** Android version. The microphone is needed for PTT | ✅ (notifications optional) |
| Bluetooth on | Discovery and the base link | ✅ |
| Location on | Android only returns Bluetooth scan results while Location is on | ✅ |
| Wi-Fi on | Faster, longer-range link (no network needed) | Recommended |

The camera permission is requested only on the Scan screen.

## Automated tests (54 JVM + 2 Compose UI)

| Suite | What it covers |
|---|---|
| `LinkManagerTest` | mutual handshake, app frames only after auth, **MITM (different channel tokens) rejected**, impostor key rejected, incoming rejected when not hosting, liveness timeout |
| `GroupSessionTest` | open join from the radar, invite-only (no invite / valid QR / forged token), **audio only reaches the same frequency**, second talker denied, pre-grant buffering, switching releases the floor + jump back, 60 s-style timeout, creator-only channel edits, **coordinator failover with epoch bump and kept frequency** |
| `GroupPureTest` | codec round-trips and junk rejection, advert parsing, invite URI + proof binding/expiry/rotation, floor exclusivity/timeout, election ranking/yield, jitter reorder/stale/gap/bound, μ-law accuracy, resampler, noise gate |
| `IdentityCryptoTest`, `NicknameTest`, `WireCodecTest`, `NearbyPermissionsTest`, `ReleasesTest` | identity, names, link framing, permissions per API level, updater parsing |
| `ScreensTest` (androidTest) | nickname validation, radar Join vs Scan QR |

⚠️ The group and link tests run on `FakeNetwork`, an in-memory **simulation**. They prove the protocol
logic. They do **not** validate radios, Nearby behaviour, range, audio quality, latency or battery.

## Physical-device acceptance tests

**Setup:** 2–4 phones (API 26+, ideally different vendors; at least one Android 10+ for Opus).
Mobile data OFF and no Wi-Fi network joined (Wi-Fi and Bluetooth radios ON). Record the models,
Android versions and results, and capture `adb logcat -s WT.Link WT.Nearby WT.Audio` for any failure.

| ID | Steps | Pass criteria |
|---|---|---|
| A1 Setup | Fresh install, enter a nickname, tap Create group | Checklist appears if anything is missing; after fixing it, the Walkie screen shows CH 01 General, "Hosting · 1 connected" |
| A2 Radar | B: Radar | A's group appears within ~10 s with its name and "Open"; no distance is shown |
| A3 Join | B: Join | Both show 2 connected within ~10 s; B's home screen later lists the group under "Your groups" |
| A4 PTT | A holds PTT and speaks, then releases | Beep, "ON AIR" countdown; B hears A, sees "A is talking", then "Channel clear". Record the perceived delay |
| A5 Busy | While A talks, B presses PTT | B gets the busy tone/vibration and "Channel busy"; A isn't interrupted |
| A6 Isolation | B switches to CH 02; A talks on CH 01 | B hears nothing; CH 01 shows ● busy in B's channel list |
| A7 Jump | B: ◀ ▶, favorite CH 03, Back | Channel changes instantly, the connection stays up, favorites persist after rejoin |
| A8 Noise | Talk next to a fan or music | Background noise between words is clearly reduced; speech stays intelligible |
| A9 Screen off | Lock B's screen for 5 min while A talks every minute | B keeps receiving; the notification shows the channel/speaker |
| A10 Headset | Connect a Bluetooth headset to B | Audio moves to the headset and the mic switches with it (diagnostics → route) |
| A11 Invite-only | Create an invite-only group; C uses the radar | The radar shows "Invite only · Scan QR"; scanning A's QR joins; a QR from another group is refused |
| A12 Rotate | Creator taps New invite; scan the old QR on D | D is refused ("invalid") |
| A13 Failover | 3 phones; the host leaves (or force-stops the app) | The others show "Reconnecting", then one becomes host (epoch 2) within ~15 s and the third rejoins on the same channel |
| A14 Range | Walk apart until audio drops, then return | It never claims to be connected while silent; it rejoins automatically when back in range |
| A15 Battery | 30 min in a group, screen off, occasional talk | Record the battery drop and memory trend (diagnostics) |
| A16 Offline proof | Confirm in Settings that no network is connected during A3–A6 | Everything works with zero connectivity |

## Diagnostics (debug builds, Group screen)

Shows role, phase, epoch, radio state, per-peer secure/handshaking state, RTT (with a one-way estimate of
RTT/2), ping gaps, current frequency, encoder, last TX bitrate, sent/received/relayed frames, jitter buffer
depth/late/gaps/overflow, audio route, active effects, reconnect attempts, memory, battery and a rolling log.
Any metric that isn't measured shows as `unavailable`.

## Known limitations

* **Not yet validated on real devices** (see the table above).
* A star hub over Nearby practically supports about 7 connected phones per group (`MAX_MEMBERS`).
* If two coordinators of one group **both** still have members after a partition heals, they aren't merged
  automatically. Members can leave and rejoin.
* Opus encoding needs Android 10+. Older phones send μ-law (~128 kbps), which may stutter over a
  Bluetooth-only link. Every phone can decode both.
* Voice is relayed over Nearby's authenticated, encrypted channel. There's no extra end-to-end voice
  encryption on top, so the coordinator relays the audio in the clear within the app.
* The app declares `INTERNET`, used only by the optional updater. Communication stays fully offline.
