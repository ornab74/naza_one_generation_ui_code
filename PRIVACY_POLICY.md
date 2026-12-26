# Privacy Policy for Naza Cam

Effective date: December 25, 2026

Naza Cam is a local-first Android dashcam and local camera monitor. This policy
covers the Android application identified by `com.qroadscan.nazacam`.

## Summary

Naza Cam does not require an account and does not contain advertising,
analytics, behavioral tracking, cloud storage, or network-camera support. The
release application does not request Android Internet permission. The
developer does not operate a server that receives recordings or metadata.

## Information processed on the device

When you start capture, Naza Cam processes video from the physical camera input
you selected. It stores finalized video segments in the application's private
Android storage. It also stores local configuration and recording-index
metadata, such as camera settings, file identifiers, timestamps, sizes,
protection state, and verification state.

Application configuration and recording-index payloads are authenticated and
encrypted locally with AES-256-GCM. Keys are protected using Android secure
storage or Android Keystore facilities. Video files themselves are not
currently encrypted by this metadata layer.

The current release does not record microphone audio or persistent GPS tracks.
Those settings remain disabled until native implementations are complete.

## Permissions

- **Camera:** Used only when you select or start a local camera input.
- **Notifications:** Used to display the required foreground recording
  notification and its Stop action.
- **Foreground service:** Keeps an active dashcam session running under
  Android's foreground-service rules.
- **Wake lock:** Helps an active hardware recording finish reliably while the
  display or Flutter activity is not active.

The release build does not request Internet, microphone, precise location,
approximate location, broad file-system, or contacts permission.

## Retention and deletion

Loop-recording limits are configured on the device. When those limits require
reclamation, Naza Cam removes the oldest eligible unprotected recording first.
Protected recordings are excluded from automatic deletion. You can delete
eligible recordings in the app. Clearing the application's Android storage or
uninstalling the app removes its private data, subject to operating-system
behavior.

## Sharing

Naza Cam does not automatically transmit recordings or metadata. If you later
export or share a recording using a user-authorized Android flow, the recipient
and selected application receive the item you chose.

## Security limitations

No software can guarantee that a compromised or rooted head unit remains
secure. Anyone with access to the unlocked device, Android debugging, or
privileged manufacturer services may be able to access local video. A factory
backup camera controlled exclusively by a proprietary vehicle MCU may also be
outside Naza Cam's control.

## Changes

This policy should be updated whenever permissions, networking, audio, GPS,
export, cloud, analytics, or data-retention behavior changes.

## Source and support

Source repository:
`https://github.com/ornab74/naza_one_generation_ui_code`
