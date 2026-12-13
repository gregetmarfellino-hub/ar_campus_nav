import '../models/mapping_session.dart';
import 'floor_landing.dart';

/// Edits only semantic annotations and explicit suffixes of a measured route.
/// Never moves a sample, fabricates a connection, or discards the source file.
class RecordingEditor3D {
  const RecordingEditor3D();

  void _check(MappingSession session) {
    if (!session.isContinuous3D || session.isDraft3D ||
        session.effectiveSegmentStarts.length != 1 ||
        session.points.length < 2) {
      throw StateError('Only finished continuous 3D recordings can be edited.');
    }
  }

  String _name(String value) {
    final name = value.trim();
    if (name.length < 2 || name.length > 80) {
      throw const FormatException('Name must be 2–80 characters.');
    }
    return name;
  }

  bool canEditMarker(MappingMarker marker) =>
      const {'destination', 'waypoint', 'anchor'}.contains(marker.type);

  int floorAt(MappingSession session, int index) {
    var floor = session.floor;
    var latest = -1;
    for (final marker in session.markers) {
      if (marker.type == 'floor_level' &&
          marker.pointIndex <= index && marker.pointIndex >= latest) {
        floor = marker.floor;
        latest = marker.pointIndex;
      }
    }
    return floor;
  }

  MappingSession _replace(MappingSession session, {
    List<MappingPoint>? points,
    List<MappingMarker>? markers,
  }) => MappingSession.fromJson({
    ...session.toJson(),
    if (points != null) 'points': points.map((p) => p.toJson()).toList(),
    if (markers != null) 'markers': markers.map((m) => m.toJson()).toList(),
  });

  MappingSession rename(MappingSession session, String markerId, String name) {
    _check(session);
    final marker = session.markers.singleWhere((m) => m.id == markerId);
    if (!canEditMarker(marker)) throw StateError('Structural marker is protected.');
    final label = _name(name);
    return _replace(session, markers: [
      for (final m in session.markers)
        if (m.id == markerId)
          MappingMarker.fromJson({...m.toJson(), 'label': label})
        else m,
    ]);
  }

  MappingSession deleteMarker(MappingSession session, String markerId) {
    _check(session);
    final marker = session.markers.singleWhere((m) => m.id == markerId);
    if (!canEditMarker(marker)) throw StateError('Structural marker is protected.');
    return _replace(session, markers: [
      for (final m in session.markers)
        if (m.id != markerId) m,
    ]);
  }

  MappingSession addDestination(MappingSession session, int index, String name,
      String id) {
    _check(session);
    final p = session.points[index];
    if (session.markers.any((m) => m.id == id ||
        (m.type == 'destination' && m.pointIndex == index))) {
      throw StateError('A destination already exists at this point.');
    }
    return _replace(session, markers: [
      ...session.markers,
      MappingMarker(id: id, label: _name(name), type: 'destination',
          floor: floorAt(session, index), xMeters: p.xMeters,
          yMeters: p.yMeters, upMeters: p.upMeters, pointIndex: index),
    ]);
  }

  MappingSession markLanding(MappingSession session, int index, bool upstairs) {
    _check(session);
    final floor = FloorLanding.next(floorAt(session, index), upstairs);
    return _replace(session, markers: FloorLanding.mark(
        points: session.points, markers: session.markers, index: index, floor: floor));
  }

  MappingSession trimAfter(MappingSession session, int index) {
    _check(session);
    if (index < 1 || index >= session.points.length) {
      throw RangeError.index(index, session.points);
    }
    final result = _replace(session,
      points: session.points.take(index + 1).toList(),
      markers: session.markers.where((m) => m.pointIndex <= index).toList(),
    );
    if (result.totalDistanceMeters < 2) {
      throw StateError('Keep at least two metres of measured route.');
    }
    return result;
  }

  MappingSession saveAsCopy(MappingSession session, String newId, DateTime date) {
    _check(session);
    if (newId == session.id || !RegExp(r'^[A-Za-z0-9_.-]{1,64}$').hasMatch(newId)) {
      throw StateError('A new valid recording ID is required.');
    }
    return MappingSession.fromJson({
      ...session.toJson(),
      'id': newId,
      'created_at': date.toIso8601String(),
    });
  }
}
