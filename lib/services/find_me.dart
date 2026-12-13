import 'dart:convert';
import 'dart:math' as math;

import '../models/anchor_point.dart';
import '../models/destination.dart';
import '../models/entrance_scene.dart';
import '../models/venue.dart';
import '../models/route_result.dart';
import 'ar_route_coordinates.dart';
import 'route_engine.dart';
import 'route_scenes.dart';
import 'venue_map_semantics.dart';

/// One search covers the entire selected map, including disconnected walks.
/// Excluding unreachable places during recognition could turn a look-alike on
/// an unreachable floor into a false match on the destination floor.
class FindMe {
  FindMe(this.venue)
    : candidates = List.unmodifiable(venue.anchors.where(supported));

  final Venue venue;
  final List<AnchorPoint> candidates;

  static bool supported(AnchorPoint a) =>
      a.offlineSceneBase64 != null && a.offlineCheckpointReady;

  List<Destination> get targets {
    final places = [
      ...venue.destinations,
      ...VenueMapSemantics.floorEntryTargets(venue),
      ...VenueMapSemantics.recordedRouteEndTargets(venue),
    ];
    final used = places.map((d) => d.nodeId).toSet();
    return [
      ...places,
      for (final a in candidates)
        if (used.add(a.nodeId))
          Destination(
            id: 'find_${a.id}',
            name: a.label,
            nodeId: a.nodeId,
            category: 'entrance',
          ),
      if (used.add(venue.defaultStartNodeId))
        Destination(
          id: 'find_start',
          name: 'Recorded start',
          nodeId: venue.defaultStartNodeId,
          category: 'start',
        ),
    ];
  }

  /// Regular AR may suggest a guide photo. It never filters recognition.
  List<Map<String, dynamic>> searchData({String? guideId}) {
    final nodes = {for (final n in venue.nodes) n.id: n};
    if (candidates.isEmpty) {
      throw const FormatException('Add a 3D entrance to this walk first.');
    }
    if (candidates.map((a) => a.id).toSet().length != candidates.length) {
      throw const FormatException('Two checkpoints have the same ID.');
    }
    return candidates.map((a) {
      EntranceSceneData.checkShared(
        a.offlineSceneBase64,
        a.offlineVisualReferencePngBase64,
        nodes[a.nodeId]?.floor == a.floor,
      );
      return <String, dynamic>{
        'id': a.id,
        'label': a.label,
        if (a.id == guideId) 'guide': true,
        'floor': a.floor,
        'scene': base64Decode(a.offlineSceneBase64!),
      };
    }).toList();
  }

  RouteResult routeFrom(AnchorPoint anchor, String destination) {
    final route = const RouteEngine().shortestPath(
      venue: venue,
      startNodeId: anchor.nodeId,
      destinationNodeId: destination,
      measuredOnly: true,
    );
    if (route.legs.isNotEmpty && !route.hasMeasured3DContinuity) {
      throw StateError('No verified continuous route from this checkpoint.');
    }
    return route;
  }

  /// Native passes a verified camera position relative to the marker, in
  /// right, up, forward metres. Start at its measured walkable node only.
  /// A parallel corridor behind the wall must never win by proximity.
  Map<String, dynamic> resolve({
    required String id,
    required String destination,
    required double right,
    required double up,
    required double forward,
  }) {
    final anchor = candidates.singleWhere((a) => a.id == id);
    final start = venue.nodeById(anchor.nodeId);
    final theta = anchor.checkpointFacingDegrees! * math.pi / 180;
    final dx = start.x - anchor.checkpointRightMeters!;
    final dy = start.y - anchor.checkpointForwardMeters!;
    final dr = dx * math.cos(theta) - dy * math.sin(theta) - right;
    final df = dx * math.sin(theta) + dy * math.cos(theta) - forward;
    final du = start.upMeters - anchor.checkpointUpMeters! - up;
    final gap = math.sqrt(dr * dr + df * df);
    if (start.floor != anchor.floor ||
        !gap.isFinite ||
        !du.isFinite ||
        gap > 2.0 ||
        du.abs() > 1.1) {
      return {
        'message': 'Move closer to the saved viewpoint at ${anchor.label}.',
      };
    }
    if (start.id == destination) {
      if (gap * gap + du * du <= .85 * .85) return {'arrived': true};
      return {'message': 'Destination nearby. Move closer to ${anchor.label}.'};
    }

    // Find usable measured paths even when an unverified preview bridge
    // would be shorter. Never start live guidance on that bridge.
    final route = routeFrom(anchor, destination);
    final points = ArRouteCoordinates.from3DCheckpointNodes(
      route.nodes,
      checkpointRightMeters: anchor.checkpointRightMeters!,
      checkpointForwardMeters: anchor.checkpointForwardMeters!,
      checkpointFacingDegrees: anchor.checkpointFacingDegrees!,
      checkpointUpMeters: anchor.checkpointUpMeters!,
    );
    return {
      'id': id,
      'points': points,
      'scenes': RouteScenes.build(
        nodes: route.nodes,
        start: anchor,
        anchors: candidates,
      ),
    };
  }
}
