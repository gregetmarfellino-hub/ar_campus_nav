import '../models/mapping_session.dart';

/// A landing changes the label at a measured sample. It never splits the walk
/// or alters its coordinates. A tag saved on the same sample follows its floor.
abstract final class FloorLanding {
  static int next(int floor, bool up) =>
      up ? (floor == -1 ? 1 : floor + 1) : (floor == 1 ? -1 : floor - 1);

  static String name(int floor) =>
      floor < 0 ? 'Basement ${floor.abs()}' : 'Floor $floor';

  static int trailStart(List<MappingMarker> markers) {
    var start = 0;
    for (final m in markers) {
      if (m.type == 'floor_level' && m.pointIndex > start) start = m.pointIndex;
    }
    return start;
  }

  static MappingMarker _onFloor(MappingMarker m, int floor) {
    if (m.floor == floor) return m;
    final old = name(m.floor);
    return MappingMarker.fromJson({
      ...m.toJson(),
      'floor': floor,
      if (m.id.startsWith('v16_end_') &&
          (m.label == 'Route End - $old' ||
              m.label == 'Last trusted point - $old'))
        'label': m.label.replaceFirst(old, name(floor)),
    });
  }

  static List<MappingMarker> mark({
    required List<MappingPoint> points,
    required List<MappingMarker> markers,
    required int index,
    required int floor,
  }) {
    if (index < 1 || index >= points.length || floor == 0) {
      throw StateError('Select a landing after the start of the walk.');
    }
    var end = points.length;
    for (final m in markers.where((m) => m.type == 'floor_level')) {
      if (m.pointIndex == index) {
        throw StateError('This point already has a floor label.');
      }
      if (m.pointIndex > index && m.pointIndex < end) end = m.pointIndex;
    }
    final p = points[index];
    final result = [
      for (final m in markers)
        if (m.pointIndex >= index && m.pointIndex < end)
          _onFloor(m, floor)
        else
          m,
      MappingMarker(
        id: 'landing_${index}_${p.timestampMs}',
        label: 'Reached ${name(floor)}',
        type: 'floor_level',
        floor: floor,
        xMeters: p.xMeters,
        yMeters: p.yMeters,
        upMeters: p.upMeters,
        pointIndex: index,
      ),
    ];
    // Older markers may have been added from the editor in arbitrary order.
    // Preserve their order within a sample, including multiple entrances.
    final order = {for (var i = 0; i < result.length; i++) result[i]: i};
    result.sort(
      (a, b) => a.pointIndex == b.pointIndex
          ? order[a]!.compareTo(order[b]!)
          : a.pointIndex.compareTo(b.pointIndex),
    );
    return result;
  }

  static List<MappingMarker> undoLast(
    List<MappingMarker> markers,
    int startFloor,
  ) {
    final start = trailStart(markers);
    if (start == 0) return List.of(markers);
    final earlier =
        markers
            .where((m) => m.type == 'floor_level' && m.pointIndex < start)
            .toList()
          ..sort((a, b) => a.pointIndex.compareTo(b.pointIndex));
    final floor = earlier.isEmpty ? startFloor : earlier.last.floor;
    return [
      for (final m in markers)
        if (m.type != 'floor_level' || m.pointIndex != start)
          if (m.pointIndex >= start) _onFloor(m, floor) else m,
    ];
  }
}
