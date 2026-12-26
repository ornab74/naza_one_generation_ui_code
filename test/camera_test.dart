import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:naza_cam/main.dart';

CameraInput camera(
  String id, {
  List<String> pairs = const [],
  List<String> trials = const [],
  List<VideoFormat> formats = const [
    VideoFormat(1920, 1080, 60),
    VideoFormat(1280, 720, 25),
    VideoFormat(640, 480, 20),
  ],
}) {
  return CameraInput.fromJson({
    'id': id,
    'name': 'Camera $id',
    'connected': true,
    'recordingSupported': true,
    'previewSupported': formats.any((f) => f.previewSupported),
    'formats': formats.map((f) => f.toJson()).toList(),
    'concurrentWith': pairs,
    'trialWith': trials,
  });
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  late DriveController controller;

  setUp(() {
    controller = DriveController()
      ..cameras = [camera('0', trials: ['1']), camera('1')]
      ..settings = const Settings(cameraId: '0', mode: CaptureMode.recordAndPreview);
  });

  tearDown(() => controller.dispose());

  test('an unlisted pair is selectable but never added implicitly', () {
    expect(controller.concurrentCandidates.single.id, '1');
    expect(controller.isTrial('1'), isTrue);
    expect(controller.recordingConfiguration().containsKey('secondary'), isFalse);
    controller.settings = controller.settings.patch({'secondaryCameraId': '1'});
    expect(controller.recordingConfiguration, throwsStateError);
    controller.settings = controller.settings.patch({'tryUnlistedPair': true});
    final restored = Settings.fromJson(controller.settings.toJson());
    expect(restored.tryUnlistedPair, isTrue);
    final config = controller.recordingConfiguration();
    expect(config['tryUnlistedPair'], isTrue);
    expect(config['secondary']['cameraId'], '1');
    expect(config['fallbackFormat']['width'], 640);
    expect(config['secondary']['fallbackFormat']['height'], 480);
    expect(restored.patch({'cameraId': '2'}).tryUnlistedPair, isFalse);
    expect(restored.patch({'secondaryCameraId': null}).tryUnlistedPair, isFalse);
  });

  test('listed pairs take priority and respect separate profiles', () {
    controller.cameras = [
      camera('0', pairs: ['2'], trials: ['1']),
      camera('1'),
      camera('2'),
    ];
    controller.settings = controller.settings.patch({'secondaryCameraId': '2'});
    controller.profiles['2'] = const CameraProfile(
      cameraId: '2',
      autoRotation: false,
      rotation: 180,
    );
    expect(controller.concurrentCandidates.first.id, '2');
    final config = controller.recordingConfiguration();
    expect(config['tryUnlistedPair'], isFalse);
    expect(config['autoRotation'], isTrue);
    expect(config['format']['height'], 720);
    expect(config['secondary']['rotation'], 180);
    expect(config['secondary']['autoRotation'], isFalse);
    expect(config['secondary']['mode'], 'recordAndPreview');
  });

  test('missing and oversized cameras cannot be selected for a trial', () {
    controller.cameras = [
      camera('0', trials: ['1', '2']),
      camera('1', formats: const [VideoFormat(1920, 1080, 30)]),
    ];
    controller.settings = controller.settings.patch({
      'secondaryCameraId': '2',
      'tryUnlistedPair': true,
    });
    expect(controller.concurrentCandidates, isEmpty);
    expect(controller.recordingConfiguration, throwsStateError);
  });

  test('a record-only second camera still records alongside a preview', () {
    controller.cameras = [
      camera('0', pairs: ['1']),
      camera('1', formats: const [VideoFormat(640, 480, 30, previewSupported: false)]),
    ];
    controller.settings = controller.settings.patch({'secondaryCameraId': '1'});
    final config = controller.recordingConfiguration();
    expect(config['mode'], 'recordAndPreview');
    expect(config['secondary']['mode'], 'recordOnly');
    expect(config['secondary']['fallbackFormat']['fps'], 30);
  });

  test('single preview uses corrected texture dimensions and angle', () {
    final status = RecorderStatus.fromJson({
      'state': 'previewing',
      'texture': 0,
      'preview': true,
      'orientation': 0,
      'previewOrientation': 270,
      'width': 1280,
      'height': 720,
      'previewSwapDimensions': true,
    });
    expect(status.feeds.single.quarterTurns, 3);
    expect(status.feeds.single.width, 720);
    expect(status.feeds.single.height, 1280);
    expect(status.orientation, 0);
    expect(const CameraProfile(cameraId: '0').mirrorHorizontal, isFalse);
  });

  testWidgets('dual preview draws each texture once with its own angle', (tester) async {
    controller.recorder = RecorderStatus.fromJson({
      'state': 'recording',
      'dual': true,
      'preview': true,
      'texture': 10,
      'streams': [
        {'cameraId': '0', 'texture': 10, 'preview': true, 'previewOrientation': 270},
        {'cameraId': '1', 'texture': 11, 'preview': true, 'previewOrientation': 90, 'previewMirrored': true},
      ],
    });
    final preview = DrivePage(controller: controller).preview();
    await tester.pumpWidget(Directionality(
      textDirection: TextDirection.ltr,
      child: SizedBox(width: 700, height: 200, child: preview),
    ));
    expect(tester.widgetList<Texture>(find.byType(Texture)).map((t) => t.textureId), [10, 11]);
    expect(tester.widgetList<RotatedBox>(find.byType(RotatedBox)).map((t) => t.quarterTurns), [3, 1]);
    expect(controller.recorder.feeds.last.mirrored, isTrue);
  });
}
