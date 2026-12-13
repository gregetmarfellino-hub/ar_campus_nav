import 'dart:async';
import 'dart:convert';

import 'package:ar_campus_nav/models/anchor_point.dart';
import 'package:ar_campus_nav/models/destination.dart';
import 'package:ar_campus_nav/models/nav_edge.dart';
import 'package:ar_campus_nav/models/nav_node.dart';
import 'package:ar_campus_nav/models/venue.dart';
import 'package:ar_campus_nav/screens/ar_navigation_screen.dart';
import 'package:ar_campus_nav/screens/route_screen.dart';
import 'package:ar_campus_nav/services/ar_pose_service.dart';
import 'package:ar_campus_nav/services/find_me.dart';
import 'package:ar_campus_nav/services/route_scenes.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

const _png1 =
    'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=';
const _png2 =
    'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAACklEQVR4nGMAAQAABQABDQottAAAAABJRU5ErkJggg==';
const _target = Destination(
  id: 'room',
  name: 'Upstairs',
  nodeId: 'c',
  category: 'room',
);

AnchorPoint _door(int i, String node, double x) {
  final model = ByteData(8 + 76 * 40)
    ..setUint32(0, 0x41525331)
    ..setUint32(4, 40)
    ..setFloat32(8, i.toDouble());
  return AnchorPoint(
    id: 'e$i',
    label: 'Entrance $i',
    nodeId: node,
    floor: 1,
    offlineSceneBase64: base64Encode(model.buffer.asUint8List()),
    offlineVisualReferencePngBase64: i == 1 ? _png1 : _png2,
    checkpointRightMeters: x,
    checkpointForwardMeters: 1,
    checkpointUpMeters: 0,
    checkpointFacingDegrees: 180,
  );
}

final _venue = Venue(
  id: 'test',
  name: 'Two starts',
  description: '',
  defaultStartNodeId: 'a',
  floors: const [1, 2],
  nodes: const [
    NavNode(id: 'a', label: 'Shoes', floor: 1, x: 0, y: 0, type: 'anchor'),
    NavNode(id: 'b', label: 'Table', floor: 1, x: 12, y: 0, type: 'anchor'),
    NavNode(
      id: 'c',
      label: 'Upstairs',
      floor: 2,
      x: 16,
      y: 0,
      upMeters: 3,
      type: 'destination',
    ),
  ],
  edges: const [
    NavEdge(from: 'a', to: 'b', distanceMeters: 12, measured3D: true),
    NavEdge(
      from: 'b',
      to: 'c',
      distanceMeters: 5,
      measured3D: true,
      transitionType: 'stairs',
    ),
  ],
  destinations: const [_target],
  anchors: [_door(1, 'a', 0), _door(2, 'b', 12)],
);

class _Camera extends ArPoseService {
  final events = StreamController<ArPose>.broadcast();
  @override
  bool get platformSupported => true;
  @override
  Stream<ArPose> get poses => events.stream;
}

void main() {
  final search = FindMe(_venue);
  final preview = search.routeFrom(_venue.anchors.first, 'c');
  test('each entrance needs its own valid guide photo before save', () {
    final payload = <String, dynamic>{
      'right_m': 0,
      'forward_m': 1,
      'up_m': 0,
      'facing_deg': 180,
      'offline_scene': base64Decode(_venue.anchors.last.offlineSceneBase64!),
    };
    for (final bytes in [
      null,
      Uint8List(0),
      Uint8List(48),
      base64Decode(_png2),
    ]) {
      payload['offline_reference_png'] = bytes;
      expect(
        VisualQrPlacement.fromMap(payload).hasOfflineReference,
        bytes != null && bytes.length > 48,
      );
    }
  });
  test('a missing secondary guide cannot hide a usable first entrance', () {
    const incomplete = AnchorPoint(
      id: 'bad',
      label: 'Missing photo',
      nodeId: 'b',
      floor: 1,
      offlineSceneBase64: 'incomplete',
      checkpointRightMeters: 12,
      checkpointForwardMeters: 1,
      checkpointUpMeters: 0,
      checkpointFacingDegrees: 180,
    );
    final usable = _venue.anchors.first;
    final choices = RouteScenes.build(
      nodes: preview.nodes,
      start: usable,
      anchors: [usable, incomplete],
    );
    expect(choices.single['label'], usable.label);
    expect(
      () => RouteScenes.build(
        nodes: preview.nodes.skip(1).toList(),
        start: incomplete,
        anchors: [usable, incomplete],
      ),
      throwsFormatException,
    );
  });

  test('two entrances at one node keep separate photos and models', () {
    final other = _door(2, 'a', 0);
    final scenes = RouteScenes.build(
      nodes: preview.nodes,
      start: other,
      anchors: [_venue.anchors.first, other],
    );
    expect(scenes.map((s) => s['index']), [0, 0]);
    expect(scenes.map((s) => s['label']), ['Entrance 2', 'Entrance 1']);
    expect(scenes.first['preview'], orderedEquals(base64Decode(_png2)));
    expect(scenes.last['preview'], orderedEquals(base64Decode(_png1)));
    expect(
      scenes.first['scene'],
      orderedEquals(base64Decode(other.offlineSceneBase64!)),
    );
  });
  testWidgets(
    'ordinary preview offers both photos and can start at the table',
    (tester) async {
      await tester.pumpWidget(
        MaterialApp(
          home: RouteScreen(
            venue: _venue,
            destination: _target,
            initialRoute: preview,
            initialAnchor: _venue.anchors.first,
            requireOfflineCheckpoint: true,
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text('Entrance photos (2)'), findsOneWidget);
      expect(find.byType(Image), findsAtLeastNWidgets(2));
      expect(find.text('Entrance 1 → Upstairs'), findsOneWidget);
      await tester.tap(find.byKey(const ValueKey('entrance-e2')));
      await tester.pumpAndSettle();
      expect(find.text('Entrance 2 → Upstairs'), findsOneWidget);
      expect(find.text('FIND ENTRANCE & START AR'), findsOneWidget);
      expect(tester.takeException(), isNull);
    },
  );
  for (final locked in [false, true]) {
    testWidgets(
      'regular AR from entrance 1 matches 2 first, installed=$locked',
      (tester) async {
        const native = MethodChannel('ar_campus_nav/native');
        final messenger = tester.binding.defaultBinaryMessenger;
        const codec = StandardMethodCodec();
        final camera = _Camera();
        Map? request;
        ArNavigationResult? result;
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
            home: Builder(
              builder: (context) => TextButton(
                onPressed: () async {
                  result = await Navigator.of(context).push<ArNavigationResult>(
                    MaterialPageRoute(
                      builder: (_) => ArNavigationScreen(
                        venue: _venue,
                        destination: _target,
                        initialRoute: preview,
                        initialAnchor: _venue.anchors.first,
                        ar: camera,
                      ),
                    ),
                  );
                },
                child: const Text('Guide'),
              ),
            ),
          ),
        );
        await tester.tap(find.text('Guide'));
        await tester.pumpAndSettle();
        expect(request!['points'], isEmpty);
        expect(request!['anchor_localized'], false);
        expect(request!['require_verified_offline'], true);
        expect(request!['height_aware'], true);
        final scenes = request!['find_scenes'] as List;
        expect(scenes.map((e) => e['id']), ['e1', 'e2']);
        expect(scenes.first['guide'], true);
        expect(scenes.last['guide'], isNull);
        Future<dynamic> message(
          String method,
          String id, {
          double forward = 1,
        }) async {
          final r = await messenger.handlePlatformMessage(
            'ar_campus_nav/find_me',
            codec.encodeMethodCall(
              MethodCall(method, {
                'id': id,
                'right': 0.0,
                'forward': forward,
                'up': 0.0,
              }),
            ),
            null,
          );
          return codec.decodeEnvelope(r!);
        }

        expect(
          await message('photo', 'e1'),
          orderedEquals(base64Decode(_png1)),
        );
        expect(
          await message('photo', 'e2'),
          orderedEquals(base64Decode(_png2)),
        );
        expect(await message('route', 'e2', forward: 8), contains('message'));
        final route = await message('route', 'e2') as Map;
        expect(route['id'], 'e2');
        expect(route['points'].map((p) => p['label']), ['Table', 'Upstairs']);
        expect(route['points'].last['up'], 3);
        expect(
          route['scenes'].first['preview'],
          orderedEquals(base64Decode(_png2)),
        );
        camera.events.add(
          ArPose.fromEvent({
            'tracking': 'NAV_CLOSED',
            'message': 'diagnostics',
            if (locked) 'start_id': 'e2',
          }),
        );
        await tester.pumpAndSettle();
        expect(result!.report, 'diagnostics');
        expect(result!.anchor!.id, locked ? 'e2' : 'e1');
        expect(result!.route.totalDistanceMeters, locked ? 5 : 17);
      },
    );
  }
}
