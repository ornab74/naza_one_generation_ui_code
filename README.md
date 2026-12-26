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
- GPS and microphone recording currently disabled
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
- no release INTERNET, microphone, or location permission
- repository privacy policy matching the release permission model
- FFmpegKit Minimal used only for offline verification

Audio and persistent GPS recording remain disabled until their native muxing and
encrypted sidecar implementations are complete.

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
