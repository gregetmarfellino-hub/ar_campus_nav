import 'dart:convert';
import 'dart:typed_data';

import 'package:ar_campus_nav/models/entrance_scene.dart';
import 'package:ar_campus_nav/models/mapping_session.dart';
import 'package:ar_campus_nav/models/venue.dart';
import 'package:ar_campus_nav/services/ar_pose_service.dart';
import 'package:ar_campus_nav/services/route_scenes.dart';
import 'package:ar_campus_nav/services/venue_3d_graph_service.dart';
import 'package:ar_campus_nav/services/venue_override_storage.dart';
import 'package:ar_campus_nav/services/venue_project_bundle.dart';
import 'package:flutter_test/flutter_test.dart';

const _photo = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=';

Uint8List _model() {
  final data = ByteData(8 + 76 * 40)
    ..setUint32(0, 0x41525331)
    ..setUint32(4, 40);
  for (var i = 0; i < 40; i++) {
    data.setFloat32(8 + 76 * i, i / 10);
  }
  return data.buffer.asUint8List();
}

VenueProjectBundle _bundle({bool scenes = true}) {
  const template = Venue(
    id: 'campus', name: 'Test', description: '', defaultStartNodeId: '',
    floors: [1], nodes: [], edges: [], destinations: [], anchors: [],
  );
  final walk = MappingSession(
    id: 'walk', venueId: 'campus', venueName: 'Test', floor: 1,
    createdAt: DateTime.utc(2026), startAnchorId: null, startAnchorLabel: null,
    originHeadingDegrees: 0, stepLengthMeters: 0, source: 'arcore_spatial_3d',
    points: [
      for (var i = 0; i <= 12; i++)
        MappingPoint(xMeters: 0, yMeters: i * .5, headingDegrees: 0,
            stepIndex: i, timestampMs: 500 * i),
    ],
    markers: [
      for (final i in [0, 6, 12])
        MappingMarker(
          id: 'entry$i', label: 'Door $i', type: 'anchor', floor: 1,
          xMeters: 0, yMeters: i * .5, pointIndex: i,
          checkpointRightMeters: i == 0 ? 1 : 2,
          checkpointForwardMeters: i * .5, checkpointUpMeters: i == 0 ? .3 : .8,
          anchorFacingDegrees: i == 0 ? 90 : 180,
          offlineSceneBase64: scenes ? base64Encode(_model()) : null,
          offlineVisualReferencePngBase64: _photo,
          offlineVisualReferenceWidthMeters: scenes ? null : .5,
          offlineVisualStartOffsetX: scenes ? null : 0,
          offlineVisualStartOffsetY: scenes ? null : 0,
          offlineVisualStartOffsetZ: scenes ? null : 0,
          offlineVisualStartForwardX: scenes ? null : 0,
          offlineVisualStartForwardY: scenes ? null : 0,
          offlineVisualStartForwardZ: scenes ? null : -1,
        ),
    ],
  );
  final venue = const Venue3DGraphService().build(template: template, session: walk);
  return VenueProjectBundle(
    document: VenueOverrideDocument(venue: venue, coordinateSpace: 'world_xyz_3d',
        appliedSessionIds: [walk.id], updatedAt: walk.createdAt),
    recordings: [walk],
  );
}

void main() {
  test('scene transfer uses measured landmarks without a planar image width', () {
    final map = <String, dynamic>{
      'right_m': 1, 'forward_m': 2, 'up_m': 0, 'facing_deg': 90,
      'offline_reference_png': base64Decode(_photo), 'offline_scene': _model(),
    };
    expect(VisualQrPlacement.fromMap(map).hasOfflineReference, isTrue);
    map['offline_scene'] = Uint8List(10);
    expect(VisualQrPlacement.fromMap(map).hasOfflineReference, isFalse);
  });

  test('simplification, graph, recordings and shared scenes preserve metric poses', () {
    final raw = _bundle().encode();
    expect(jsonDecode(raw)['schema'], VenueProjectBundle.sceneSchema);
    final shared = VenueProjectBundle.decode(raw);
    final venue = shared.document.venue;
    expect(venue.anchors, hasLength(3));
    expect(venue.anchors.every((a) => a.offlineCheckpointReady), isTrue);
    expect(venue.anchors.first.offlineVisualReferenceWidthMeters, isNull);
    expect(venue.anchors.first.offlineVisualReferencePngBase64, _photo);
    expect(shared.recordings.single.markers.last.offlineSceneBase64, base64Encode(_model()));
    final end = venue.nodes.indexWhere((n) => n.id == venue.anchors[1].nodeId);
    final scenes = RouteScenes.build(nodes: venue.nodes.take(end + 1).toList(),
        start: venue.anchors.first, anchors: venue.anchors);
    expect(scenes.length, 2, reason: 'Exclude off-route anchors.');
    expect(scenes.first['index'], 0);
    expect(scenes.last['index'], end);
    expect(scenes.last['right'], closeTo(-3, 1e-8));
    expect(scenes.last['forward'], closeTo(1, 1e-8));
    expect(scenes.last['up'], closeTo(.5, 1e-8));
    expect(scenes.last['facing'], 90);
    expect(scenes.last['scene'], orderedEquals(_model()));
    final reversed = RouteScenes.build(nodes: venue.nodes.reversed.toList(),
        start: venue.anchors.last, anchors: venue.anchors);
    expect(reversed.first['label'], 'Door 12');
    expect(reversed.last['label'], 'Door 0');
    expect(reversed.last['up'], closeTo(-.5, 1e-8));
    expect(reversed.last['facing'], -90);
  });

  test('V1 project with measured reference still opens without scene data', () {
    final raw = _bundle(scenes: false).encode();
    expect(jsonDecode(raw)['schema'], VenueProjectBundle.schema);
    final restored = VenueProjectBundle.decode(raw).document.venue;
    expect(restored.anchors.first.offlineCheckpointReady, isTrue);
    expect(RouteScenes.build(nodes: restored.nodes, start: restored.anchors.first,
        anchors: restored.anchors), isEmpty);
  });

  test('reject damaged scene data before replacing an offline map', () {
    final raw = _bundle().encode();
    final bytes = _model();
    ByteData.sublistView(bytes).setFloat32(8, double.nan);
    expect(EntranceSceneData.valid(bytes), isFalse);
    expect(() => VenueProjectBundle.decode(
        raw.replaceFirst(base64Encode(_model()), base64Encode(bytes))), throwsFormatException);
    expect(() => VenueProjectBundle.decode(
        raw.replaceFirst(_photo, 'AAAA')), throwsFormatException);
    expect(() => VenueProjectBundle.decode(
        raw.replaceFirst(VenueProjectBundle.sceneSchema, VenueProjectBundle.schema)), throwsFormatException);
  });
}
