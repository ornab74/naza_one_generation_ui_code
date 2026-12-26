# Privacy Policy for Naza Cam

Effective date: December 25, 2026

Naza Cam is a local-first Android dashcam and local camera monitor identified by
`com.qroadscan.nazacam`. It has no account requirement, ads, analytics, cloud
camera feature, or developer-operated recording server. The release application
does not request Android Internet permission.

## Local processing

Naza Cam processes the physical camera or supported concurrent pair selected by
the user. Camera configuration and the recording index are authenticated and
encrypted locally with AES-256-GCM using Android secure storage or Keystore.

New completed clips are encrypted in private app storage in authenticated
AES-256-GCM chunks with a fresh per-file key wrapped by Android Keystore. A
SHA-256 digest of the original MP4, camera identity, session ID, dimensions,
requested frame rate, codec, orientation, and device-clock timestamps are
included in an ECDSA P-256 signed, hash-linked evidence ledger. The ledger is
private app data but its signed manifests are not themselves encrypted.
Existing clips from older versions remain legacy recordings and do not acquire
retroactive proof of their capture time.

During capture and until sealing succeeds, temporary MP4 data exists in private
storage. Interrupted or failed seals may leave unsealed recovery files; these
are not represented as verified evidence. The app does not record microphone
audio or persistent GPS tracks.

## Permissions

- Camera: local camera capture and preview.
- Foreground service / camera foreground service: active recording and completion.
- Notifications: recording status and Stop action.
- Wake lock: bounded recording work.

The release does not request Internet, microphone, precise or approximate
location, broad storage, or contacts permission.

## Retention

The loop removes the oldest eligible unlocked recordings when space or retention
limits require it. All newly finalized clips receive cryptographic protection;
incident locks separately exclude selected videos from automatic deletion.
Signed deletion authorizations remain in the ledger. Missing sealed media
is not silently reclassified as an unsigned legacy clip. Clearing application
storage or uninstalling removes private data and may destroy the keys needed to
decrypt recordings.

## Playback and user-initiated exports

For playback, normal sharing and saving, an explicitly requested MP4 copy is
decrypted to private temporary storage. A selected sharing app receives access
only to the requested export via a temporary read-only URI. Save uses the Android
document picker. Playback copies are removed when playback finishes; share or
interrupted export copies are eligible for cleanup on later media operations
after 24 hours. A saved or shared copy is outside Naza Cam's control.

A signed evidence ZIP contains the selected original MP4, the public verification
key, the signed ledger, and a checkpoint. The ledger contains identifiers and
timestamps of other recorded or deleted clips, but not their video content.
Exports are intentionally portable plaintext MP4/ZIP files; recipients are
responsible for storing them securely.

## Limitations

Encryption and signatures make modifications detectable; they do not guarantee
immunity from a rooted or compromised Android system, deletion, key misuse,
camera interference, or total local rollback. Separately trusted key fingerprints
and checkpoints strengthen verification. Device-clock timestamps are not trusted
third-party timestamps. Hardware-backed Keystore availability depends on the
device. Proprietary vehicle MCU/AHD/CVBS cameras may not be exposed to Camera2.

## Source

https://github.com/ornab74/naza_one_generation_ui_code
