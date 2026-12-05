import 'dart:io';
import 'package:flutter_test/flutter_test.dart';

void main() {
  test('entrance capture searches nearby real surface patches and preserves metric scale', () {
    final native = File(
      'android/app/src/main/kotlin/com/example/ar_campus_nav/ArCoreTrackingEngine.kt',
    ).readAsStringSync();
    final capture = native.substring(
      native.indexOf('private fun captureOfflineStartReference('),
      native.indexOf('private fun findPlaneHit('),
    );
    expect(capture, contains('centerX - offset'));
    expect(capture, contains('centerY + offset'));
    expect(capture, contains('findPlaneHit(frame, centerX, centerY, null)'));
    expect(capture, contains('findPlaneHit(frame, centerX - h, centerY, plane)'));
    expect(capture, contains('referenceWidthMeters = measured.width'));
    expect(capture, contains('centerViewX = centerX / view.width.toFloat()'));
    expect(capture, contains('centerViewY = centerY / view.height.toFloat()'));
    expect(capture, contains('quality < 7.0'));
    expect(native, contains('centerViewX - halfViewX'));
    expect(native, contains('SystemClock.elapsedRealtime() + 5000L'));
    expect(native, contains('now < offlineCaptureDeadlineMs'));
    expect(native, contains('now - offlineCaptureLastAttemptMs < 400L'));
  });

  test('only a tiny unsaved unmarked start can be restarted after failed entrance', () {
    final mapper = File('lib/screens/continuous_3d_mapping_screen.dart')
        .readAsStringSync();
    final action = mapper.substring(
      mapper.indexOf('Future<void> _placeOfflineCheckpoint()'),
      mapper.indexOf('Future<void> _markLandmark()'),
    );
    expect(action, contains('_markers.isEmpty && _points.length <= 3'));
    expect(action, contains('_draftSavedPoints == 0 && !_draftSaving'));
    expect(action, contains('<= 0.30'));
    expect(action, contains('_restartEmptyStartAfterEntrance = !stored && emptyStart'));
    expect(action, contains('_automaticRecoveryPending = !wasPaused'));
    expect(action, contains('!placement.hasOfflineReference'));
    final recovery = mapper.substring(
      mapper.indexOf('if (_restartEmptyStartAfterEntrance) {', mapper.indexOf('// A cancelled entrance')),
      mapper.indexOf('final next = _pointFrom(pose);', mapper.indexOf('if (_paused) {', mapper.indexOf('// A cancelled entrance'))),
    );
    expect(recovery, contains('pose.timestampNanos <= _resumeAfterPoseNanos'));
    expect(recovery, contains('_recoverySamples >= 6'));
    expect(recovery, contains('..clear()'));
    expect(recovery, contains('if (gap <= 0.80)'));
  });
}
