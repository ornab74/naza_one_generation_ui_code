# Third-party notices

Naza Cam uses the **minimal** `ffmpeg_kit_flutter_new_min` Flutter package for
local FFmpeg/FFprobe inspection and verification. The minimal package contains
core FFmpeg and deliberately does not bundle the external GPL codecs from the
Full GPL package.

The live dashcam path uses Android Camera2 surfaces, the device hardware
`MediaCodec` encoder, and `MediaMuxer`; it does not use FFmpeg software encoding.

Before distribution, retain the license and notice material shipped inside the
FFmpegKit Android archive and comply with FFmpeg and bundled-library licenses.
