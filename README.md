# DuoSync

Keeps two copies of the same movie or episode playing in sync in **Nuvio** on two devices, each with its
own audio track. Example: Latino Spanish on the TV, English in headphones on the phone.

There's no dubbing, no microphone listening and no root. Each device reports its exact playback
position over your Wi-Fi network, and the follower gets small corrective seeks when needed.

## How it connects to Nuvio

| Device | How DuoSync talks to Nuvio | Changes to Nuvio? |
|---|---|---|
| Android phone (`com.nuvio.app`) | Nuvio's standard Android media session (position, state, play/pause/seek) | None |
| NVIDIA Shield / Android TV (`com.nuvio.tv`) | Same media session, both of Nuvio's players (ExoPlayer and mpv) | None |
| Windows mini PC (Nuvio Desktop) | Patch built into Nuvio Desktop (`nuvio-desktop-patch/`) | **Yes.** Nuvio Desktop for Windows has no external control interface |

Android only shows other apps' media sessions to an app that has **notification access**.
DuoSync uses that access only to find Nuvio's player, and never reads notifications.

## Install

### Phone
1. Install `DuoSync.apk`.
2. Open it. Tap **Open notification access settings** and switch DuoSync on.

### NVIDIA Shield
1. Install the same APK, for example with *Send files to TV* or `adb install DuoSync.apk`.
2. The Shield has no settings screen for notification access, so run this once from a PC with ADB.
   Network debugging must be on (Settings → Device Preferences → Developer options):

       adb connect <shield-ip>
       adb shell cmd notification allow_listener app.duosync.android/app.duosync.android.SessionAccessService

3. Open DuoSync on the Shield. The setup warning disappears once access is granted.

### GEEKOM / Windows (optional)
Install the patched Nuvio Desktop MSI that CI builds (`Nuvio-Desktop-DuoSync-Windows`). A DuoSync icon
appears in the system tray; click it to open the sync window.

> **Trade-off:** official Nuvio Desktop builds include private API keys (Nuvio account sync, Trakt,
> MDBList and so on) that aren't in Nuvio's public source code. A self-built copy plays everything,
> but signing in to a Nuvio account and those integrations won't work unless you add your own keys
> in `local.properties`. Add-ons you add by hand still work.

## Pair (once)
1. On the TV, open DuoSync → **Show pairing code**. A 6-digit code and a QR code appear.
2. On the phone, open DuoSync → **Scan the TV's QR code**, or **Enter the code instead**. The TV is usually
   found automatically.
3. The phone becomes the controlling device. You can change that on either device with
   **Control from this device**.

The devices remember each other. After that, they reconnect by themselves whenever both are on the same
Wi-Fi, including after a reboot or an IP address change.

## Use
Start the same episode in Nuvio on both devices, then play, pause and seek on the controlling device.

| Situation | What happens |
|---|---|
| Play / pause / seek on the controller | The other device follows, usually within half a second |
| Drift over time | Corrected with a small seek once it exceeds the threshold (default 300 ms), at most every 3 s |
| One device buffers | The controller pauses, then resumes when the other is ready (option) |
| Play/pause/seek with the follower's remote | Forwarded to the controller, so either remote works (option) |
| The two versions have different intros or ads | Use the **Timing offset** buttons (±0.1 s / ±1 s, or the slider up to ±60 s) |

**Tip:** if mouths are slightly off from the audio in your headphones, nudge the offset by 0.1 s. Each
Android device reports its position with a small, device-specific delay that software can't measure.
The offset is saved and shared by both devices.

## Build

Everything builds on GitHub Actions (`.github/workflows/build.yml`):
- `android` job: runs the sync simulation tests, then builds one APK for phone + TV.
- `nuvio-desktop-windows` job: Nuvio Desktop at the pinned commit + `duosync.patch`, packaged as an MSI.

Locally: open the folder in Android Studio, or run `gradle :core:simTest :app:assembleRelease`.

## Layout
```
core/                 shared sync engine (Kotlin, no dependencies): protocol, pairing, clock sync, drift control
  test/SimTest.kt     two simulated devices over real localhost TCP (37 checks)
app/                  Android companion app (phone + Android TV / Shield)
desktop/              code that runs inside Nuvio Desktop (player binding, tray, sync window)
nuvio-desktop-patch/  git patch for NuvioMedia/NuvioDesktop + the commit it applies to
```

## Security
Pairing uses a 6-digit code that's valid for 5 minutes. Pairing creates a random 256-bit key, sent
encrypted with a key derived from the code (AES-GCM). Every message after that carries a sequence
number and an HMAC-SHA256, so other devices on the network can't send play, pause or seek commands. The
6-digit code is the weakest point. For a home network that's reasonable, but someone recording the Wi-Fi
traffic during those 5 minutes could guess it offline.
