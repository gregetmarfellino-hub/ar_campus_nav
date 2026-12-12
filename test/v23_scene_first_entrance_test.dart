import 'dart:io';
import 'dart:typed_data';

import 'package:ar_campus_nav/services/ar_pose_service.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  test('scene-first capture validates a real image before creating a marker', () {
    final native = File(
      'android/app/src/main/kotlin/com/example/ar_campus_nav/ArCoreTrackingEngine.kt',
    ).readAsStringSync();
    final frame = native.substring(
      native.indexOf('private fun handleQrPlacementFrame('),
      native.indexOf('private fun handleSceneFirstEntrance('),
    );
    expect(frame.indexOf('handleSceneFirstEntrance(frame, currentPose)'),
      lessThan(frame.indexOf('val cameraForward = currentPose')));
    final scene = native.substring(
      native.indexOf('private fun handleSceneFirstEntrance('),
      native.indexOf('private data class OfflineReferenceCapture('),
    );
    expect(scene, contains('scanner.poll(frame'));
    expect(scene, isNot(contains('findPlaneHit')));
    expect(scene, isNot(contains('captureOfflineStartReference(')));
    expect(scene.indexOf('scanner.poll(frame'),
      lessThan(scene.indexOf('session?.createAnchor(pose)')));
    expect(scene, contains('qrCheckpointWorldAnchor = newAnchor'));
    expect(scene, contains('trackingLocalPosition(result.camera)'));
    expect(scene, contains('"capture_camera_timestamp_ms"'));
    // A null check reads the origin. Only assignments move the path.
    expect(RegExp(r'\btracking(OriginPosition|Forward[ZX]|Right[ZX])\s*=(?!=)')
        .hasMatch(scene), isFalse);
    final capture = native.substring(
      native.indexOf('private fun captureMeasuredReferenceAt('),
      native.indexOf('private fun findPlaneHit('),
    );
    expect(capture, contains('validationDatabase.addImage("entrance_quality_check", bitmap, referenceWidthMeters)'));
    expect(capture, contains('ImageInsufficientQualityException'));
    expect(capture, contains('referenceWidthMeters = measured.width'));
    expect(scene, contains('"offline_scene"'));
    expect(scene, contains('"offline_reference_png"'));
    expect(native, contains('if (qrPlacementPreserveFrame || qrPlacementSnapToSurface) View.GONE'));
  });

  test('measured scan coordinates are optional and prior payloads remain readable', () {
    final old = <String, dynamic>{
      'right_m': 2.0, 'forward_m': 3.0, 'up_m': 1.0, 'facing_deg': 90.0,
      'offline_reference_png': Uint8List.fromList([1, 2, 3]),
      'offline_reference_width_m': 0.42,
      'offline_start_offset_x': 0.01, 'offline_start_offset_y': 0.02,
      'offline_start_offset_z': 0.03, 'offline_start_forward_x': 0.0,
      'offline_start_forward_y': 1.0, 'offline_start_forward_z': 0.0,
    };
    final legacy = VisualQrPlacement.fromMap(old);
    expect(legacy.hasOfflineReference, isTrue);
    expect(legacy.captureCameraRightMeters, isNull);
    final scanned = VisualQrPlacement.fromMap({
      ...old,
      'capture_camera_right_m': 0.4,
      'capture_camera_forward_m': 1.2,
      'capture_camera_up_m': 0.1,
      'capture_camera_timestamp_ms': 1234,
    });
    expect(scanned.captureCameraRightMeters, 0.4);
    expect(scanned.captureCameraForwardMeters, 1.2);
    expect(scanned.captureCameraUpMeters, 0.1);
    expect(scanned.captureCameraTimestampMs, 1234);
    expect(scanned.rightMeters, legacy.rightMeters);
  });

  test('first entrance changes only an empty unsaved path, not existing geometry', () {
    final mapper = File('lib/screens/continuous_3d_mapping_screen.dart')
        .readAsStringSync();
    final action = mapper.substring(
      mapper.indexOf('Future<void> _placeOfflineCheckpoint()'),
      mapper.indexOf('Future<void> _markLandmark()'),
    );
    expect(action, contains('_markers.isEmpty && _points.length <= 3'));
    expect(action, contains('_draftSavedPoints == 0 && !_draftSaving'));
    expect(action, contains('if (emptyStart && right != null && right.isFinite'));
    expect(action, contains('..add(linkedPoint)'));
    expect(action, contains('pointIndex: linkedIndex'));
    expect(action, contains('checkpointRightMeters: placement.rightMeters'));
    expect(action, contains('preserveMappingFrame: true'));
  });
}
