import 'dart:async';
import 'dart:convert';

import 'package:ar_campus_nav/models/mapping_session.dart';
import 'package:ar_campus_nav/models/nav_edge.dart';
import 'package:ar_campus_nav/models/venue.dart';
import 'package:ar_campus_nav/screens/find_me_screen.dart';
import 'package:ar_campus_nav/screens/mapping_review_screen.dart';
import 'package:ar_campus_nav/services/find_me.dart';
import 'package:ar_campus_nav/services/ar_pose_service.dart';
import 'package:flutter/services.dart';
import 'package:ar_campus_nav/services/floor_landing.dart';
import 'package:ar_campus_nav/services/recording_editor_3d.dart';
import 'package:ar_campus_nav/services/route_engine.dart';
import 'package:ar_campus_nav/services/section_alignment_service.dart';
import 'package:ar_campus_nav/services/venue_3d_graph_service.dart';
import 'package:ar_campus_nav/services/venue_override_storage.dart';
import 'package:ar_campus_nav/services/venue_project_bundle.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

const template = Venue(
  id: 'campus',
  name: 'Campus',
  description: '',
  defaultStartNodeId: '',
  floors: [1],
  nodes: [],
  edges: [],
  destinations: [],
  anchors: [],
);
const photo =
    'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=';

MappingSession walk() {
  final data = ByteData(8 + 76 * 40)
    ..setUint32(0, 0x41525331)
    ..setUint32(4, 40);
  String model(int seed) {
    data.setFloat32(8, seed.toDouble());
    return base64Encode(data.buffer.asUint8List());
  }

  return MappingSession(
    id: 'walk',
    venueId: 'campus',
    venueName: 'Campus',
    floor: 1,
    createdAt: DateTime.utc(2026),
    startAnchorId: null,
    startAnchorLabel: null,
    originHeadingDegrees: 0,
    stepLengthMeters: 0,
    source: 'arcore_spatial_3d',
    points: [
      for (var i = 0; i <= 12; i++)
        MappingPoint(
          xMeters: i.toDouble(),
          yMeters: 0,
          upMeters: i < 5
              ? 0
              : i > 8
              ? 3
              : (i - 5).toDouble(),
          headingDegrees: 0,
          stepIndex: i,
          timestampMs: 500 * i,
        ),
    ],
    markers: [
      for (final i in [2, 8])
        MappingMarker(
          id: 'door$i',
          type: 'anchor',
          label: 'Door $i',
          floor: 1,
          pointIndex: i,
          xMeters: i.toDouble(),
          yMeters: 0,
          upMeters: i == 2 ? 0 : 3,
          checkpointRightMeters: i.toDouble(),
          checkpointForwardMeters: 1,
          checkpointUpMeters: i == 2 ? .2 : 3.2,
          anchorFacingDegrees: 180,
          offlineSceneBase64: model(i),
          offlineVisualReferencePngBase64: photo,
        ),
      const MappingMarker(
        id: 'v16_end_walk',
        type: 'destination',
        label: 'Route End - Floor 1',
        floor: 1,
        pointIndex: 12,
        xMeters: 12,
        yMeters: 0,
        upMeters: 3,
      ),
    ],
  );
}

Venue graph(MappingSession session) =>
    const Venue3DGraphService().build(template: template, session: session);

class CameraStub extends ArPoseService {
  final events = StreamController<ArPose>.broadcast();
  @override
  bool get platformSupported => true;
  @override
  Stream<ArPose> get poses => events.stream;
}

void main() {
  const editor = RecordingEditor3D();
  final original = walk();
  final fixed = editor.markLanding(original, 8, true);
  final venue = graph(fixed);

  test('repair a missed landing with a checkpoint at that point, preserving XYZ and photos', () {
    expect(original.markers.last.floor, 1);
    expect(fixed.markers.last.label, 'Route End - Floor 2');
    expect(
      fixed.points.map((p) => p.toJson()),
      original.points.map((p) => p.toJson()),
    );
    expect(venue.floors, [1, 2]);
    expect(venue.anchors.map((a) => a.floor), [1, 2]);
    expect(
      venue.anchors.last.offlineSceneBase64,
      original.markers[1].offlineSceneBase64,
    );
    expect(
      venue.edges.where((e) => e.transitionType == 'stairs'),
      hasLength(1),
    );
    expect(() => editor.markLanding(fixed, 8, true), throwsStateError);
    expect(() => editor.markLanding(fixed, 0, false), throwsStateError);
  });

  test(
    'trail restarts at each landing including revisits, undo restores labels',
    () {
      expect(FloorLanding.trailStart(fixed.markers), 8);
      final down = editor.markLanding(fixed, 10, false);
      expect(FloorLanding.trailStart(down.markers), 10);
      expect(down.markers.last.floor, 1);
      final undo = FloorLanding.undoLast(down.markers, 1);
      expect(FloorLanding.trailStart(undo), 8);
      expect(undo.last.floor, 2);
      expect(
        FloorLanding.undoLast(undo, 1).map((m) => m.floor),
        everyElement(1),
      );
      expect(FloorLanding.next(1, false), -1);
      expect(FloorLanding.next(-1, true), 1);
    },
  );

  test('two entrances need no joins, shared map routes in both directions from second', () {
    final bundle = VenueProjectBundle(
      document: VenueOverrideDocument(
        venue: venue,
        coordinateSpace: 'world_xyz_3d',
        appliedSessionIds: [fixed.id],
        updatedAt: fixed.createdAt,
      ),
      recordings: [fixed],
    );
    final search = FindMe(
      VenueProjectBundle.decode(bundle.encode()).document.venue,
    );
    expect(search.searchData().map((m) => m['id']), ['door2', 'door8']);
    Map<String, dynamic> fromSecond(String destination) => search.resolve(
      id: 'door8',
      destination: destination,
      right: 0,
      up: -.2,
      forward: 1,
    );
    final back = fromSecond(venue.nodes.first.id);
    final ahead = fromSecond(venue.nodes.last.id);
    expect((back['scenes'] as List).map((s) => s['label']), [
      'Door 8',
      'Door 2',
    ]);
    expect((ahead['scenes'] as List).length, 1);
    expect(back['points'][0]['floor'], 2);
    expect(back['points'].last['floor'], 1);
    expect(back['points'][1]['right'], greaterThan(0));
    expect(ahead['points'][1]['right'], lessThan(0));
    expect(back['points'][0]['checkpoint_relative_up'], closeTo(-.2, 1e-6));
    expect(fromSecond(venue.anchors.last.nodeId)['arrived'], true);
    expect(
      search.resolve(
        id: 'door8',
        destination: venue.nodes.last.id,
        right: 0,
        up: -3.2,
        forward: 1,
      ),
      contains('message'),
    );
    expect(
      search.resolve(
        id: 'door8',
        destination: venue.nodes.last.id,
        right: 8,
        up: -.2,
        forward: 1,
      ),
      contains('message'),
    );
    expect(
      () => search.resolve(
        id: 'unknown',
        destination: venue.nodes.last.id,
        right: 0,
        up: 0,
        forward: 0,
      ),
      throwsStateError,
    );
  });

  test('a shorter preview bridge cannot displace valid measured edges', () {
    final source = venue.nodes.first.id, target = venue.nodes.last.id;
    final edge = NavEdge(
      from: source,
      to: target,
      distanceMeters: .1,
      transitionType: 'stairs',
      measured3D: false,
    );
    final start = venue.anchors.first.nodeId;
    final shortcut = NavEdge(from: source, to: start, distanceMeters: .1);
    Venue withEdges(List<NavEdge> edges) => Venue(
      id: venue.id,
      name: venue.name,
      description: '',
      defaultStartNodeId: source,
      floors: venue.floors,
      nodes: venue.nodes,
      edges: edges,
      destinations: venue.destinations,
      anchors: venue.anchors,
    );
    final route = const RouteEngine().shortestPath(
      venue: withEdges([shortcut, edge, ...venue.edges]),
      startNodeId: source,
      destinationNodeId: target,
      measuredOnly: true,
    );
    expect(route.hasMeasured3DContinuity, true);
    expect(route.legs.first.distanceMeters, greaterThan(.1));
    expect(
      () => FindMe(withEdges([shortcut])).resolve(
        id: 'door2',
        destination: source,
        right: 0,
        up: -.2,
        forward: 1,
      ),
      throwsStateError,
    );
  });

  test('JOIN checks count matching destination names once', () {
    expect(
      SectionAlignmentService.sharedJoinNames(
        ['JOIN A', 'JOIN B', 'Door 1'],
        ['join a ', 'JOIN A', 'Door 1'],
      ),
      {'join a'},
    );
    expect(
      SectionAlignmentService.sharedJoinNames(
        ['JOIN A', 'JOIN B', 'JOIN C'],
        ['join a ', 'join b', 'join c'],
      ),
      hasLength(3),
    );
  });

  testWidgets('Test this walk bypasses the older active map without a write', (
    tester,
  ) async {
    const native = MethodChannel('ar_campus_nav/native');
    final messenger = tester.binding.defaultBinaryMessenger;
    final calls = <String>[];
    final saved = VenueOverrideDocument(
      venue: venue,
      coordinateSpace: 'world_xyz_3d',
      appliedSessionIds: const ['different_walk'],
      updatedAt: fixed.createdAt,
    );
    messenger.setMockMethodCallHandler(native, (call) async {
      calls.add(call.method);
      return jsonEncode(saved.toJson());
    });
    addTearDown(() => messenger.setMockMethodCallHandler(native, null));
    await tester.pumpWidget(
      MaterialApp(
        home: MappingReviewScreen(session: original, currentVenue: venue),
      ),
    );
    await tester.pumpAndSettle();
    expect(find.text('Use this walk as active map'), findsOneWidget);
    expect(
      find.textContaining('Height changed during this walk'),
      findsOneWidget,
    );
    await tester.tap(find.text('Test this walk'));
    await tester.pumpAndSettle();
    expect(find.text('Saved views (2)'), findsOneWidget);
    expect(find.text('Route End - Floor 1'), findsOneWidget);
    expect(find.text('Route End - Floor 2'), findsNothing);
    expect(find.text('START FROM'), findsNothing);
    expect(calls, ['loadMapping']);
  });

  testWidgets(
    'camera asks for route after recognition and returns a report on exit',
    (tester) async {
      const native = MethodChannel('ar_campus_nav/native');
      const codec = StandardMethodCodec();
      final camera = CameraStub();
      final messenger = tester.binding.defaultBinaryMessenger;
      Map? request;
      messenger.setMockMethodCallHandler(native, (call) async {
        if (call.method == 'ensureCameraPermission') return true;
        if (call.method == 'startArNavigation') {
          request = call.arguments as Map;
          return 'STARTED';
        }
        return null;
      });
      addTearDown(() async {
        messenger.setMockMethodCallHandler(native, null);
        await camera.events.close();
      });
      await tester.pumpWidget(
        MaterialApp(
          home: FindMeScreen(venue: venue, ar: camera),
        ),
      );
      await tester.pumpAndSettle();
      await tester.tap(find.text('Recorded start'));
      await tester.pump();
      expect(request!['points'], isEmpty);
      expect(request!['find_scenes'], hasLength(2));
      expect(request!['height_aware'], true);
      expect(request!['require_verified_offline'], true);
      final response = await messenger.handlePlatformMessage(
        'ar_campus_nav/find_me',
        codec.encodeMethodCall(
          const MethodCall('route', {
            'id': 'door8',
            'right': 0.0,
            'up': -.2,
            'forward': 1.0,
          }),
        ),
        null,
      );
      final result = codec.decodeEnvelope(response!) as Map;
      expect(result['id'], 'door8');
      expect(result['points'].first['floor'], 2);
      expect(result['points'].last['floor'], 1);
      camera.events.add(
        ArPose.fromEvent({'tracking': 'NAV_CLOSED', 'message': 'test report'}),
      );
      await tester.pumpAndSettle();
      expect(find.text('Copy last test report'), findsOneWidget);
      expect(find.byType(LinearProgressIndicator), findsNothing);
    },
  );
}
