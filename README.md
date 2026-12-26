# Naza Cam

Android automotive dashcam and backup-camera monitor.

## Android ID

`com.qroadscan.nazacam`

## Architecture

- Flutter automotive UI
- Android Camera2
- GPU-backed Flutter texture preview
- MediaCodec hardware H.265 / H.264
- MediaMuxer segmented MP4 recording
- FFmpegKit verification
- adaptive loop storage
- protected incidents
- encrypted metadata
- AES-256-GCM
- Android Keystore
- SQLite
- Optional on-device GPS mileage and clip telemetry
- thermal / RAM / disk monitoring
- no network camera support

## GitHub Actions signing

Repository secrets:

- `ANDROID_KEYSTORE_B64`
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

The JKS is reconstructed only inside the GitHub Actions runner.

## Output

`build/app/outputs/bundle/release/app-release.aab`

## Hardware limitation

Standard Android Camera2 devices are supported by the native engine.

A factory backup camera attached directly to a proprietary head-unit MCU,
AHD decoder or CVBS decoder may not appear in Android Camera2. Such hardware
requires the head-unit manufacturer's Android API/SDK or another supported
local hardware interface.

Network cameras are intentionally unsupported.

## Runtime hardening

- Android Camera2 capability-checked local inputs only
- hardware MediaCodec H.265/H.264 with H.264 fallback
- keyframe-aligned segmented MediaMuxer recording
- EOS drain before final segment close
- Android Keystore AES-GCM encrypted recording index
- bounded loop-storage accounting with protected incidents
- foreground camera service with a notification Stop action
- no release INTERNET, microphone or background location permission
- repository privacy policy matching the release permission model
- FFmpegKit Minimal used only for offline verification

Microphone recording remains disabled.

## Mileage and GPS in 1.3

Open Mileage, set a driver, vehicle, platform and tax-year start month under
Trip settings, then tap Start trip. Manual is the default. The other modes
start tracking when the app opens or pair it with dashcam recording.
Grant precise location while using the app. Pause and resume from Mileage
or the trip notification. Finish trip stops tracking. A paired trip ends with
recording. A trip already started by hand remains independent.

Tap a date and review a trip to set business or personal use, destination,
purpose and optional odometer readings. New trips start in Review. Today,
running, tax-year and lifetime totals include the live trip. Reports cover
finished trips. The tax year starts January 1 by default. Overnight mileage is
split by the local day of each GPS distance update. Check flagged gaps against
your records and keep separate total vehicle odometer readings for the year.

Save PDF or CSV for the selected year. Share CSV or Share all years CSV opens
the same Android share sheet used for videos. Choose a trusted cloud destination
and check that the upload completes. CSV is a portable record of mileage and
trip details. It excludes GPS coordinates, footage and encryption keys.
Paired clip GPS data can be saved separately from the video menu. Exported
files are unencrypted. Trip deletion removes associated GPS samples.

Distance uses device GPS without a network service. A pause or a signal gap
over 30 seconds breaks the distance calculation until a fresh position arrives.
Interrupted trips retain the last encrypted checkpoint and require review.

## Naza Cam 1.2 evidence and concurrent capture

- On Android 11 or later, open Cameras and select a primary and a second
  camera. Record + display shows both feeds when supported. Record only uses
  fewer camera outputs. Dual recording needs two hardware encoders.
- Android-listed pairs are checked with the exact output surfaces. The app
  tries up to 720p per camera, then a lower load and, if needed, only the
  primary preview. Both cameras still record independent clips.
- “Try dual” identifies an unlisted front/rear pair. Selecting one explicitly
  permits a low-resolution attempt with public Camera2 IDs. Start capture
  on Drive. Both cameras must open and send video before REC appears. If the
  phone refuses, switch back to one camera. A phone's built-in camera app
  may have options that Android does not expose to third-party apps.
- Leave each camera's orientation on Automatic for either landscape mount.
  If the display flips, the preview adjusts immediately and new MP4 segments
  begin at the next keyframes. A manual angle overrides automatic rotation.
  Mirror switches affect the display only. For older upside-down clips,
  tap the player and select Rotate 180°. This leaves the file unchanged.
- Library: stop capture while parked and wait for pending seals. Play, Share MP4,
  Save MP4, and signed evidence ZIP actions are available. Old clips remain
  playable but are labeled legacy. Incident locks are separate from encryption.
- New clips: MP4 finalized, then encrypted with per-file AES-256-GCM in 256 KiB
  chunks. Per-file keys are wrapped by Android Keystore; an ECDSA P-256 Keystore
  key signs SHA-256-linked ledger entries. Sealing runs on a serial bounded
  worker. A failed seal preserves recovery data; interrupted or unsealed clips
  are not evidence-verified. The original file is removed only after the sealed
  recording and index commit.
- Evidence ZIP: contains one original MP4, the complete signed metadata ledger,
  public key, and current checkpoint. Verify offline using
  `python3 tools/verify_evidence.py evidence.zip` (Python 3 and OpenSSL).
  Pin the public-key fingerprint and checkpoint separately when possible.
  The signed ledger records authorized deletion; it cannot alone prove a
  privileged attacker did not roll back all local state. Device-clock timestamps
  are not independently authenticated. Exports are not encrypted for recipients.
- Do not operate library playback or export while driving. Use the factory
  backup-camera safety display when reversing; Android camera access can be
  interrupted by the vehicle or system.

### Camera regression checks

Run `flutter test` for camera selection, profile and preview tests. For the
sensor, display and MP4 angle checks, run these commands from the project root.

```sh
mkdir -p build/camera-tests
javac -d build/camera-tests android/app/src/main/java/com/qroadscan/nazacam/CameraOrientation.java tools/CameraOrientationTest.java
java -cp build/camera-tests com.qroadscan.nazacam.CameraOrientationTest
```
