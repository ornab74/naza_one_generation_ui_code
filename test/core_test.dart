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

  test('camera discovery carries concurrent peer ids', () {
    final camera = CameraInput.fromJson({
      'id': '0',
      'concurrentWith': ['1', '2'],
    });
    expect(camera.concurrentWith, ['1', '2']);
  });

  test('second camera selection persists and can be cleared', () {
    const settings = Settings(cameraId: '0', secondaryCameraId: '1');
    final restored = Settings.fromJson(settings.toJson());
    expect(restored.secondaryCameraId, '1');
    expect(restored.patch({'secondaryCameraId': null}).secondaryCameraId, isNull);
  });

  test('legacy manual rotation is preserved while new profiles use auto', () {
    final manual = CameraProfile.fromJson({'cameraId': '0', 'rotation': 90});
    expect(manual.autoRotation, isFalse);
    expect(manual.rotation, 90);
    expect(const CameraProfile(cameraId: '0').autoRotation, isTrue);
    final auto = manual.patch({'autoRotation': true});
    expect(auto.autoRotation, isTrue);
  });

  test('dual capture status exposes independent streams and seal queue', () {
    final status = RecorderStatus.fromJson({
      'state': 'recording',
      'dual': true,
      'width': 1280,
      'height': 720,
      'orientation': 90,
      'pendingSeals': 2,
      'streams': [
        {'role': 'front', 'frames': 15},
        {'role': 'rear', 'frames': 12},
      ],
    });
    expect(status.dual, isTrue);
    expect(status.orientation, 90);
    expect(status.pendingSeals, 2);
    expect(status.streams.length, 2);
  });

  test('legacy recording cannot be mislabeled as cryptographically sealed', () {
    final base = {
      'id': 'a',
      'started': '2026-12-25T00:00:00Z',
      'ended': '2026-12-25T00:01:00Z',
      'verified': true,
    };
    expect(Recording.fromJson(base).sealed, isFalse);
    expect(Recording.fromJson({...base, 'evidenceSequence': 1}).sealed, isTrue);
  });
}
