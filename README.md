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
- optional GPS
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
