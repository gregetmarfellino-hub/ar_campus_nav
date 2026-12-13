import 'dart:math' as math;
import '../models/nav_node.dart';
import '../models/nav_edge.dart';
import '../models/venue.dart';
import 'venue_codec.dart';

class SectionAlignment {
  const SectionAlignment(this.venue, this.sharedNames, this.maxErrorMeters);
  final Venue venue;
  final List<String> sharedNames;
  final double maxErrorMeters;
}

/// Experimental gravity-aligned rigid registration. Three explicitly named
/// shared physical junctions supply a yaw, translation and a held geometry
/// consistency check. This is NOT automatic SLAM or verified live AR.
class SectionAlignmentService {
  const SectionAlignmentService();

  static Set<String> sharedJoinNames(Iterable<String> a, Iterable<String> b) {
    Set<String> names(Iterable<String> list) => list
        .map((n) => n.trim().toLowerCase())
        .where((n) => n.startsWith('join ') && n.length >= 6)
        .toSet();
    return names(a).intersection(names(b));
  }

  Map<String, NavNode> _joins(Venue venue) {
    final result = <String, NavNode>{};
    for (final d in venue.destinations) {
      final name = d.name.trim().toLowerCase();
      if (!name.startsWith('join ') || name.length < 6) continue;
      if (result.containsKey(name)) {
        throw StateError('Duplicate shared junction: ${d.name}');
      }
      result[name] = venue.nodeById(d.nodeId);
    }
    return result;
  }

  SectionAlignment align(Venue active, Venue incoming) {
    if (active.id != incoming.id) throw StateError('Recordings belong to different projects.');
    final a = _joins(active);
    final b = _joins(incoming);
    final names = a.keys.where(b.containsKey).toList()..sort();
    if (names.length < 3) {
      throw StateError('Found ${names.length} shared locations. Combining walks requires '
          'three common spots named JOIN A, JOIN B and JOIN C. To try a single walk, use Test this walk.');
    }
    final old = names.map((n) => a[n]!).toList();
    final fresh = names.map((n) => b[n]!).toList();
    if (old.map((n) => n.id).toSet().length != old.length ||
        fresh.map((n) => n.id).toSet().length != fresh.length) {
      throw StateError('Shared junctions must be distinct measured samples.');
    }
    for (var i = 0; i < old.length; i++) {
      if (old[i].floor != fresh[i].floor) {
        throw StateError('Floor mismatch at ${names[i]}.');
      }
    }
    double spread(List<NavNode> nodes) {
      double maxDistance = 0;
      for (final p in nodes) {
        for (final q in nodes) {
          final dx = p.x - q.x, dy = p.y - q.y;
          maxDistance = math.max(maxDistance, math.sqrt(dx * dx + dy * dy));
        }
      }
      return maxDistance;
    }
    if (spread(old) < 3 || spread(fresh) < 3) {
      throw StateError('Shared junctions must span at least 3 horizontal metres.');
    }
    double mean(List<NavNode> n, double Function(NavNode) f) =>
        n.map(f).reduce((x,y) => x+y) / n.length;
    final ax = mean(old, (p) => p.x), ay = mean(old, (p) => p.y);
    final bx = mean(fresh, (p) => p.x), by = mean(fresh, (p) => p.y);
    final dz = mean(old, (p) => p.upMeters) - mean(fresh, (p) => p.upMeters);
    double dot = 0, cross = 0;
    for (var i = 0; i < old.length; i++) {
      final x = fresh[i].x - bx, y = fresh[i].y - by;
      final u = old[i].x - ax, v = old[i].y - ay;
      dot += x*u+y*v;
      cross += x*v-y*u;
    }
    if (!dot.isFinite || !cross.isFinite || dot*dot+cross*cross < 1e-6) {
      throw StateError('Shared junction geometry cannot determine heading.');
    }
    final angle = math.atan2(cross, dot);
    final c = math.cos(angle), s = math.sin(angle);
    double tx(double x, double y) => ax+c*(x-bx)-s*(y-by);
    double ty(double x, double y) => ay+s*(x-bx)+c*(y-by);
    double error(NavNode p, NavNode q) {
      final dx = p.x-tx(q.x,q.y), dy = p.y-ty(q.x,q.y);
      final h = p.upMeters-q.upMeters-dz;
      return math.sqrt(dx*dx+dy*dy+h*h);
    }
    double maxError = 0;
    for (var i=0;i<old.length;i++) {
      maxError = math.max(maxError,error(old[i],fresh[i]));
    }
    if (!maxError.isFinite || maxError > 0.40) {
      throw StateError('Alignment rejected: shared junction mismatch ${maxError.toStringAsFixed(2)} m (limit 0.40 m).');
    }
    final ids = active.nodes.map((n)=>n.id).toSet();
    if (incoming.nodes.any((n)=>ids.contains(n.id)) ||
        incoming.anchors.any((n)=>active.anchors.any((a)=>a.id==n.id)) ||
        incoming.destinations.any((n)=>active.destinations.any((a)=>a.id==n.id))) {
      throw StateError('Duplicate IDs: do not merge an edited copy into its own source.');
    }
    const codec = VenueCodec();
    final json = codec.toJson(incoming);
    final nodes = (json['nodes'] as List).cast<Map<String,dynamic>>();
    for (final node in nodes) {
      final x = (node['x'] as num).toDouble(), y = (node['y'] as num).toDouble();
      node['x'] = tx(x,y); node['y'] = ty(x,y);
      node['up_m'] = (node['up_m'] as num).toDouble()+dz;
    }
    final anchors = (json['anchors'] as List).cast<Map<String,dynamic>>();
    for (final anchor in anchors) {
      if (anchor['checkpoint_right_m'] is num && anchor['checkpoint_forward_m'] is num) {
        final x = (anchor['checkpoint_right_m'] as num).toDouble();
        final y = (anchor['checkpoint_forward_m'] as num).toDouble();
        anchor['checkpoint_right_m'] = tx(x,y);
        anchor['checkpoint_forward_m'] = ty(x,y);
        if (anchor['checkpoint_up_m'] is num) {
          anchor['checkpoint_up_m'] = (anchor['checkpoint_up_m'] as num).toDouble()+dz;
        }
        if (anchor['checkpoint_facing_deg'] is num) {
          anchor['checkpoint_facing_deg'] =
              ((anchor['checkpoint_facing_deg'] as num).toDouble() - angle*180/math.pi + 360)%360;
        }
      }
    }
    final aligned = codec.fromJson(json);
    final bridges = <NavEdge>[
      for (var i=0;i<old.length;i++)
        // No claim that this cross-session join was continuously measured.
        // Route preview is allowed, live AR across it is deliberately gated.
        NavEdge(from: old[i].id, to: fresh[i].id,
          distanceMeters: math.max(0.01,error(old[i],fresh[i])),
          measured3D: false),
    ];
    return SectionAlignment(
      Venue(id: active.id,name: active.name,
        description: 'Aligned 3D recording sections. Cross-section routes are preview-only pending field verification.',
        defaultStartNodeId: active.defaultStartNodeId,
        floors: ({...active.floors,...aligned.floors}.toList()..sort()),
        nodes: [...active.nodes,...aligned.nodes],
        edges: [...active.edges,...aligned.edges,...bridges],
        destinations: [...active.destinations,...aligned.destinations.where(
          (d)=>!names.contains(d.name.trim().toLowerCase()))],
        anchors: [...active.anchors,...aligned.anchors]),
      names, maxError);
  }
}
