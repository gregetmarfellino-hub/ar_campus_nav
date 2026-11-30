import 'package:flutter_test/flutter_test.dart';
import 'package:ar_campus_nav/models/mapping_session.dart';
import 'package:ar_campus_nav/services/recording_editor_3d.dart';

MappingSession fixture() => MappingSession(
  id: 'original', venueId: 'campus', venueName: 'Campus', floor: 1,
  createdAt: DateTime.utc(2026), startAnchorId: null, startAnchorLabel: null,
  originHeadingDegrees: 0, stepLengthMeters: 0, source: 'arcore_spatial_3d',
  points: [
    for (var i = 0; i < 5; i++)
      MappingPoint(xMeters: i.toDouble() * 2, yMeters: 0,
          upMeters: i >= 2 ? 3 : 0,
          headingDegrees: 0, stepIndex: i, timestampMs: i * 100),
  ],
  markers: const [
    MappingMarker(id: 'qr', label: 'Entrance', type: 'anchor', floor: 1,
      xMeters: 0, yMeters: 0, pointIndex: 0,
      offlineVisualReferencePngBase64: 'YWJj', checkpointRightMeters: 0.5,
      checkpointForwardMeters: 0.2, checkpointUpMeters: 1.3,
      anchorFacingDegrees: 90),
    MappingMarker(id: 'level', label: 'Reached Floor 2', type: 'floor_level',
      floor: 2, xMeters: 4, yMeters: 0, upMeters: 3, pointIndex: 2),
    MappingMarker(id: 'room', label: 'Room', type: 'destination',
      floor: 2, xMeters: 6, yMeters: 0, upMeters: 3, pointIndex: 3),
    MappingMarker(id: 'end', label: 'End', type: 'destination',
      floor: 2, xMeters: 8, yMeters: 0, upMeters: 3, pointIndex: 4),
  ],
);

void main() {
  const editor = RecordingEditor3D();

  test('rename retains metric pose, QR reference and original source', () {
    final original = fixture();
    final changed = editor.rename(original, 'qr', 'West Entrance');
    expect(changed.markers.first.label, 'West Entrance');
    expect(changed.markers.first.offlineVisualReferencePngBase64, 'YWJj');
    expect(changed.markers.first.anchorFacingDegrees, 90);
    expect(changed.markers.first.checkpointUpMeters, 1.3);
    expect(changed.points.map((p) => p.toJson()), original.points.map((p) => p.toJson()));
    expect(original.markers.first.label, 'Entrance');
  });

  test('add missed destination on correct measured floor', () {
    final original = fixture();
    final changed = editor.addDestination(original, 2, 'Landing', 'new');
    expect(changed.markers.last.floor, 2);
    expect(changed.markers.last.upMeters, 3);
    expect(changed.markers.last.pointIndex, 2);
    expect(changed.points.length, original.points.length);
    expect(() => editor.addDestination(original, 3, 'Duplicate', 'new'),
      throwsStateError);
  });

  test('removing tag never removes route geometry; structural floor protected', () {
    final original = fixture();
    final changed = editor.deleteMarker(original, 'room');
    expect(changed.points.length, 5);
    expect(changed.markers.any((m) => m.id == 'room'), isFalse);
    expect(() => editor.deleteMarker(original, 'level'), throwsStateError);
  });

  test('explicit trim removes only suffix and markers after cut', () {
    final original = fixture();
    final changed = editor.trimAfter(original, 3);
    expect(changed.points.length, 4);
    expect(changed.markers.map((m) => m.id), ['qr', 'level', 'room']);
    expect(changed.points.last.upMeters, 3);
    expect(original.points.length, 5);
    final copy = editor.saveAsCopy(changed, 'edited_123', DateTime.utc(2026, 12));
    expect(copy.id, 'edited_123');
    expect(copy.venueId, original.venueId);
    expect(copy.markers.first.offlineVisualReferencePngBase64, 'YWJj');
    expect(copy.source, original.source);
    expect(() => editor.saveAsCopy(original, original.id, DateTime.utc(2026)),
        throwsStateError);
  });
}
