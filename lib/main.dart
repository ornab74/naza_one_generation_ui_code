import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:math' as math;

import 'package:cryptography/cryptography.dart';
import 'package:ffmpeg_kit_flutter_new_min/ffmpeg_kit.dart';
import 'package:ffmpeg_kit_flutter_new_min/ffprobe_kit.dart';
import 'package:ffmpeg_kit_flutter_new_min/return_code.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:geolocator/geolocator.dart';
import 'package:path_provider/path_provider.dart';
import 'package:permission_handler/permission_handler.dart';
import 'package:sqlite3/sqlite3.dart' as sqlite;

part 'mileage.dart';

// =============================================================================
// CONSTANTS
// =============================================================================

abstract final class App {
  static const name = 'Naza Cam';
  static const version = '1.3.0';

  static const nativeChannel = 'naza.cam/native';
  static const eventChannel = 'naza.cam/events';

  static const protocol = 1;

  static const mib = 1024 * 1024;
  static const gib = 1024 * mib;

  static const secureKey = 'naza.cam.metadata.key.v1';

  static const maxEncryptedPayload = 1024 * 1024;

  static const monitorInterval = Duration(seconds: 10);
}

abstract final class ColorsX {
  static const bg = Color(0xFF070A0E);
  static const surface = Color(0xFF101720);
  static const elevated = Color(0xFF192430);
  static const border = Color(0xFF283644);

  static const cyan = Color(0xFF49DDE8);
  static const green = Color(0xFF4CE2A8);
  static const amber = Color(0xFFFFC46B);
  static const red = Color(0xFFFF526D);

  static const text = Color(0xFFF1F6FC);
  static const muted = Color(0xFF8C9BAD);
}

// =============================================================================
// HELPERS
// =============================================================================

int asInt(
  Object? value,
  int fallback, [
  int minimum = 0,
  int maximum = 0x7FFFFFFFFFFFFFFF,
]) {
  final parsed = value is num
      ? value.toInt()
      : int.tryParse(value?.toString() ?? '');

  return (parsed ?? fallback).clamp(minimum, maximum).toInt();
}

double? asDouble(Object? value) {
  if (value is num && value.isFinite) {
    return value.toDouble();
  }
  return null;
}

Map<String, dynamic> asMap(Object? value) {
  if (value is! Map) {
    throw const FormatException('Expected structured response');
  }
  return Map<String, dynamic>.from(value);
}

T enumValue<T extends Enum>(List<T> values, Object? value, T fallback) {
  for (final item in values) {
    if (item.name == value) return item;
  }
  return fallback;
}

String bytesLabel(int value) {
  if (value < 0) return 'Unavailable';

  if (value >= App.gib) {
    return '${(value / App.gib).toStringAsFixed(2)} GiB';
  }

  if (value >= App.mib) {
    return '${(value / App.mib).toStringAsFixed(1)} MiB';
  }

  if (value >= 1024) {
    return '${(value / 1024).toStringAsFixed(1)} KiB';
  }

  return '$value B';
}

String durationLabel(Duration value) {
  final seconds = math.max(0, value.inSeconds);

  final h = seconds ~/ 3600;
  final m = seconds ~/ 60 % 60;
  final s = seconds % 60;

  return '${h.toString().padLeft(2, '0')}:'
      '${m.toString().padLeft(2, '0')}:'
      '${s.toString().padLeft(2, '0')}';
}

String dateLabel(DateTime value) {
  final d = value.toLocal();

  return '${d.year}-'
      '${d.month.toString().padLeft(2, '0')}-'
      '${d.day.toString().padLeft(2, '0')} '
      '${d.hour.toString().padLeft(2, '0')}:'
      '${d.minute.toString().padLeft(2, '0')}:'
      '${d.second.toString().padLeft(2, '0')}';
}

String pathJoin(String a, String b) => '$a${Platform.pathSeparator}$b';

// =============================================================================
// SERIAL EXECUTOR
// =============================================================================

class SerialExecutor {
  Future<void> _tail = Future<void>.value();

  Future<T> run<T>(Future<T> Function() action) {
    final completer = Completer<T>();

    _tail = _tail.then((_) async {
      try {
        completer.complete(await action());
      } catch (error, stack) {
        completer.completeError(error, stack);
      }
    });

    return completer.future;
  }
}

// =============================================================================
// ENUMS
// =============================================================================

enum Page { drive, mileage, cameras, library, storage, settings, diagnostics }

enum CaptureMode { recordOnly, recordAndPreview, previewOnly }

enum Codec { automatic, hevc, avc }

enum Quality { endurance, economy, balanced, detail, maximum, custom }

enum InputType { camera2, externalCamera, usbUvc, vendor, unknown }

enum RecorderState {
  idle,
  starting,
  recording,
  previewing,
  reconnecting,
  stopping,
  failed,
}

enum ThermalState { unknown, normal, warm, hot, critical }

enum DiskPressure { unknown, normal, elevated, severe, critical }

// =============================================================================
// VIDEO FORMAT
// =============================================================================

class VideoFormat {
  final int width;
  final int height;
  final int fps;
  final bool previewSupported;

  const VideoFormat(
    this.width,
    this.height,
    this.fps, {
    this.previewSupported = true,
  });

  factory VideoFormat.fromJson(Map<String, dynamic> json) {
    return VideoFormat(
      asInt(json['width'], 1280, 160, 7680),
      asInt(json['height'], 720, 120, 4320),
      asInt(json['fps'], 25, 1, 120),
      previewSupported: json['previewSupported'] != false,
    );
  }

  String get id => '${width}x$height@$fps';

  String get label => '$width × $height · $fps FPS';

  bool get dualCompatible =>
      math.max(width, height) <= 1280 &&
      math.min(width, height) <= 720 &&
      fps <= 30;

  Map<String, dynamic> toJson() => {
    'width': width,
    'height': height,
    'fps': fps,
    'previewSupported': previewSupported,
  };
}

class EncodingProfile {
  final VideoFormat format;
  final int hevcBitrate;
  final int avcBitrate;

  const EncodingProfile({
    required this.format,
    required this.hevcBitrate,
    required this.avcBitrate,
  });
}

const qualityProfiles = {
  Quality.endurance: EncodingProfile(
    format: VideoFormat(640, 360, 15),
    hevcBitrate: 450000,
    avcBitrate: 750000,
  ),
  Quality.economy: EncodingProfile(
    format: VideoFormat(854, 480, 20),
    hevcBitrate: 850000,
    avcBitrate: 1300000,
  ),
  Quality.balanced: EncodingProfile(
    format: VideoFormat(1280, 720, 25),
    hevcBitrate: 1800000,
    avcBitrate: 3000000,
  ),
  Quality.detail: EncodingProfile(
    format: VideoFormat(1920, 1080, 30),
    hevcBitrate: 4000000,
    avcBitrate: 6000000,
  ),
  Quality.maximum: EncodingProfile(
    format: VideoFormat(1920, 1080, 30),
    hevcBitrate: 8000000,
    avcBitrate: 12000000,
  ),
};

VideoFormat chooseCameraFormat(
  List<VideoFormat> formats,
  VideoFormat target,
  CaptureMode mode,
) {
  final candidates = formats
      .where((format) {
        return mode == CaptureMode.recordOnly || format.previewSupported;
      })
      .toList(growable: false);

  if (candidates.isEmpty) {
    throw StateError(
      mode == CaptureMode.recordOnly
          ? 'The selected camera has no recordable formats.'
          : 'The selected camera has no format that supports live preview.',
    );
  }

  double score(VideoFormat format) {
    final targetPixels = math.max(1, target.width * target.height);
    final pixels = format.width * format.height;
    final pixelDelta = (pixels - targetPixels).abs() / targetPixels;
    final targetAspect = target.width / math.max(1, target.height);
    final aspect = format.width / math.max(1, format.height);
    final aspectDelta = (aspect - targetAspect).abs();
    final fpsDelta = (format.fps - target.fps).abs() / math.max(1, target.fps);
    return pixelDelta * 8 + aspectDelta * 5 + fpsDelta * 3;
  }

  final ordered = [...candidates]..sort((a, b) => score(a).compareTo(score(b)));
  return ordered.first;
}

// =============================================================================
// CAMERA
// =============================================================================

class CameraInput {
  final String id;
  final String name;
  final InputType type;

  final bool connected;
  final bool rearFacing;
  final bool recording;
  final bool preview;

  final List<VideoFormat> formats;
  final List<String> concurrentWith;
  final List<String> trialWith;

  const CameraInput({
    required this.id,
    required this.name,
    required this.type,
    required this.connected,
    required this.rearFacing,
    required this.recording,
    required this.preview,
    required this.formats,
    this.concurrentWith = const [],
    this.trialWith = const [],
  });

  factory CameraInput.fromJson(Map<String, dynamic> json) {
    return CameraInput(
      id: json['id']?.toString() ?? '',
      name: json['name']?.toString() ?? 'Camera',
      type: enumValue(InputType.values, json['type'], InputType.unknown),
      connected: json['connected'] == true,
      rearFacing: json['rearFacing'] == true,
      recording: json['recordingSupported'] == true,
      preview: json['previewSupported'] == true,
      concurrentWith: (json['concurrentWith'] as List? ?? [])
          .map((id) => id.toString())
          .toList(),
      trialWith: (json['trialWith'] as List? ?? [])
          .map((id) => id.toString())
          .toList(),
      formats: (json['formats'] as List? ?? [])
          .whereType<Map>()
          .map((e) => VideoFormat.fromJson(asMap(e)))
          .toList(),
    );
  }

  String get typeLabel {
    switch (type) {
      case InputType.camera2:
        return 'Android Camera2';
      case InputType.externalCamera:
        return 'Android external camera';
      case InputType.usbUvc:
        return 'USB / UVC';
      case InputType.vendor:
        return 'Manufacturer camera';
      case InputType.unknown:
        return 'Unknown';
    }
  }
}

// =============================================================================
// CAMERA PROFILE
// =============================================================================

class CameraProfile {
  final String cameraId;
  final String? formatId;

  final Codec codec;
  final Quality quality;

  final int customBitrateKbps;

  final int rotation;
  final bool autoRotation;
  final bool mirrorHorizontal;
  final bool mirrorVertical;
  final bool reconnect;

  const CameraProfile({
    required this.cameraId,
    this.formatId,
    this.codec = Codec.automatic,
    this.quality = Quality.balanced,
    this.customBitrateKbps = 1800,
    this.rotation = 0,
    this.autoRotation = true,
    this.mirrorHorizontal = false,
    this.mirrorVertical = false,
    this.reconnect = true,
  });

  factory CameraProfile.fromJson(Map<String, dynamic> json) {
    return CameraProfile(
      cameraId: json['cameraId']?.toString() ?? '',
      formatId: json['formatId']?.toString(),
      codec: enumValue(Codec.values, json['codec'], Codec.automatic),
      quality: enumValue(Quality.values, json['quality'], Quality.balanced),
      customBitrateKbps: asInt(json['customBitrateKbps'], 1800, 200, 30000),
      rotation: asInt(json['rotation'], 0, 0, 270) ~/ 90 * 90,
      autoRotation: json['autoRotation'] == true ||
          (json['autoRotation'] == null && asInt(json['rotation'], 0) == 0),
      mirrorHorizontal: json['mirrorHorizontal'] == true,
      mirrorVertical: json['mirrorVertical'] == true,
      reconnect: json['reconnect'] != false,
    );
  }

  Map<String, dynamic> toJson() => {
    'cameraId': cameraId,
    'formatId': formatId,
    'codec': codec.name,
    'quality': quality.name,
    'customBitrateKbps': customBitrateKbps,
    'rotation': rotation,
    'autoRotation': autoRotation,
    'mirrorHorizontal': mirrorHorizontal,
    'mirrorVertical': mirrorVertical,
    'reconnect': reconnect,
  };

  CameraProfile patch(Map<String, dynamic> changes) {
    return CameraProfile.fromJson({...toJson(), ...changes});
  }
}

// =============================================================================
// SETTINGS
// =============================================================================

class Settings {
  final String? cameraId;
  final String? secondaryCameraId;
  final bool tryUnlistedPair;

  final CaptureMode mode;

  final int storageBytes;
  final int reserveBytes;
  final int retentionHours;
  final int segmentSeconds;

  final bool adaptiveQuality;
  final bool adaptiveRetention;

  final MileagePrefs mileage;
  bool get gps => mileage.mode == 'camera';
  final bool audio;
  final bool thermalProtection;
  final bool autoStart;
  final bool keepAwake;

  const Settings({
    this.cameraId,
    this.secondaryCameraId,
    this.tryUnlistedPair = false,
    this.mode = CaptureMode.recordOnly,
    this.storageBytes = 16 * App.gib,
    this.reserveBytes = 2 * App.gib,
    this.retentionHours = 72,
    this.segmentSeconds = 60,
    this.adaptiveQuality = true,
    this.adaptiveRetention = true,
    this.mileage = const MileagePrefs(),
    this.audio = false,
    this.thermalProtection = true,
    this.autoStart = false,
    this.keepAwake = true,
  });

  factory Settings.fromJson(Map<String, dynamic> json) {
    return Settings(
      cameraId: json['cameraId']?.toString(),
      secondaryCameraId: json['secondaryCameraId']?.toString(),
      tryUnlistedPair: json['secondaryCameraId'] != null &&
          json['tryUnlistedPair'] == true,
      mode: enumValue(CaptureMode.values, json['mode'], CaptureMode.recordOnly),
      storageBytes: asInt(
        json['storageBytes'],
        16 * App.gib,
        512 * App.mib,
        2048 * App.gib,
      ),
      reserveBytes: asInt(
        json['reserveBytes'],
        2 * App.gib,
        256 * App.mib,
        128 * App.gib,
      ),
      retentionHours: asInt(json['retentionHours'], 72, 1, 720),
      segmentSeconds: asInt(json['segmentSeconds'], 60, 30, 300),
      adaptiveQuality: json['adaptiveQuality'] != false,
      adaptiveRetention: json['adaptiveRetention'] != false,
      mileage: MileagePrefs.fromJson(json['mileage'] ?? const {}),
      audio: json['audio'] == true,
      thermalProtection: json['thermalProtection'] != false,
      autoStart: json['autoStart'] == true,
      keepAwake: json['keepAwake'] != false,
    );
  }

  Map<String, dynamic> toJson() => {
    'cameraId': cameraId,
    'secondaryCameraId': secondaryCameraId,
    'tryUnlistedPair': tryUnlistedPair,
    'mode': mode.name,
    'storageBytes': storageBytes,
    'reserveBytes': reserveBytes,
    'retentionHours': retentionHours,
    'segmentSeconds': segmentSeconds,
    'adaptiveQuality': adaptiveQuality,
    'adaptiveRetention': adaptiveRetention,
    'mileage': mileage.toJson(),
    'audio': audio,
    'thermalProtection': thermalProtection,
    'autoStart': autoStart,
    'keepAwake': keepAwake,
  };

  Settings patch(Map<String, dynamic> changes) {
    return Settings.fromJson({
      ...toJson(),
      if (changes.containsKey('cameraId') || changes.containsKey('secondaryCameraId'))
        'tryUnlistedPair': false,
      ...changes,
    });
  }
}

// =============================================================================
// ENCRYPTED SQLITE VAULT
// =============================================================================

class EncryptedVault {
  final FlutterSecureStorage secure = const FlutterSecureStorage(
    aOptions: AndroidOptions(resetOnError: false, migrateWithBackup: true),
  );

  final AesGcm cipher = AesGcm.with256bits();

  sqlite.Database? db;
  SecretKey? key;

  final SerialExecutor serial = SerialExecutor();

  Future<void> open() async {
    if (db != null) return;

    final support = await getApplicationSupportDirectory();

    final directory = Directory(pathJoin(support.path, 'vault'));

    await directory.create(recursive: true);

    final databasePath = pathJoin(directory.path, 'metadata.sqlite3');

    final existed = await File(databasePath).exists();

    final encoded = await secure.read(key: App.secureKey);

    if (existed && encoded == null) {
      throw StateError('Encrypted database exists but its key is unavailable.');
    }

    if (encoded == null) {
      final generated = await cipher.newSecretKey();
      final bytes = await generated.extractBytes();

      await secure.write(key: App.secureKey, value: base64Encode(bytes));

      key = generated;
    } else {
      final bytes = base64Decode(encoded);

      if (bytes.length != 32) {
        throw StateError('Invalid metadata encryption key.');
      }

      key = SecretKey(bytes);
    }

    final database = sqlite.sqlite3.open(databasePath);

    database.select('PRAGMA journal_mode=WAL');
    database.select('PRAGMA synchronous=FULL');
    database.select('PRAGMA secure_delete=ON');
    database.select('PRAGMA busy_timeout=5000');

    database.execute('''
      CREATE TABLE IF NOT EXISTS records(
        namespace TEXT NOT NULL,
        record_id TEXT NOT NULL,
        nonce BLOB NOT NULL,
        ciphertext BLOB NOT NULL,
        mac BLOB NOT NULL,
        PRIMARY KEY(namespace, record_id)
      ) WITHOUT ROWID
    ''');

    db = database;
  }

  List<int> aad(String namespace, String id) {
    return utf8.encode(jsonEncode(['naza-cam', 1, namespace, id]));
  }

  Future<void> write(String namespace, String id, Map<String, dynamic> value) {
    return serial.run(() async {
      if (db == null || key == null) {
        throw StateError('Vault unavailable');
      }

      final plaintext = Uint8List.fromList(utf8.encode(jsonEncode(value)));

      if (plaintext.length > App.maxEncryptedPayload) {
        throw StateError('Encrypted record too large');
      }

      try {
        final box = await cipher.encrypt(
          plaintext,
          secretKey: key!,
          nonce: cipher.newNonce(),
          aad: aad(namespace, id),
        );

        db!.execute(
          '''
          INSERT INTO records
            (namespace, record_id, nonce, ciphertext, mac)
          VALUES (?, ?, ?, ?, ?)
          ON CONFLICT(namespace, record_id)
          DO UPDATE SET
            nonce=excluded.nonce,
            ciphertext=excluded.ciphertext,
            mac=excluded.mac
          ''',
          [
            namespace,
            id,
            Uint8List.fromList(box.nonce),
            Uint8List.fromList(box.cipherText),
            Uint8List.fromList(box.mac.bytes),
          ],
        );
      } finally {
        plaintext.fillRange(0, plaintext.length, 0);
      }
    });
  }

  Future<Map<String, dynamic>?> read(String namespace, String id) {
    return serial.run(() async {
      if (db == null || key == null) {
        throw StateError('Vault unavailable');
      }

      final rows = db!.select(
        '''
        SELECT nonce,ciphertext,mac
        FROM records
        WHERE namespace=? AND record_id=?
        LIMIT 1
        ''',
        [namespace, id],
      );

      if (rows.isEmpty) return null;

      final row = rows.first;

      final plaintext = Uint8List.fromList(
        await cipher.decrypt(
          SecretBox(
            row['ciphertext'] as Uint8List,
            nonce: row['nonce'] as Uint8List,
            mac: Mac(row['mac'] as Uint8List),
          ),
          secretKey: key!,
          aad: aad(namespace, id),
        ),
      );

      try {
        return asMap(jsonDecode(utf8.decode(plaintext)));
      } finally {
        plaintext.fillRange(0, plaintext.length, 0);
      }
    });
  }

  Future<void> close() async {
    db?.close();
    db = null;
    key = null;
  }
}

// =============================================================================
// TELEMETRY
// =============================================================================

class Telemetry {
  final int freeBytes;
  final int totalBytes;

  final int availableRam;
  final int totalRam;

  final double? cpu;
  final double? temperature;

  final ThermalState thermal;

  const Telemetry({
    this.freeBytes = -1,
    this.totalBytes = -1,
    this.availableRam = -1,
    this.totalRam = -1,
    this.cpu,
    this.temperature,
    this.thermal = ThermalState.unknown,
  });

  factory Telemetry.fromJson(Map<String, dynamic> json) {
    return Telemetry(
      freeBytes: asInt(json['freeBytes'], -1, -1),
      totalBytes: asInt(json['totalBytes'], -1, -1),
      availableRam: asInt(json['availableRam'], -1, -1),
      totalRam: asInt(json['totalRam'], -1, -1),
      cpu: asDouble(json['cpu']),
      temperature: asDouble(json['temperature']),
      thermal: enumValue(
        ThermalState.values,
        json['thermal'],
        ThermalState.unknown,
      ),
    );
  }
}

// =============================================================================
// STORAGE
// =============================================================================

class StorageStatus {
  final int recordings;
  final int protected;
  final int free;
  final int count;
  final int pendingSeals;
  final int missingSealed;

  final DiskPressure pressure;

  const StorageStatus({
    this.recordings = 0,
    this.protected = 0,
    this.free = -1,
    this.count = 0,
    this.pendingSeals = 0,
    this.missingSealed = 0,
    this.pressure = DiskPressure.unknown,
  });

  factory StorageStatus.fromJson(Map<String, dynamic> json) {
    return StorageStatus(
      recordings: asInt(json['recordingBytes'], 0),
      protected: asInt(json['protectedBytes'], 0),
      free: asInt(json['freeBytes'], -1, -1),
      count: asInt(json['segmentCount'], 0),
      pendingSeals: asInt(json['pendingSeals'], 0),
      missingSealed: asInt(json['missingSealed'], 0),
      pressure: enumValue(
        DiskPressure.values,
        json['pressure'],
        DiskPressure.unknown,
      ),
    );
  }
}

// =============================================================================
// RECORDER
// =============================================================================

class PreviewFeed {
  final String cameraId;
  final int texture;
  final int width;
  final int height;
  final int quarterTurns;
  final bool mirrored;

  PreviewFeed.fromJson(Map<String, dynamic> json)
      : cameraId = json['cameraId']?.toString() ?? '',
        texture = (json['texture'] as num).toInt(),
        width = json['previewSwapDimensions'] == true
            ? asInt(json['height'], 720, 1)
            : asInt(json['width'], 1280, 1),
        height = json['previewSwapDimensions'] == true
            ? asInt(json['width'], 1280, 1)
            : asInt(json['height'], 720, 1),
        quarterTurns = asInt(json['previewOrientation'], 0, 0, 270) ~/ 90,
        mirrored = json['previewMirrored'] == true;
}

class RecorderStatus {
  final RecorderState state;

  final String? encoder;
  final String? error;

  final Codec codec;

  final int bitrate;
  final int frames;
  final int bytes;

  final double fps;

  final List<PreviewFeed> feeds;
  final int width;
  final int height;
  final int orientation;
  final bool dual;
  final int pendingSeals;
  final List<Map<String, dynamic>> streams;

  final bool hardware;
  final bool preview;

  final DateTime? started;

  const RecorderStatus({
    this.state = RecorderState.idle,
    this.encoder,
    this.error,
    this.codec = Codec.automatic,
    this.bitrate = 0,
    this.frames = 0,
    this.bytes = 0,
    this.fps = 0,
    this.feeds = const [],
    this.width = 0,
    this.height = 0,
    this.orientation = 0,
    this.dual = false,
    this.pendingSeals = 0,
    this.streams = const [],
    this.hardware = false,
    this.preview = false,
    this.started,
  });

  factory RecorderStatus.fromJson(Map<String, dynamic> json) {
    final streams = (json['streams'] as List? ?? [])
        .whereType<Map>()
        .map(asMap)
        .toList();
    return RecorderStatus(
      state: enumValue(
        RecorderState.values,
        json['state'],
        RecorderState.failed,
      ),
      encoder: json['encoder']?.toString(),
      error: json['error']?.toString(),
      codec: enumValue(Codec.values, json['codec'], Codec.automatic),
      bitrate: asInt(json['bitrate'], 0),
      frames: asInt(json['frames'], 0),
      bytes: asInt(json['bytes'], 0),
      fps: asDouble(json['fps']) ?? 0,
      feeds: (streams.isEmpty ? [json] : streams)
          .where((stream) => stream['preview'] == true && stream['texture'] is num)
          .map(PreviewFeed.fromJson)
          .toList(),
      width: asInt(json['width'], 0),
      height: asInt(json['height'], 0),
      orientation: asInt(json['orientation'], 0, 0, 270),
      dual: json['dual'] == true,
      pendingSeals: asInt(json['pendingSeals'], 0),
      streams: streams,
      hardware: json['hardware'] == true,
      preview: json['preview'] == true,
      started: DateTime.tryParse(json['started']?.toString() ?? ''),
    );
  }

  bool get active =>
      state != RecorderState.idle && state != RecorderState.failed;

  bool get recording => state == RecorderState.recording;
}

// =============================================================================
// RECORDING
// =============================================================================

class Recording {
  final String id;
  final String fileName;

  final DateTime started;
  final DateTime ended;

  final int bytes;

  final bool protected;
  final bool verified;
  final String cameraId;
  final String cameraRole;
  final String sessionId;
  final int evidenceSequence;
  final String videoSha256;

  bool get sealed => evidenceSequence > 0;

  const Recording({
    required this.id,
    required this.fileName,
    required this.started,
    required this.ended,
    required this.bytes,
    required this.protected,
    required this.verified,
    this.cameraId = '',
    this.cameraRole = 'unknown',
    this.sessionId = '',
    this.evidenceSequence = 0,
    this.videoSha256 = '',
  });

  factory Recording.fromJson(Map<String, dynamic> json) {
    return Recording(
      id: json['id'].toString(),
      fileName: json['fileName']?.toString() ?? '',
      started: DateTime.parse(json['started'].toString()),
      ended: DateTime.parse(json['ended'].toString()),
      bytes: asInt(json['bytes'], 0),
      protected: json['protected'] == true,
      verified: json['verified'] == true,
      cameraId: json['cameraId']?.toString() ?? '',
      cameraRole: json['cameraRole']?.toString() ?? 'unknown',
      sessionId: json['sessionId']?.toString() ?? '',
      evidenceSequence: asInt(json['evidenceSequence'], 0),
      videoSha256: json['videoSha256']?.toString() ?? '',
    );
  }
}

// =============================================================================
// NATIVE BRIDGE
// =============================================================================

class NativeBridge {
  static const MethodChannel methods = MethodChannel(App.nativeChannel);

  static const EventChannel events = EventChannel(App.eventChannel);

  Stream<Map<String, dynamic>> get eventStream {
    return events.receiveBroadcastStream().map(asMap);
  }

  Future<Map<String, dynamic>> call(
    String method, [
    Map<String, dynamic>? args,
  ]) async {
    return asMap(await methods.invokeMethod<dynamic>(method, args));
  }

  Future<List<Map<String, dynamic>>> list(
    String method, [
    Map<String, dynamic>? args,
  ]) async {
    final result = await methods.invokeMethod<dynamic>(method, args);

    if (result is! List) {
      throw const FormatException('Invalid native list');
    }

    return result.whereType<Map>().map(asMap).toList();
  }

  Future<Map<String, dynamic>> initialize() async {
    final result = await call('initialize', {
      'protocol': App.protocol,
      'networkInputs': false,
    });

    if (result['protocol'] != App.protocol) {
      throw StateError('Native protocol mismatch');
    }

    return result;
  }

  Future<List<CameraInput>> cameras() async {
    return (await list('cameras')).map(CameraInput.fromJson).toList();
  }

  Future<RecorderStatus> status() async {
    return RecorderStatus.fromJson(await call('status'));
  }

  Future<Telemetry> telemetry() async {
    return Telemetry.fromJson(await call('telemetry'));
  }

  Future<StorageStatus> storage() async {
    return StorageStatus.fromJson(await call('storage'));
  }

  Future<RecorderStatus> start(Map<String, dynamic> config) async {
    return RecorderStatus.fromJson(await call('start', config));
  }

  Future<RecorderStatus> stop() async {
    return RecorderStatus.fromJson(await call('stop'));
  }

  Future<List<Recording>> recordings() async {
    return (await list('recordings')).map(Recording.fromJson).toList();
  }

  Future<void> protect(String id, bool value) async {
    await call('protect', {'id': id, 'value': value});
  }

  Future<void> delete(String id) async {
    await call('delete', {'id': id});
  }

  Future<void> protectIncident() async {
    await call('protectIncident');
  }

  Future<void> maintenance(Settings settings) async {
    await call('maintenance', {
      'storageBytes': settings.storageBytes,
      'reserveBytes': settings.reserveBytes,
      'retentionHours': settings.retentionHours,
    });
  }

  Future<String> pathFor(String id) async {
    final result = await call('mediaPath', {'id': id});

    return result['path'].toString();
  }
}

// =============================================================================
// FFMPEG
// =============================================================================

class MediaTools {
  final NativeBridge native;

  MediaTools(this.native);

  final SerialExecutor serial = SerialExecutor();

  Future<Map<String, dynamic>> inspect(String id) {
    return serial.run(() async {
      final path = await native.pathFor(id);

      final session = await FFprobeKit.getMediaInformation(path);

      final code = await session.getReturnCode();

      if (!ReturnCode.isSuccess(code)) {
        throw StateError('FFprobe failed');
      }

      final info = session.getMediaInformation();

      if (info == null) {
        throw StateError('No media information');
      }

      return {
        'duration': info.getDuration(),
        'size': info.getSize(),
        'bitrate': info.getBitrate(),
        'format': info.getFormat(),
      };
    });
  }

  Future<void> verify(String id, bool recorderActive) {
    return serial.run(() async {
      if (recorderActive) {
        throw StateError('Stop recording before full decode verification.');
      }

      final path = await native.pathFor(id);

      final session = await FFmpegKit.executeWithArguments([
        '-nostdin',
        '-hide_banner',
        '-loglevel',
        'error',
        '-xerror',
        '-threads',
        '1',
        '-protocol_whitelist',
        'file,pipe',
        '-i',
        path,
        '-map',
        '0:v:0',
        '-an',
        '-sn',
        '-f',
        'null',
        '-',
      ]);

      if (!ReturnCode.isSuccess(await session.getReturnCode())) {
        throw StateError('Recording failed FFmpeg verification.');
      }

      await native.call('verified', {'id': id});
    });
  }
}

// =============================================================================
// PERMISSIONS
// =============================================================================

class Permissions {
  Future<void> camera() async {
    final status = await Permission.camera.request();

    if (!status.isGranted) {
      throw StateError('Camera permission required');
    }
  }

  Future<void> microphone() async {
    final status = await Permission.microphone.request();

    if (!status.isGranted) {
      throw StateError('Microphone permission required');
    }
  }

  Future<void> notification() async {
    if (await Permission.notification.isDenied) {
      await Permission.notification.request();
    }
  }

  Future<void> location() async {
    if (!await Geolocator.isLocationServiceEnabled()) {
      throw StateError('Location services disabled');
    }

    var permission = await Geolocator.checkPermission();

    if (permission == LocationPermission.denied) {
      permission = await Geolocator.requestPermission();
    }

    if (permission == LocationPermission.denied ||
        permission == LocationPermission.deniedForever) {
      throw StateError('Location permission denied');
    }
    if (await Geolocator.getLocationAccuracy() != LocationAccuracyStatus.precise) {
      throw StateError('Enable precise location for mileage tracking.');
    }
  }
}

// =============================================================================
// CONTROLLER
// =============================================================================

class DriveController extends ChangeNotifier with WidgetsBindingObserver {
  final NativeBridge native = NativeBridge();
  final EncryptedVault vault = EncryptedVault();
  final Permissions permissions = Permissions();

  late final MediaTools media = MediaTools(native);

  final SerialExecutor serial = SerialExecutor();

  Settings settings = const Settings();

  final Map<String, CameraProfile> profiles = {};

  List<CameraInput> cameras = [];
  List<Recording> recordings = [];

  RecorderStatus recorder = const RecorderStatus();
  Telemetry telemetry = const Telemetry();
  StorageStatus storage = const StorageStatus();

  Page page = Page.drive;

  bool initialized = false;
  bool busy = false;
  bool audioSupported = false;
  final mileage = MileageState();

  String? error;
  String? notice;

  Timer? monitor;
  StreamSubscription<Map<String, dynamic>>? events;

  CameraInput? get camera {
    final id = settings.cameraId;

    if (id == null) return null;

    for (final item in cameras) {
      if (item.id == id) return item;
    }

    return null;
  }

  CameraProfile? get profile {
    final selected = camera;

    if (selected == null) return null;

    return profiles[selected.id] ?? CameraProfile(cameraId: selected.id);
  }

  List<CameraInput> get concurrentCandidates {
    final selected = camera;
    bool eligible(CameraInput input) => input.connected &&
        input.recording && input.formats.any((f) => f.dualCompatible);
    if (selected == null || !eligible(selected)) return [];
    final others = cameras.where((c) => c.id != selected.id && eligible(c));
    return [
      ...others.where((c) => selected.concurrentWith.contains(c.id)),
      ...others.where((c) => isTrial(c.id)),
    ];
  }

  bool isTrial(String? id) {
    final selected = camera;
    return id != null && selected != null &&
        !selected.concurrentWith.contains(id) && selected.trialWith.contains(id);
  }

  bool get secondAvailable {
    final id = settings.secondaryCameraId;
    return concurrentCandidates.any((c) => c.id == id) &&
        (!isTrial(id) || settings.tryUnlistedPair);
  }

  void refresh() {
    notifyListeners();
  }

  Future<void> operation(Future<void> Function() callback) {
    return serial.run(() async {
      busy = true;
      error = null;
      notice = null;
      refresh();

      try {
        await callback();
      } catch (e) {
        if (e is PlatformException) {
          error = '${e.code}: ${e.message ?? "Android operation failed"}';
        } else {
          error = e.toString();
        }
      } finally {
        busy = false;
        refresh();
      }
    });
  }

  Future<void> initialize() async {
    WidgetsBinding.instance.addObserver(this);

    await operation(() async {
      await vault.open();

      final stored = await vault.read('settings', 'global');

      if (stored != null) {
        settings = Settings.fromJson(stored);
      }

      final capabilities = await native.initialize();
      audioSupported = capabilities['audioSupported'] == true;
      if (!audioSupported && settings.audio) {
        settings = settings.patch({'audio': false});
        await saveSettings();
      }

      await refreshCameras();

      recorder = await native.status();
      telemetry = await native.telemetry();
      storage = await native.storage();

      events = native.eventStream.listen(
        handleEvent,
        onError: (Object eventError) {
          error = 'Native event stream failed: ${eventError.runtimeType}';
          refresh();
        },
      );

      initialized = true;
      await pollMileage();
      mileage.timer = Timer.periodic(const Duration(seconds: 2), (_) {
        if (!busy && (mileage.running || recorder.active || page == Page.mileage)) {
          unawaited(pollMileage());
        }
      });

      monitor = Timer.periodic(App.monitorInterval, (_) {
        if (!busy) {
          unawaited(updateTelemetry());
        }
      });
    });

    if (initialized && settings.mileage.mode == 'launch' && !mileage.running) {
      await startTrip();
    }
    if (initialized && settings.autoStart && !recorder.active) {
      await start();
    }
  }

  Future<void> saveSettings() {
    return vault.write('settings', 'global', settings.toJson());
  }

  Future<void> updateSettings(Map<String, dynamic> values) {
    return operation(() async {
      if (recorder.active) {
        throw StateError(
          'Stop capture before changing recording configuration.',
        );
      }

      settings = settings.patch(values);

      await saveSettings();
    });
  }

  Future<void> updateProfile(String id, Map<String, dynamic> values) {
    return operation(() async {
      if (recorder.active) {
        throw StateError('Stop capture before changing camera configuration.');
      }

      final old = profiles[id] ?? CameraProfile(cameraId: id);

      final updated = old.patch(values);

      profiles[id] = updated;

      await vault.write('camera', id, updated.toJson());
    });
  }

  Future<void> refreshCameras() async {
    cameras = await native.cameras();
    for (final input in cameras) {
      if (profiles.containsKey(input.id)) continue;
      final saved = await vault.read('camera', input.id);
      profiles[input.id] = saved == null
          ? CameraProfile(cameraId: input.id)
          : CameraProfile.fromJson(saved);
    }
    if (settings.cameraId == null && cameras.isNotEmpty) {
      final rear = cameras.where((e) => e.rearFacing && e.recording);
      settings = settings.patch({
        'cameraId': rear.isNotEmpty ? rear.first.id : cameras.first.id,
      });
      await saveSettings();
    }
  }

  Future<void> scan() {
    return operation(() async {
      await permissions.camera();
      await refreshCameras();
    });
  }

  Map<String, dynamic> cameraConfiguration(
    CameraInput selected,
    CameraProfile selectedProfile,
    CaptureMode mode,
    bool dual,
  ) {
    final candidates = dual
        ? selected.formats.where((f) => f.dualCompatible).toList()
        : selected.formats;
    final requiresPreview = mode != CaptureMode.recordOnly;
    VideoFormat? format;
    for (final candidate in candidates) {
      if (candidate.id == selectedProfile.formatId &&
          (!requiresPreview || candidate.previewSupported)) {
        format = candidate;
        break;
      }
    }
    final preset = qualityProfiles[selectedProfile.quality];
    var target = preset?.format ?? const VideoFormat(1280, 720, 25);
    if (dual && (target.width > 1280 || target.height > 720)) {
      target = const VideoFormat(1280, 720, 25);
    }
    format ??= chooseCameraFormat(candidates, target, mode);
    final selectedPixels = format.width * format.height;
    final fallback = dual
        ? chooseCameraFormat(
            candidates.where((f) => f.width * f.height <= selectedPixels).toList(),
            const VideoFormat(640, 480, 20),
            mode,
          )
        : null;
    final bitrate = selectedProfile.quality == Quality.custom
        ? selectedProfile.customBitrateKbps * 1000
        : null;
    return {
      'cameraId': selected.id,
      'mode': mode.name,
      'codec': selectedProfile.codec.name,
      'quality': selectedProfile.quality.name,
      'format': format.toJson(),
      'fallbackFormat': ?fallback?.toJson(),
      'hevcBitrate': bitrate ?? preset?.hevcBitrate ?? 1800000,
      'avcBitrate': bitrate ?? preset?.avcBitrate ?? 3000000,
      'rotation': selectedProfile.rotation,
      'autoRotation': selectedProfile.autoRotation,
      'mirrorHorizontal': selectedProfile.mirrorHorizontal,
      'mirrorVertical': selectedProfile.mirrorVertical,
      'reconnect': selectedProfile.reconnect,
    };
  }

  Map<String, dynamic> recordingConfiguration() {
    final selected = camera;
    final selectedProfile = profile;
    if (selected == null || selectedProfile == null) {
      throw StateError('Select a camera first');
    }
    final secondaryId = settings.secondaryCameraId;
    final dual = secondaryId != null;
    Map<String, dynamic>? second;
    if (dual) {
      if (settings.mode == CaptureMode.previewOnly) {
        throw StateError('Choose a recording mode for two cameras.');
      }
      if (!secondAvailable) {
        throw StateError(
          'Rescan and select the second camera again, or turn it off.',
        );
      }
      final secondary = concurrentCandidates.firstWhere((c) => c.id == secondaryId);
      final secondaryProfile = profiles[secondary.id] ??
          CameraProfile(cameraId: secondary.id);
      final canPreviewBoth = settings.mode == CaptureMode.recordAndPreview &&
          secondary.formats.any((f) => f.dualCompatible && f.previewSupported);
      second = cameraConfiguration(
        secondary,
        secondaryProfile,
        canPreviewBoth ? CaptureMode.recordAndPreview : CaptureMode.recordOnly,
        true,
      );
    }
    return {
      ...cameraConfiguration(selected, selectedProfile, settings.mode, dual),
      'secondary': ?second,
      if (dual) 'tryUnlistedPair': settings.tryUnlistedPair && isTrial(secondaryId),
      'segmentSeconds': settings.segmentSeconds,
      'storageBytes': settings.storageBytes,
      'reserveBytes': settings.reserveBytes,
      'retentionHours': settings.retentionHours,
      'adaptiveRetention': settings.adaptiveRetention,
      'adaptiveQuality': settings.adaptiveQuality,
      'gps': settings.gps && settings.mode != CaptureMode.previewOnly,
      'platform': settings.mileage.platform,
      'vehicle': settings.mileage.vehicle,
      'audio': settings.audio,
      'thermalProtection': settings.thermalProtection,
      'keepAwake': settings.keepAwake,
    };
  }

  Future<void> start() {
    return operation(() async {
      if (recorder.active) return;
      if (recorder.pendingSeals > 0 || storage.pendingSeals > 0) {
        throw StateError('Wait for recordings to finish encrypting.');
      }

      await permissions.camera();
      await permissions.notification();
      await refreshCameras();

      if (settings.audio) {
        if (!audioSupported) {
          throw StateError('Audio capture is unavailable in this build.');
        }
        await permissions.microphone();
      }

      final config = recordingConfiguration();
      if (config['gps'] == true) {
        try {
          await permissions.location();
        } catch (e) {
          config['gps'] = false;
          error = 'Recording without GPS. $e';
        }
      }
      recorder = await native.start(config);
    });
  }

  Future<void> stop() {
    return operation(() async {
      recorder = await native.stop();
      storage = await native.storage();
    });
  }

  Future<void> protectIncident() {
    return operation(() async {
      await native.protectIncident();
    });
  }

  Future<void> updateTelemetry({bool userInitiated = false}) {
    Future<void> readStatus() async {
      telemetry = await native.telemetry();
      storage = await native.storage();
      recorder = await native.status();
    }

    if (userInitiated) {
      return operation(readStatus);
    }

    return serial.run(() async {
      try {
        await readStatus();
        refresh();
      } catch (statusError) {
        debugPrint('Background status refresh failed: $statusError');
      }
    });
  }

  Future<void> loadRecordings() {
    return operation(() async {
      recordings = await native.recordings();
    });
  }

  Future<void> deleteRecording(Recording recording) {
    return operation(() async {
      if (recording.protected) {
        throw StateError('Remove protection before deleting.');
      }

      await native.delete(recording.id);

      recordings = await native.recordings();
      storage = await native.storage();
    });
  }

  Future<void> toggleProtection(Recording recording) {
    return operation(() async {
      await native.protect(recording.id, !recording.protected);

      recordings = await native.recordings();
      storage = await native.storage();
    });
  }

  Future<void> verify(Recording recording) {
    return operation(() async {
      await media.verify(recording.id, recorder.active);

      recordings = await native.recordings();
    });
  }

  Future<void> mediaAction(Recording recording, String action) {
    return operation(() async {
      if (recorder.active) {
        throw StateError('Stop capture and park before playback or export.');
      }
      final result = await native.call('mediaAction', {
        'id': recording.id,
        'action': action,
      });
      if (result['ok'] == true && action.startsWith('save')) {
        notice = 'Recording exported successfully.';
      }
    });
  }

  Future<void> verifyEvidence(Recording recording) {
    return operation(() async {
      final result = await native.call('verifyEvidence', {'id': recording.id});
      notice = result['message']?.toString() ?? 'Evidence check complete';
    });
  }

  Future<void> maintenance() {
    return operation(() async {
      await native.maintenance(settings);
      storage = await native.storage();
      recordings = await native.recordings();
    });
  }

  void handleEvent(Map<String, dynamic> event) {
    try {
      switch (event['type']) {
        case 'recorder':
          final nextRecorder = RecorderStatus.fromJson(asMap(event['data']));
          recorder = nextRecorder;
          if (nextRecorder.state == RecorderState.failed &&
              nextRecorder.error != null) {
            error = nextRecorder.error;
          }
          break;

        case 'storage':
          storage = StorageStatus.fromJson(asMap(event['data']));
          break;

        case 'telemetry':
          telemetry = Telemetry.fromJson(asMap(event['data']));
          break;

        case 'segment':
          if (page == Page.library) {
            unawaited(loadRecordings());
          }
          break;
      }

      refresh();
    } catch (eventError) {
      error = 'Malformed native event: ${eventError.runtimeType}';
      refresh();
    }
  }

  void navigate(Page value) {
    page = value;

    if (page == Page.library) {
      unawaited(loadRecordings());
    }
    if (page == Page.mileage) unawaited(loadTrips());

    refresh();
  }

  @override
  void dispose() {
    monitor?.cancel();
    mileage.timer?.cancel();
    mileage.disposed = true;
    unawaited(events?.cancel());
    unawaited(vault.close());

    WidgetsBinding.instance.removeObserver(this);

    super.dispose();
  }
}

// =============================================================================
// APP
// =============================================================================

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();

  await SystemChrome.setEnabledSystemUIMode(SystemUiMode.edgeToEdge);

  final controller = DriveController();

  runApp(NazaCamApp(controller: controller));

  unawaited(controller.initialize());
}

class NazaCamApp extends StatelessWidget {
  final DriveController controller;

  const NazaCamApp({super.key, required this.controller});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: App.name,
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        brightness: Brightness.dark,
        useMaterial3: true,
        scaffoldBackgroundColor: ColorsX.bg,
        colorScheme: const ColorScheme.dark(
          primary: ColorsX.cyan,
          secondary: ColorsX.green,
          surface: ColorsX.surface,
          error: ColorsX.red,
        ),
        cardColor: ColorsX.surface,
        dividerColor: ColorsX.border,
      ),
      home: Shell(controller: controller),
    );
  }
}

// =============================================================================
// UI COMPONENTS
// =============================================================================

class Panel extends StatelessWidget {
  final Widget child;

  const Panel({super.key, required this.child});

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.all(18),
      decoration: BoxDecoration(
        color: ColorsX.surface,
        borderRadius: BorderRadius.circular(20),
        border: Border.all(color: ColorsX.border),
      ),
      child: child,
    );
  }
}

class Metric extends StatelessWidget {
  final String title;
  final String value;
  final IconData icon;

  const Metric({
    super.key,
    required this.title,
    required this.value,
    required this.icon,
  });

  @override
  Widget build(BuildContext context) {
    return Panel(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Icon(icon, color: ColorsX.cyan),
          const SizedBox(height: 10),
          Text(
            title.toUpperCase(),
            style: const TextStyle(
              color: ColorsX.muted,
              fontSize: 10,
              letterSpacing: 1.2,
            ),
          ),
          const SizedBox(height: 5),
          Text(
            value,
            style: const TextStyle(fontSize: 23, fontWeight: FontWeight.bold),
          ),
        ],
      ),
    );
  }
}

class Header extends StatelessWidget {
  final DriveController controller;

  const Header({super.key, required this.controller});

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 18, vertical: 10),
      child: Row(
        children: [
          Container(
            width: 44,
            height: 44,
            decoration: BoxDecoration(
              gradient: const LinearGradient(
                colors: [ColorsX.cyan, ColorsX.green],
              ),
              borderRadius: BorderRadius.circular(14),
            ),
            child: const Icon(Icons.videocam_rounded, color: ColorsX.bg),
          ),
          const SizedBox(width: 12),
          const Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  'NAZA CAM',
                  style: TextStyle(
                    fontSize: 21,
                    fontWeight: FontWeight.w900,
                    letterSpacing: 1.7,
                  ),
                ),
                Text(
                  'AUTOMOTIVE DASHCAM',
                  style: TextStyle(
                    color: ColorsX.muted,
                    fontSize: 9,
                    letterSpacing: 1.5,
                  ),
                ),
              ],
            ),
          ),
          Container(
            padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 7),
            decoration: BoxDecoration(
              color: controller.recorder.recording
                  ? ColorsX.red.withValues(alpha: .12)
                  : ColorsX.green.withValues(alpha: .12),
              borderRadius: BorderRadius.circular(30),
            ),
            child: Text(
              controller.recorder.recording
                  ? '● REC'
                  : controller.recorder.state.name.toUpperCase(),
              style: TextStyle(
                color: controller.recorder.recording
                    ? ColorsX.red
                    : ColorsX.green,
                fontWeight: FontWeight.bold,
              ),
            ),
          ),
        ],
      ),
    );
  }
}

// =============================================================================
// SHELL
// =============================================================================

class Shell extends StatelessWidget {
  final DriveController controller;

  const Shell({super.key, required this.controller});

  Widget body() {
    switch (controller.page) {
      case Page.drive:
        return DrivePage(controller: controller);
      case Page.mileage:
        return MileagePage(controller: controller);
      case Page.cameras:
        return CamerasPage(controller: controller);
      case Page.library:
        return LibraryPage(controller: controller);
      case Page.storage:
        return StoragePage(controller: controller);
      case Page.settings:
        return SettingsPage(controller: controller);
      case Page.diagnostics:
        return DiagnosticsPage(controller: controller);
    }
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: controller,
      builder: (context, _) {
        return Scaffold(
          body: SafeArea(
            child: Column(
              children: [
                Header(controller: controller),
                if (controller.busy)
                  const LinearProgressIndicator(minHeight: 2),
                if (controller.error != null)
                  Container(
                    color: ColorsX.red.withValues(alpha: .12),
                    padding: const EdgeInsets.all(10),
                    child: Row(
                      children: [
                        const Icon(Icons.error_outline, color: ColorsX.red),
                        const SizedBox(width: 10),
                        Expanded(child: Text(controller.error!)),
                      ],
                    ),
                  ),
                if (controller.notice != null)
                  Padding(
                    padding: const EdgeInsets.all(8),
                    child: Text(
                      controller.notice!,
                      style: const TextStyle(color: ColorsX.green),
                    ),
                  ),
                Expanded(
                  child: Row(
                    children: [
                      if (MediaQuery.sizeOf(context).height < 680)
                        SizedBox(
                          width: 64,
                          child: ListView(
                            children: [
                              for (final page in Page.values)
                                IconButton(
                                  tooltip: page.name,
                                  isSelected: page == controller.page,
                                  icon: Icon([
                                    Icons.dashboard_rounded,
                                    Icons.route_rounded,
                                    Icons.videocam_rounded,
                                    Icons.video_library_rounded,
                                    Icons.storage_rounded,
                                    Icons.tune_rounded,
                                    Icons.monitor_heart_rounded,
                                  ][page.index]),
                                  onPressed: () => controller.navigate(page),
                                ),
                            ],
                          ),
                        )
                      else NavigationRail(
                        selectedIndex: controller.page.index,
                        labelType: NavigationRailLabelType.all,
                        onDestinationSelected: (index) {
                          controller.navigate(Page.values[index]);
                        },
                        destinations: const [
                          NavigationRailDestination(
                            icon: Icon(Icons.dashboard_rounded),
                            label: Text('Drive'),
                          ),
                          NavigationRailDestination(
                            icon: Icon(Icons.route_rounded),
                            label: Text('Mileage'),
                          ),
                          NavigationRailDestination(
                            icon: Icon(Icons.videocam_rounded),
                            label: Text('Cameras'),
                          ),
                          NavigationRailDestination(
                            icon: Icon(Icons.video_library_rounded),
                            label: Text('Library'),
                          ),
                          NavigationRailDestination(
                            icon: Icon(Icons.storage_rounded),
                            label: Text('Storage'),
                          ),
                          NavigationRailDestination(
                            icon: Icon(Icons.tune_rounded),
                            label: Text('Settings'),
                          ),
                          NavigationRailDestination(
                            icon: Icon(Icons.monitor_heart_rounded),
                            label: Text('System'),
                          ),
                        ],
                      ),
                      Expanded(child: body()),
                    ],
                  ),
                ),
              ],
            ),
          ),
        );
      },
    );
  }
}

// =============================================================================
// DRIVE PAGE
// =============================================================================

class DrivePage extends StatelessWidget {
  final DriveController controller;

  const DrivePage({super.key, required this.controller});

  Widget preview() {
    final feeds = controller.recorder.feeds;
    if (feeds.isEmpty) {
      return const Center(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(Icons.videocam_outlined, size: 60, color: ColorsX.muted),
            SizedBox(height: 10),
            Text(
              'Camera preview inactive',
              style: TextStyle(color: ColorsX.muted),
            ),
          ],
        ),
      );
    }
    return Row(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        for (final feed in feeds)
          Expanded(
            child: feedView(feed, controller.profiles[feed.cameraId]),
          ),
      ],
    );
  }

  Widget feedView(PreviewFeed feed, CameraProfile? profile) {
    // Camera2 mirrors front textures. Apply the user's horizontal and vertical
    // preferences in screen coordinates, after correcting the texture angle.
    final flipX = feed.mirrored != (profile?.mirrorHorizontal ?? false);
    return FittedBox(
      fit: BoxFit.contain,
      child: Transform.flip(
        flipX: flipX,
        flipY: profile?.mirrorVertical ?? false,
        child: RotatedBox(
          quarterTurns: feed.quarterTurns,
          child: SizedBox(
            width: feed.width.toDouble(),
            height: feed.height.toDouble(),
            child: Texture(textureId: feed.texture, filterQuality: FilterQuality.low),
          ),
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final r = controller.recorder;

    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        Row(
          children: [
            const Text('Drive', style: TextStyle(fontSize: 30, fontWeight: FontWeight.w800)),
            const Spacer(),
            Flexible(
              flex: 6,
              child: TextButton.icon(
                onPressed: () => controller.navigate(Page.mileage),
                icon: const Icon(Icons.route_rounded),
                label: Text(controller.mileage.driveLabel),
              ),
            ),
          ],
        ),
        const SizedBox(height: 14),
        Container(
          decoration: BoxDecoration(
            color: Colors.black,
            borderRadius: BorderRadius.circular(20),
            border: Border.all(color: ColorsX.border),
          ),
          clipBehavior: Clip.antiAlias,
          child: SizedBox(
            height: r.preview
                ? (MediaQuery.sizeOf(context).height *
                        (MediaQuery.sizeOf(context).shortestSide < 600
                            ? 0.40
                            : 0.60))
                    .clamp(110.0, 620.0)
                    .toDouble()
                : 96,
            child: preview(),
          ),
        ),
        const SizedBox(height: 14),
        Row(
          children: [
            Expanded(
              child: FilledButton.icon(
                style: FilledButton.styleFrom(
                  minimumSize: const Size(0, 60),
                  backgroundColor: r.active ? ColorsX.red : ColorsX.cyan,
                ),
                onPressed: controller.busy
                    ? null
                    : r.active
                    ? controller.stop
                    : controller.start,
                icon: Icon(r.active ? Icons.stop : Icons.fiber_manual_record),
                label: Text(
                  r.active
                      ? 'STOP'
                      : controller.settings.secondaryCameraId != null
                      ? controller.isTrial(controller.settings.secondaryCameraId)
                          ? 'TRY DUAL'
                          : 'START BOTH CAMERAS'
                      : 'START RECORDING',
                ),
              ),
            ),
            const SizedBox(width: 12),
            FilledButton.tonalIcon(
              onPressed: r.recording && !controller.busy
                  ? controller.protectIncident
                  : null,
              icon: const Icon(Icons.shield_outlined),
              label: const Text('Protect incident'),
            ),
          ],
        ),
        const SizedBox(height: 14),
        if (r.pendingSeals > 0)
          Padding(
            padding: const EdgeInsets.only(bottom: 10),
            child: Text('Encrypting and sealing ${r.pendingSeals} segment(s)…'),
          ),
        if (r.state == RecorderState.failed && controller.settings.secondaryCameraId != null)
          TextButton(
            onPressed: controller.busy
                ? null
                : () => controller.updateSettings({'secondaryCameraId': null}),
            child: const Text('Switch back to one camera'),
          ),
        if (r.dual)
          for (final stream in r.streams)
            Padding(
              padding: const EdgeInsets.only(bottom: 10),
              child: Panel(
                child: Text(
                  '${stream['role']} · camera ${stream['cameraId']} · '
                  '${stream['width']} × ${stream['height']} · '
                  '${asDouble(stream['fps'])?.toStringAsFixed(1) ?? '0'} FPS · '
                  '${asInt(stream['frames'], 0)} frames'
                  '${r.preview && stream['preview'] != true ? ' · recording only' : ''}',
                ),
              ),
            ),
        LayoutBuilder(
          builder: (context, constraints) {
            final columns = constraints.maxWidth < 560 ? 2 : 4;
            final width = (constraints.maxWidth - 12 * (columns - 1)) / columns;

            return Wrap(
              spacing: 12,
              runSpacing: 12,
              children: [
                SizedBox(
                  width: width,
                  child: Metric(
                    title: 'Free storage',
                    value: bytesLabel(controller.storage.free),
                    icon: Icons.storage,
                  ),
                ),
                SizedBox(
                  width: width,
                  child: Metric(
                    title: 'Bitrate',
                    value: r.bitrate == 0
                        ? '—'
                        : '${(r.bitrate / 1000000).toStringAsFixed(2)} Mbps',
                    icon: Icons.speed,
                  ),
                ),
                SizedBox(
                  width: width,
                  child: Metric(
                    title: r.dual ? 'Combined FPS' : 'FPS',
                    value: r.fps.toStringAsFixed(1),
                    icon: Icons.movie_filter,
                  ),
                ),
                SizedBox(
                  width: width,
                  child: Metric(
                    title: 'Thermal',
                    value: controller.telemetry.thermal.name,
                    icon: Icons.thermostat,
                  ),
                ),
              ],
            );
          },
        ),
      ],
    );
  }
}

// =============================================================================
// CAMERA PAGE
// =============================================================================

class CamerasPage extends StatelessWidget {
  final DriveController controller;

  const CamerasPage({super.key, required this.controller});

  @override
  Widget build(BuildContext context) {
    final candidates = controller.concurrentCandidates;
    final secondId = controller.settings.secondaryCameraId;
    final available = controller.secondAvailable;
    final hasTrial = candidates.any((c) => controller.isTrial(c.id));
    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        Row(
          children: [
            const Expanded(
              child: Text(
                'Camera inputs',
                style: TextStyle(fontSize: 30, fontWeight: FontWeight.w800),
              ),
            ),
            IconButton(
              onPressed: controller.recorder.active ? null : controller.scan,
              icon: const Icon(Icons.refresh),
            ),
          ],
        ),
        const SizedBox(height: 14),
        Panel(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              const Text(
                'Simultaneous recording',
                style: TextStyle(fontSize: 18, fontWeight: FontWeight.bold),
              ),
              const SizedBox(height: 8),
              DropdownButtonFormField<String>(
                key: ValueKey(
                  '${controller.settings.cameraId}:'
                  '$secondId:$available',
                ),
                initialValue: available ? secondId : '',
                isExpanded: true,
                decoration: const InputDecoration(labelText: 'Second camera'),
                items: [
                  const DropdownMenuItem(
                    value: '',
                    child: Text('Off — single camera'),
                  ),
                  for (final c in candidates)
                    DropdownMenuItem(
                      value: c.id,
                      child: Text(controller.isTrial(c.id) ? 'Try dual · ${c.name}' : c.name),
                    ),
                ],
                onChanged: controller.recorder.active
                    ? null
                    : (value) => controller.updateSettings({
                        'secondaryCameraId': value == '' ? null : value,
                        'tryUnlistedPair': controller.isTrial(value),
                      }),
              ),
              const SizedBox(height: 8),
              Text(
                candidates.isEmpty
                    ? 'No second camera with compatible video formats found. '
                      'Choose a different primary camera or tap refresh to rescan.'
                    : hasTrial
                    ? 'Android does not list pairs marked “Try dual”. '
                      'Start on Drive to try both cameras at lower resolution. '
                      'If Android blocks simultaneous use, capture stops.'
                    : 'Dual mode records two clips at up to 720p per camera. '
                      'Record + display shows both feeds when available.',
                style: const TextStyle(color: ColorsX.muted),
              ),
              if (secondId != null && !available)
                TextButton(
                  onPressed: controller.recorder.active
                      ? null
                      : () => controller.updateSettings({
                          'secondaryCameraId': null,
                        }),
                  child: const Text('Clear unavailable second camera'),
                ),
            ],
          ),
        ),
        const SizedBox(height: 14),
        ...controller.cameras.map((camera) {
          final selected = controller.settings.cameraId == camera.id;

          return Padding(
            padding: const EdgeInsets.only(bottom: 12),
            child: Panel(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      Icon(
                        camera.rearFacing ? Icons.camera_rear : Icons.videocam,
                        color: selected ? ColorsX.cyan : ColorsX.muted,
                        size: 34,
                      ),
                      const SizedBox(width: 14),
                      Expanded(
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Text(
                              camera.name,
                              style: const TextStyle(
                                fontSize: 18,
                                fontWeight: FontWeight.bold,
                              ),
                            ),
                            Text(
                              camera.typeLabel,
                              style: const TextStyle(color: ColorsX.muted),
                            ),
                          ],
                        ),
                      ),
                      if (selected)
                        const Icon(Icons.check_circle, color: ColorsX.green),
                    ],
                  ),
                  const SizedBox(height: 12),
                  Wrap(
                    spacing: 7,
                    children: [
                      Chip(label: Text('${camera.formats.length} modes')),
                      if (camera.recording)
                        const Chip(label: Text('Recording')),
                      if (camera.preview) const Chip(label: Text('Preview')),
                      if (camera.concurrentWith.isNotEmpty)
                        const Chip(label: Text('Concurrent camera')),
                      if (controller.settings.secondaryCameraId == camera.id)
                        const Chip(label: Text('Second camera')),
                    ],
                  ),
                  const SizedBox(height: 10),
                  Row(
                    children: [
                      Expanded(
                        child: OutlinedButton(
                          onPressed: controller.recorder.active || selected
                              ? null
                              : () {
                                  controller.updateSettings({
                                    'cameraId': camera.id,
                                    'secondaryCameraId': null,
                                  });
                                },
                          child: Text(selected ? 'Selected' : 'Use camera'),
                        ),
                      ),
                      const SizedBox(width: 10),
                      Expanded(
                        child: FilledButton.tonal(
                          onPressed: controller.recorder.active
                              ? null
                              : () {
                                  Navigator.of(context).push(
                                    MaterialPageRoute(
                                      builder: (_) => CameraEditor(
                                        controller: controller,
                                        camera: camera,
                                      ),
                                    ),
                                  );
                                },
                          child: const Text('Configure'),
                        ),
                      ),
                    ],
                  ),
                ],
              ),
            ),
          );
        }),
      ],
    );
  }
}

// =============================================================================
// CAMERA EDITOR
// =============================================================================

class CameraEditor extends StatefulWidget {
  final DriveController controller;
  final CameraInput camera;

  const CameraEditor({
    super.key,
    required this.controller,
    required this.camera,
  });

  @override
  State<CameraEditor> createState() => _CameraEditorState();
}

class _CameraEditorState extends State<CameraEditor> {
  late CameraProfile profile;

  @override
  void initState() {
    super.initState();

    final loaded =
        widget.controller.profiles[widget.camera.id] ??
        CameraProfile(cameraId: widget.camera.id);
    final savedFormatStillExists =
        loaded.formatId == null ||
        widget.camera.formats.any((format) => format.id == loaded.formatId);
    profile = savedFormatStillExists
        ? loaded
        : loaded.patch({'formatId': null});
  }

  void patch(Map<String, dynamic> values) {
    setState(() {
      profile = profile.patch(values);
    });
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: Text(widget.camera.name)),
      body: ListView(
        padding: const EdgeInsets.all(18),
        children: [
          Panel(
            child: Column(
              children: [
                DropdownButtonFormField<String>(
                  initialValue: profile.formatId ?? '',
                  decoration: const InputDecoration(
                    labelText: 'Resolution / frame rate',
                  ),
                  items: [
                    const DropdownMenuItem(value: '', child: Text('Automatic')),
                    ...widget.camera.formats.map(
                      (f) =>
                          DropdownMenuItem(value: f.id, child: Text(f.label)),
                    ),
                  ],
                  onChanged: (value) {
                    patch({'formatId': value == '' ? null : value});
                  },
                ),
                const SizedBox(height: 14),
                DropdownButtonFormField<Codec>(
                  initialValue: profile.codec,
                  decoration: const InputDecoration(
                    labelText: 'Hardware encoder',
                  ),
                  items: Codec.values
                      .map(
                        (value) => DropdownMenuItem(
                          value: value,
                          child: Text(value.name),
                        ),
                      )
                      .toList(),
                  onChanged: (value) {
                    if (value != null) {
                      patch({'codec': value.name});
                    }
                  },
                ),
                const SizedBox(height: 14),
                DropdownButtonFormField<Quality>(
                  initialValue: profile.quality,
                  decoration: const InputDecoration(
                    labelText: 'Quality profile',
                  ),
                  items: Quality.values
                      .map(
                        (value) => DropdownMenuItem(
                          value: value,
                          child: Text(value.name),
                        ),
                      )
                      .toList(),
                  onChanged: (value) {
                    if (value != null) {
                      patch({'quality': value.name});
                    }
                  },
                ),
                if (profile.quality == Quality.custom) ...[
                  const SizedBox(height: 14),
                  Text('Bitrate: ${profile.customBitrateKbps} kbps'),
                  Slider(
                    min: 200,
                    max: 30000,
                    value: profile.customBitrateKbps.toDouble(),
                    onChanged: (value) {
                      patch({'customBitrateKbps': value.round()});
                    },
                  ),
                ],
                const SizedBox(height: 14),
                DropdownButtonFormField<int>(
                  initialValue: profile.autoRotation ? -1 : profile.rotation,
                  decoration: const InputDecoration(
                    labelText: 'Recording + preview orientation',
                  ),
                  items: [-1, 0, 90, 180, 270]
                      .map(
                        (value) => DropdownMenuItem(
                          value: value,
                          child: Text(value == -1 ? 'Automatic' : '$value°'),
                        ),
                      )
                      .toList(),
                  onChanged: (value) {
                    if (value != null) {
                      patch({'autoRotation': value == -1, 'rotation': value == -1 ? 0 : value});
                    }
                  },
                ),
                SwitchListTile(
                  title: const Text('Mirror preview horizontally'),
                  value: profile.mirrorHorizontal,
                  onChanged: (value) {
                    patch({'mirrorHorizontal': value});
                  },
                ),
                SwitchListTile(
                  title: const Text('Mirror preview vertically'),
                  value: profile.mirrorVertical,
                  onChanged: (value) {
                    patch({'mirrorVertical': value});
                  },
                ),
                SwitchListTile(
                  title: const Text('Automatically reconnect'),
                  value: profile.reconnect,
                  onChanged: (value) {
                    patch({'reconnect': value});
                  },
                ),
              ],
            ),
          ),
          const SizedBox(height: 16),
          FilledButton.icon(
            onPressed: () async {
              await widget.controller.updateProfile(
                widget.camera.id,
                profile.toJson(),
              );

              if (context.mounted && widget.controller.error == null) {
                Navigator.pop(context);
              }
            },
            icon: const Icon(Icons.lock),
            label: const Text('Save encrypted camera profile'),
          ),
        ],
      ),
    );
  }
}

// =============================================================================
// LIBRARY
// =============================================================================

class LibraryPage extends StatelessWidget {
  final DriveController controller;

  const LibraryPage({super.key, required this.controller});

  Future<void> confirmDelete(BuildContext context, Recording recording) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('Delete recording?'),
        content: const Text(
          'The video will be removed. Its signed deletion authorization '
          'remains in the evidence ledger.',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context, false),
            child: const Text('Cancel'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(context, true),
            child: const Text('Delete'),
          ),
        ],
      ),
    );
    if (confirmed == true) await controller.deleteRecording(recording);
  }

  @override
  Widget build(BuildContext context) {
    final recordings = controller.recordings;
    final ready = !controller.recorder.active &&
        controller.recorder.pendingSeals == 0 &&
        controller.storage.pendingSeals == 0 &&
        !controller.busy;
    return Column(
      children: [
        Padding(
          padding: const EdgeInsets.all(16),
          child: Row(
            children: [
              const Expanded(
                child: Text(
                  'Evidence library',
                  style: TextStyle(fontSize: 26, fontWeight: FontWeight.w800),
                ),
              ),
              IconButton(
                onPressed: controller.loadRecordings,
                icon: const Icon(Icons.refresh),
              ),
            ],
          ),
        ),
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 16),
          child: Text(
            ready
                ? 'Tap Play or use the menu to verify, save or share.'
                : 'Park and stop recording; wait for encryption before exporting.',
            style: const TextStyle(color: ColorsX.muted),
          ),
        ),
        if (recordings.isEmpty)
          const Expanded(child: Center(child: Text('No finalized recordings.')))
        else
          Expanded(
            child: ListView.builder(
              padding: const EdgeInsets.all(16),
              itemCount: recordings.length,
              itemBuilder: (context, index) {
                final recording = recordings[index];
                return Padding(
                  padding: const EdgeInsets.only(bottom: 10),
                  child: Panel(
                    child: Row(
                      children: [
                        IconButton(
                          tooltip: 'Play recording',
                          onPressed: ready
                              ? () => controller.mediaAction(recording, 'play')
                              : null,
                          icon: const Icon(Icons.play_circle_outline, size: 34),
                        ),
                        const SizedBox(width: 8),
                        Expanded(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Text(
                                dateLabel(recording.started),
                                style: const TextStyle(fontWeight: FontWeight.bold),
                              ),
                              Text(
                                '${recording.cameraRole} · ${bytesLabel(recording.bytes)}',
                                style: const TextStyle(color: ColorsX.muted),
                              ),
                              Text(
                                recording.sealed
                                    ? 'AES-GCM sealed · #${recording.evidenceSequence}'
                                    : 'Legacy · no capture-time signature',
                                style: TextStyle(
                                  color: recording.sealed ? ColorsX.green : ColorsX.amber,
                                ),
                              ),
                              if (recording.protected)
                                const Text('Incident locked', style: TextStyle(color: ColorsX.amber)),
                            ],
                          ),
                        ),
                        PopupMenuButton<String>(
                          onSelected: (action) {
                            switch (action) {
                              case 'protect':
                                controller.toggleProtection(recording);
                                break;
                              case 'verify':
                                controller.verifyEvidence(recording);
                                break;
                              case 'gps':
                                controller.saveGps(recording);
                                break;
                              case 'decode':
                                controller.verify(recording);
                                break;
                              case 'delete':
                                confirmDelete(context, recording);
                                break;
                              default:
                                controller.mediaAction(recording, action);
                            }
                          },
                          itemBuilder: (_) => [
                            PopupMenuItem(value: 'play', enabled: ready, child: const Text('Play')),
                            PopupMenuItem(value: 'share', enabled: ready, child: const Text('Share MP4')),
                            PopupMenuItem(value: 'save', enabled: ready, child: const Text('Save MP4 to Files / USB')),
                            PopupMenuItem(value: 'gps', enabled: ready && recording.sessionId.isNotEmpty, child: const Text('Save paired GPS CSV')),
                            PopupMenuItem(value: 'shareEvidence', enabled: ready && recording.sealed, child: const Text('Share signed evidence ZIP')),
                            PopupMenuItem(value: 'saveEvidence', enabled: ready && recording.sealed, child: const Text('Save signed evidence ZIP')),
                            PopupMenuItem(value: 'verify', enabled: ready, child: const Text('Verify SHA-256 and evidence chain')),
                            PopupMenuItem(value: 'decode', enabled: ready, child: const Text('FFmpeg decode check')),
                            PopupMenuItem(
                              value: 'protect',
                              enabled: !controller.busy,
                              child: Text(recording.protected ? 'Unlock incident' : 'Lock incident'),
                            ),
                            PopupMenuItem(
                              value: 'delete',
                              enabled: ready && !recording.protected,
                              child: const Text('Delete', style: TextStyle(color: ColorsX.red)),
                            ),
                          ],
                        ),
                      ],
                    ),
                  ),
                );
              },
            ),
          ),
      ],
    );
  }
}

// =============================================================================
// STORAGE
// =============================================================================

class StoragePage extends StatelessWidget {
  final DriveController controller;

  const StoragePage({super.key, required this.controller});

  @override
  Widget build(BuildContext context) {
    final s = controller.settings;

    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        const Text(
          'Loop storage',
          style: TextStyle(fontSize: 30, fontWeight: FontWeight.w800),
        ),
        const SizedBox(height: 14),
        Panel(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                bytesLabel(controller.storage.recordings),
                style: const TextStyle(
                  fontSize: 36,
                  fontWeight: FontWeight.bold,
                ),
              ),
              const Text(
                'Current recording storage',
                style: TextStyle(color: ColorsX.muted),
              ),
              const SizedBox(height: 18),
              Text('Protected: ${bytesLabel(controller.storage.protected)}'),
              Text('Free: ${bytesLabel(controller.storage.free)}'),
              Text('Segments: ${controller.storage.count}'),
              Text('Encrypting: ${controller.storage.pendingSeals}'),
              if (controller.storage.missingSealed > 0)
                Text(
                  'Missing sealed recordings: ${controller.storage.missingSealed}',
                  style: const TextStyle(color: ColorsX.red),
                ),
              Text('Pressure: ${controller.storage.pressure.name}'),
            ],
          ),
        ),
        const SizedBox(height: 14),
        Panel(
          child: Column(
            children: [
              DropdownButtonFormField<int>(
                initialValue: s.storageBytes,
                decoration: const InputDecoration(
                  labelText: 'Maximum loop storage',
                ),
                items: [1, 2, 4, 8, 16, 32, 64, 128, 256]
                    .map(
                      (gb) => DropdownMenuItem(
                        value: gb * App.gib,
                        child: Text('$gb GiB'),
                      ),
                    )
                    .toList(),
                onChanged: controller.recorder.active
                    ? null
                    : (value) {
                        if (value != null) {
                          controller.updateSettings({'storageBytes': value});
                        }
                      },
              ),
              const SizedBox(height: 14),
              DropdownButtonFormField<int>(
                initialValue: s.reserveBytes,
                decoration: const InputDecoration(
                  labelText: 'Free-space reserve',
                ),
                items: [1, 2, 4, 8, 16, 32]
                    .map(
                      (gb) => DropdownMenuItem(
                        value: gb * App.gib,
                        child: Text('$gb GiB'),
                      ),
                    )
                    .toList(),
                onChanged: controller.recorder.active
                    ? null
                    : (value) {
                        if (value != null) {
                          controller.updateSettings({'reserveBytes': value});
                        }
                      },
              ),
              const SizedBox(height: 14),
              DropdownButtonFormField<int>(
                initialValue: s.retentionHours,
                decoration: const InputDecoration(
                  labelText: 'Maximum recording age',
                ),
                items: [6, 12, 24, 48, 72, 168, 336, 720]
                    .map(
                      (hours) => DropdownMenuItem(
                        value: hours,
                        child: Text(
                          hours < 24 ? '$hours hours' : '${hours ~/ 24} days',
                        ),
                      ),
                    )
                    .toList(),
                onChanged: controller.recorder.active
                    ? null
                    : (value) {
                        if (value != null) {
                          controller.updateSettings({'retentionHours': value});
                        }
                      },
              ),
              const SizedBox(height: 14),
              DropdownButtonFormField<int>(
                initialValue: s.segmentSeconds,
                decoration: const InputDecoration(
                  labelText: 'Segment duration',
                ),
                items: [30, 60, 120, 180, 300]
                    .map(
                      (seconds) => DropdownMenuItem(
                        value: seconds,
                        child: Text('$seconds seconds'),
                      ),
                    )
                    .toList(),
                onChanged: controller.recorder.active
                    ? null
                    : (value) {
                        if (value != null) {
                          controller.updateSettings({'segmentSeconds': value});
                        }
                      },
              ),
              SwitchListTile(
                title: const Text('Adaptive retention'),
                subtitle: const Text(
                  'Automatically shorten the loop if other data consumes disk space.',
                ),
                value: s.adaptiveRetention,
                onChanged: controller.recorder.active
                    ? null
                    : (value) {
                        controller.updateSettings({'adaptiveRetention': value});
                      },
              ),
              SwitchListTile(
                title: const Text('Adaptive quality'),
                subtitle: const Text(
                  'Permit native bitrate reduction under thermal or storage pressure.',
                ),
                value: s.adaptiveQuality,
                onChanged: controller.recorder.active
                    ? null
                    : (value) {
                        controller.updateSettings({'adaptiveQuality': value});
                      },
              ),
            ],
          ),
        ),
        const SizedBox(height: 14),
        OutlinedButton.icon(
          onPressed: controller.maintenance,
          icon: const Icon(Icons.cleaning_services),
          label: const Text('Run safe loop maintenance'),
        ),
      ],
    );
  }
}

// =============================================================================
// SETTINGS
// =============================================================================

class SettingsPage extends StatelessWidget {
  final DriveController controller;

  const SettingsPage({super.key, required this.controller});

  @override
  Widget build(BuildContext context) {
    final s = controller.settings;

    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        const Text(
          'Settings',
          style: TextStyle(fontSize: 30, fontWeight: FontWeight.w800),
        ),
        const SizedBox(height: 14),
        Panel(
          child: Column(
            children: [
              DropdownButtonFormField<CaptureMode>(
                initialValue: s.mode,
                decoration: const InputDecoration(labelText: 'Capture mode'),
                items: const [
                  DropdownMenuItem(
                    value: CaptureMode.recordOnly,
                    child: Text('Record only — maximum efficiency'),
                  ),
                  DropdownMenuItem(
                    value: CaptureMode.recordAndPreview,
                    child: Text('Record + display'),
                  ),
                  DropdownMenuItem(
                    value: CaptureMode.previewOnly,
                    child: Text('Live display only'),
                  ),
                ],
                onChanged: controller.recorder.active
                    ? null
                    : (value) {
                        if (value != null) {
                          controller.updateSettings({'mode': value.name});
                        }
                      },
              ),
              ListTile(
                leading: const Icon(Icons.route_rounded),
                title: const Text('GPS mileage'),
                subtitle: Text(mileageModes[s.mileage.mode]!),
                trailing: const Icon(Icons.chevron_right),
                onTap: () => controller.navigate(Page.mileage),
              ),
              SwitchListTile(
                title: const Text('Record audio'),
                subtitle: Text(
                  controller.audioSupported
                      ? 'Record a local microphone track.'
                      : 'Unavailable until the native audio muxer is implemented.',
                ),
                value: controller.audioSupported && s.audio,
                onChanged:
                    controller.recorder.active || !controller.audioSupported
                    ? null
                    : (value) {
                        controller.updateSettings({'audio': value});
                      },
              ),
              SwitchListTile(
                title: const Text('Thermal protection'),
                value: s.thermalProtection,
                onChanged: controller.recorder.active
                    ? null
                    : (value) {
                        controller.updateSettings({'thermalProtection': value});
                      },
              ),
              SwitchListTile(
                title: const Text('Auto-start capture'),
                value: s.autoStart,
                onChanged: controller.recorder.active
                    ? null
                    : (value) {
                        controller.updateSettings({'autoStart': value});
                      },
              ),
              SwitchListTile(
                title: const Text('Keep display awake'),
                value: s.keepAwake,
                onChanged: controller.recorder.active
                    ? null
                    : (value) {
                        controller.updateSettings({'keepAwake': value});
                      },
              ),
            ],
          ),
        ),
        const SizedBox(height: 14),
        const Panel(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              ListTile(
                contentPadding: EdgeInsets.zero,
                leading: Icon(Icons.lock, color: ColorsX.green),
                title: Text('AES-256-GCM evidence vault'),
                subtitle: Text(
                  'New finalized clips are encrypted and SHA-256 hashed. '
                  'A Keystore ECDSA signature authenticates each ledger link.',
                ),
              ),
              ListTile(
                contentPadding: EdgeInsets.zero,
                leading: Icon(Icons.key, color: ColorsX.green),
                title: Text('Android secure key storage'),
              ),
              ListTile(
                contentPadding: EdgeInsets.zero,
                leading: Icon(Icons.wifi_off, color: ColorsX.green),
                title: Text('No network camera support'),
              ),
            ],
          ),
        ),
      ],
    );
  }
}

// =============================================================================
// DIAGNOSTICS
// =============================================================================

class DiagnosticsPage extends StatelessWidget {
  final DriveController controller;

  const DiagnosticsPage({super.key, required this.controller});

  Widget row(String name, String value) {
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 8),
      child: Row(
        children: [
          Expanded(
            child: Text(name, style: const TextStyle(color: ColorsX.muted)),
          ),
          Text(value),
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final r = controller.recorder;
    final t = controller.telemetry;

    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        const Text(
          'System diagnostics',
          style: TextStyle(fontSize: 30, fontWeight: FontWeight.w800),
        ),
        const SizedBox(height: 14),
        Panel(
          child: Column(
            children: [
              row('Recorder', r.state.name),
              row('Encoder', r.encoder ?? 'Inactive'),
              row('Codec', r.codec.name),
              row('Hardware acceleration', r.hardware ? 'Active' : 'Inactive'),
              row('Frames', '${r.frames}'),
              row('Written', bytesLabel(r.bytes)),
              row('FPS', r.fps.toStringAsFixed(2)),
              row('Free disk', bytesLabel(t.freeBytes)),
              row('Total disk', bytesLabel(t.totalBytes)),
              row('RAM available', bytesLabel(t.availableRam)),
              row('Thermal', t.thermal.name),
            ],
          ),
        ),
      ],
    );
  }
}
