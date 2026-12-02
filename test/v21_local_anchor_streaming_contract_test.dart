import 'dart:io';
import 'package:flutter_test/flutter_test.dart';

void main() {
  test('V21 uses a local anchor without resetting the saved map coordinates', () {
    final source = File('android/app/src/main/kotlin/com/example/ar_campus_nav/ArCoreTrackingEngine.kt').readAsStringSync();
    final mapPose = source.substring(
      source.indexOf('private fun navigationMapPose()'),
      source.indexOf('private fun clearPendingRouteAnchor()'),
    );
    expect(mapPose, contains('anchor.pose.compose(Pose.makeTranslation('));
    expect(mapPose, contains('-offset[0], -offset[1], -offset[2]'));
    final handoff = source.substring(
      source.indexOf('private fun updateLocalRouteAnchor('),
      source.indexOf('private data class LocalRouteRibbon('),
    );
    expect(handoff, contains('distance >= 3f'));
    expect(handoff, contains('navigationPendingStableFrames >= 3'));
    expect(handoff, contains('positionError <= 0.20f && axisError <= 0.30f'));
    expect(handoff, contains('navigationWorldAnchor = pending'));
    expect(handoff, contains('navigationChunkOffset = offset'));
    expect(handoff, contains('active.detach()'));
    expect(handoff, isNot(contains('activeRouteIndex =')));
    expect(handoff, contains('if (distance > 7f)'));
  });

  test('V21 clips the actual path and never labels an artificial endpoint as destination', () {
    final source = File('android/app/src/main/kotlin/com/example/ar_campus_nav/ArCoreTrackingEngine.kt').readAsStringSync();
    final ribbon = source.substring(
      source.indexOf('private fun localRouteRibbon('),
      source.indexOf('private fun navigationAnchorLocalPoint('),
    );
    expect(ribbon, contains('minOf(4f, 7.5f - vectorDistance'));
    expect(ribbon, contains('lerp(previous, target, budget / length)'));
    expect(ribbon, contains('LocalRouteRibbon(visible, false)'));
    expect(source, contains('drawDestination = chunk.reachesDestination'));
  });
}
