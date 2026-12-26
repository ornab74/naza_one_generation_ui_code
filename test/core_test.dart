import 'package:flutter_test/flutter_test.dart';
import 'package:naza_cam/main.dart';

void main() {
  test('integer bounds are enforced', () {
    expect(asInt(-10, 5, 0, 10), 0);
    expect(asInt(99, 5, 0, 10), 10);
    expect(asInt('7', 5, 0, 10), 7);
  });

  test('preview mode excludes record-only formats', () {
    const formats = [
      VideoFormat(1920, 1080, 30, previewSupported: false),
      VideoFormat(1280, 720, 30),
    ];
    final selected = chooseCameraFormat(
      formats,
      const VideoFormat(1920, 1080, 30),
      CaptureMode.recordAndPreview,
    );
    expect(selected.id, '1280x720@30');
  });

  test('record-only mode can choose a record-only format', () {
    const formats = [
      VideoFormat(1920, 1080, 30, previewSupported: false),
      VideoFormat(1280, 720, 30),
    ];
    final selected = chooseCameraFormat(
      formats,
      const VideoFormat(1920, 1080, 30),
      CaptureMode.recordOnly,
    );
    expect(selected.id, '1920x1080@30');
  });

  test('saved rotation is normalized to quarter turns', () {
    final profile = CameraProfile.fromJson({'cameraId': '0', 'rotation': 179});
    expect(profile.rotation, 90);
  });

  test('preview mode fails closed when no preview format exists', () {
    expect(
      () => chooseCameraFormat(
        const [VideoFormat(1920, 1080, 30, previewSupported: false)],
        const VideoFormat(1920, 1080, 30),
        CaptureMode.recordAndPreview,
      ),
      throwsStateError,
    );
  });

  test('recorder understands reconnecting native state', () {
    final status = RecorderStatus.fromJson({'state': 'reconnecting'});
    expect(status.state, RecorderState.reconnecting);
    expect(status.active, isTrue);
  });
}
