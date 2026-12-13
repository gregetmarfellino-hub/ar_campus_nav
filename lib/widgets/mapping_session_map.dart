import 'dart:math' as math;

import 'package:flutter/material.dart';

import '../models/mapping_session.dart';
import '../services/floor_landing.dart';

class MappingSessionMap extends StatelessWidget {
  const MappingSessionMap({
    super.key,
    required this.session,
    this.height = 320,
    this.selectedPointIndex,
  });

  final MappingSession session;
  final double height;
  final int? selectedPointIndex;

  @override
  Widget build(BuildContext context) {
    return Container(
      height: height,
      clipBehavior: Clip.antiAlias,
      decoration: BoxDecoration(
        color: const Color(0xFF0D1527),
        borderRadius: BorderRadius.circular(22),
        border: Border.all(color: const Color(0x223B82F6)),
      ),
      child: CustomPaint(
        painter: _MappingSessionPainter(session.points, session.markers, session.effectiveSegmentStarts, selectedPointIndex),
        child: const SizedBox.expand(),
      ),
    );
  }
}

/// A snapshot of just this visit to a floor. Going back downstairs starts
/// another trail, even when the floor number was visited before.
class LiveFloorTrail extends StatelessWidget {
  const LiveFloorTrail({super.key, required this.points, required this.markers});
  final List<MappingPoint> points;
  final List<MappingMarker> markers;

  @override
  Widget build(BuildContext context) {
    final start = FloorLanding.trailStart(markers);
    final visible = points.skip(start).toList(growable: false);
    return RepaintBoundary(child: SizedBox(
      height: 148,
      width: double.infinity,
      child: CustomPaint(painter: _MappingSessionPainter(
        visible,
        markers.where((m) => m.pointIndex >= start && m.type != 'floor_level').toList(),
        const [0], null, live: true,
      )),
    ));
  }
}

class _MappingSessionPainter extends CustomPainter {
  const _MappingSessionPainter(this.points, this.markers, this.starts,
      this.selectedPointIndex, {this.live = false});

  final List<MappingPoint> points;
  final List<MappingMarker> markers;
  final List<int> starts;
  final int? selectedPointIndex;
  final bool live;

  @override
  void paint(Canvas canvas, Size size) {

    final gridPaint = Paint()
      ..color = const Color(0x143A4B68)
      ..strokeWidth = 1;
    for (var x = 20.0; x < size.width; x += 40) {
      canvas.drawLine(Offset(x, 0), Offset(x, size.height), gridPaint);
    }
    for (var y = 20.0; y < size.height; y += 40) {
      canvas.drawLine(Offset(0, y), Offset(size.width, y), gridPaint);
    }

    if (points.isEmpty) return;

    var minX = points.first.xMeters;
    var maxX = points.first.xMeters;
    var minY = points.first.yMeters;
    var maxY = points.first.yMeters;

    for (final point in points) {
      minX = math.min(minX, point.xMeters);
      maxX = math.max(maxX, point.xMeters);
      minY = math.min(minY, point.yMeters);
      maxY = math.max(maxY, point.yMeters);
    }

    final pad = live ? 16.0 : 34.0;
    final spanX = math.max(4.0, maxX - minX);
    final spanY = math.max(4.0, maxY - minY);
    final scale = math.min(
      (size.width - pad * 2) / spanX,
      (size.height - pad * 2) / spanY,
    );

    Offset project(double x, double y) {
      return Offset(
        size.width / 2 + (x - (minX + maxX) / 2) * scale,
        size.height / 2 - (y - (minY + maxY) / 2) * scale,
      );
    }

    final start = project(points.first.xMeters, points.first.yMeters);
    final path = Path()..moveTo(start.dx, start.dy);
    final boundaries = starts.toSet();
    for (var index = 1; index < points.length; index++) {
      final point = points[index];
      final p = project(point.xMeters, point.yMeters);
      if (boundaries.contains(index)) {
        path.moveTo(p.dx, p.dy);
      } else {
        path.lineTo(p.dx, p.dy);
      }
    }

    canvas.drawPath(
      path,
      Paint()
        ..color = const Color(0xFF63C7FF)
        ..strokeWidth = 5
        ..style = PaintingStyle.stroke
        ..strokeCap = StrokeCap.round
        ..strokeJoin = StrokeJoin.round,
    );

    canvas.drawCircle(start, 7, Paint()..color = const Color(0xFF3DDC97));

    final end = project(points.last.xMeters, points.last.yMeters);
    canvas.drawCircle(end, 7, Paint()..color = const Color(0xFF72A7FF));

    // Each section is a distinct component. Highlight its starting point
    // without drawing a phantom line to the previous section.
    for (final index in starts.skip(1)) {
      final point = points[index];
      canvas.drawCircle(
        project(point.xMeters, point.yMeters),
        7,
        Paint()..color = const Color(0xFFFFC978),
      );
    }

    for (final marker in markers) {
      final p = project(marker.xMeters, marker.yMeters);
      final color = switch (marker.type) {
        'destination' => const Color(0xFFFF6B8A),
        'stairs' => const Color(0xFFF9C74F),
        'elevator' => const Color(0xFFBC9BFF),
        'anchor' => const Color(0xFF3DDC97),
        _ => const Color(0xFFCBA6F7),
      };
      canvas.drawCircle(p, 8, Paint()..color = color);
    }
    if (live) {
      canvas.drawCircle(end, 8, Paint()..color = Colors.white);
      canvas.drawCircle(end, 5.5, Paint()..color = const Color(0xFF2979FF));
    }
    final index = selectedPointIndex;
    if (index != null && index >= 0 && index < points.length) {
      final p = points[index];
      canvas.drawCircle(project(p.xMeters, p.yMeters), 13,
          Paint()..color = const Color(0xFFFFD166)
            ..style = PaintingStyle.stroke..strokeWidth = 3);
    }
  }

  @override
  bool shouldRepaint(covariant _MappingSessionPainter oldDelegate) {
    return oldDelegate.points != points || oldDelegate.markers != markers ||
        oldDelegate.starts != starts || oldDelegate.live != live ||
        oldDelegate.selectedPointIndex != selectedPointIndex;
  }
}
