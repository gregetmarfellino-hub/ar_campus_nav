import 'dart:collection';

import '../models/nav_edge.dart';
import '../models/route_result.dart';
import '../models/venue.dart';

class RouteEngine {
  const RouteEngine();

  RouteResult shortestPath({
    required Venue venue,
    required String startNodeId,
    required String destinationNodeId,
    bool measuredOnly = false,
  }) {
    if (startNodeId == destinationNodeId) {
      final node = venue.nodeById(startNodeId);
      return RouteResult(
        nodes: [node],
        legs: const [],
        totalDistanceMeters: 0,
      );
    }

    final nodesById = {
      for (final node in venue.nodes) node.id: node,
    };

    if (!nodesById.containsKey(startNodeId) ||
        !nodesById.containsKey(destinationNodeId)) {
      throw StateError('Route start or destination does not exist.');
    }

    // Build adjacency once so a route request during camera tracking does
    // not rebuild the node table at each waypoint.
    final neighbors = <String, List<NavEdge>>{};
    for (final edge in venue.edges) {
      if (!edge.accessible || (measuredOnly && !edge.measured3D)) continue;
      final a = nodesById[edge.from], b = nodesById[edge.to];
      if (a == null || b == null) continue;
      if (!edge.distanceMeters.isFinite || edge.distanceMeters < 0) continue;
      if (a.floor != b.floor) {
        final kind = edge.transitionType;
        if (kind != 'stairs' && kind != 'elevator') continue;
        if (!edge.measured3D && (a.type != kind || b.type != kind)) continue;
      } else if (edge.transitionType != null) {
        continue;
      }
      (neighbors[edge.from] ??= []).add(edge);
      if (edge.bidirectional) (neighbors[edge.to] ??= []).add(edge);
    }
    final previous = <String, String>{};
    final via = <String, NavEdge>{};
    final distances = <String, double>{startNodeId: 0};
    final queue = SplayTreeMap<double, List<String>>()..[0] = [startNodeId];
    while (queue.isNotEmpty) {
      final distance = queue.firstKey()!;
      final entries = queue[distance]!;
      final current = entries.removeLast();
      if (entries.isEmpty) queue.remove(distance);
      if (distances[current] != distance) continue;
      if (current == destinationNodeId) break;
      for (final edge in neighbors[current] ?? const <NavEdge>[]) {
        final next = edge.from == current ? edge.to : edge.from;
        final candidate = distance + edge.distanceMeters;
        if (candidate < (distances[next] ?? double.infinity)) {
          distances[next] = candidate;
          previous[next] = current;
          via[next] = edge;
          (queue[candidate] ??= []).add(next);
        }
      }
    }

    final totalDistance = distances[destinationNodeId] ?? double.infinity;
    if (totalDistance == double.infinity) {
      throw StateError('No accessible route exists between these points.');
    }

    final reversedIds = <String>[destinationNodeId];
    var cursor = destinationNodeId;

    while (cursor != startNodeId) {
      final prior = previous[cursor];
      if (prior == null) {
        throw StateError('Route reconstruction failed.');
      }
      reversedIds.add(prior);
      cursor = prior;
    }

    final routeIds = reversedIds.reversed.toList(growable: false);
    final routeNodes = routeIds
        .map((id) => nodesById[id]!)
        .toList(growable: false);

    final legs = <RouteLeg>[];
    for (var index = 0; index < routeIds.length - 1; index++) {
      final from = routeIds[index];
      final to = routeIds[index + 1];
      final edge = via[to]!;
      legs.add(
        RouteLeg(
          from: nodesById[from]!,
          to: nodesById[to]!,
          distanceMeters: edge.distanceMeters,
          transitionType: edge.transitionType,
          measured3D: edge.measured3D,
        ),
      );
    }

    return RouteResult(
      nodes: routeNodes,
      legs: legs,
      totalDistanceMeters: totalDistance,
    );
  }
}
