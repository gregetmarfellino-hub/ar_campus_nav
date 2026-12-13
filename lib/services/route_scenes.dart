import 'dart:convert';
import 'dart:math' as math;

import '../models/anchor_point.dart';
import '../models/entrance_scene.dart';
import '../models/nav_node.dart';

/// Only measured checkpoints on the selected path may restore a route.
/// Compute their marker transforms relative to the chosen start marker,
/// independently of the walkable nodes (which may be metres from the wall).
abstract final class RouteScenes {
  static List<Map<String, dynamic>> build({
    required List<NavNode> nodes,
    required AnchorPoint start,
    required List<AnchorPoint> anchors,
  }) {
    if (start.offlineSceneBase64 == null) return const [];
    if (!start.offlineCheckpointReady || nodes.isEmpty || nodes.first.id != start.nodeId) {
      throw const FormatException('Choose a saved entrance at the route start.');
    }
    final indices = {for (var i = 0; i < nodes.length; i++) nodes[i].id: i};
    final angle = start.checkpointFacingDegrees! * math.pi / 180;
    final cosine = math.cos(angle);
    final sine = math.sin(angle);
    final result = <Map<String, dynamic>>[];
    for (final a in [start, ...anchors.where((a) => a.id != start.id)]) {
      final index = indices[a.nodeId];
      if (index == null || a.offlineSceneBase64 == null) continue;
      // A partial local checkpoint has no usable view. Keep it out of
      // re-lock choices, just as it is excluded from initial recognition.
      // The selected start above and shared project imports stay strict.
      if (!a.offlineCheckpointReady) continue;
      EntranceSceneData.checkShared(
        a.offlineSceneBase64,
        a.offlineVisualReferencePngBase64,
        a.offlineCheckpointReady && nodes[index].floor == a.floor,
      );
      final dx = a.checkpointRightMeters! - start.checkpointRightMeters!;
      final df = a.checkpointForwardMeters! - start.checkpointForwardMeters!;
      result.add({
        'index': index,
        'label': a.label,
        'scene': base64Decode(a.offlineSceneBase64!),
        'preview': base64Decode(a.offlineVisualReferencePngBase64!),
        'right': dx * cosine - df * sine,
        'forward': dx * sine + df * cosine,
        'up': a.checkpointUpMeters! - start.checkpointUpMeters!,
        'facing': a.checkpointFacingDegrees! - start.checkpointFacingDegrees!,
      });
    }
    // Keep the selected start first even for two markers on the same node.
    return [result.first, ...(result.skip(1).toList()
      ..sort((a, b) => (a['index'] as int).compareTo(b['index'] as int)))];
  }
}
