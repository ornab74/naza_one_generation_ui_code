# Privacy Policy for Naza Cam

Effective December 26, 2026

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
are not represented as verified evidence. The app does not record microphone audio.

## Optional mileage and GPS

Tracking is off by default. Start a trip manually, choose to start when the app
opens, or link tracking to recording. While tracking, the location foreground
service can keep measuring distance when the display is off or another app is
visible. Pause removes location updates. Finish trip ends tracking. Stopping
the camera ends a trip it started and leaves a manually started trip running.

Mileage-only mode uses precise fixes in memory and retains distances by local
date, times, gap and pause counts, and user-entered trip details. When camera
pairing is on, the app also saves time, coordinates, accuracy and available speed
for paired recordings. These samples are stored separately from the original
video and its evidence ledger. Trip details and paired samples are encrypted
with AES-256-GCM before storage in SQLite, with a separate Android Keystore key.
The database schema, random row identifiers and relationships remain visible.
Naza Cam does not sign into, read from or send data to delivery services.

## Permissions

- Camera: local camera capture and preview.
- Foreground service / camera foreground service: active recording and completion.
- Optional precise and approximate location permissions support the Android
  permission prompt. Distance tracking requires precise access.
- The location foreground service supports trips started from the app.
- Notifications show camera or mileage status and controls.
- Wake lock: bounded recording work.

The release does not request Internet, microphone, background location,
broad storage or contacts permission.

## Retention

The loop removes the oldest eligible unlocked recordings when space or retention
limits require it. All newly finalized clips receive cryptographic protection;
incident locks separately exclude selected videos from automatic deletion.
Signed deletion authorizations remain in the ledger. Missing sealed media
is not silently reclassified as an unsigned legacy clip. Clearing application
storage or uninstalling removes private data and may destroy the keys needed to
decrypt recordings.

Trip history is independent of the camera loop. Deleting a trip also removes
its paired GPS samples. Deleting a video alone does not remove mileage or GPS
records. Clearing app data or uninstalling can erase all local trip data.

## Playback and user-initiated exports

For playback, normal sharing and saving, an explicitly requested MP4 copy is
decrypted to private temporary storage. A selected sharing app receives access
only to the requested export via a temporary read-only URI. Save uses the Android
document picker. Playback copies are removed when playback finishes; share or
interrupted export copies are eligible for cleanup on later media operations
after 24 hours. A saved or shared copy is outside Naza Cam's control.

Mileage PDFs and CSVs include trip details and distances. Coordinates are
excluded from these reports. A separate clip GPS CSV includes precise coordinates.
Reports are unencrypted portable files. Saving uses the system picker and
sharing grants a temporary read-only file link to the chosen app, which may
upload a copy under its own privacy terms. The app does not automatically sync.
Temporary reports use the same export cache and cleanup policy as videos.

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
