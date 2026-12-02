import 'package:flutter_test/flutter_test.dart';
import 'package:ar_campus_nav/models/anchor_point.dart';
import 'package:ar_campus_nav/models/destination.dart';
import 'package:ar_campus_nav/models/nav_edge.dart';
import 'package:ar_campus_nav/models/nav_node.dart';
import 'package:ar_campus_nav/models/venue.dart';
import 'package:ar_campus_nav/services/ar_route_coordinates.dart';
import 'package:ar_campus_nav/services/route_engine.dart';
import 'package:ar_campus_nav/services/section_alignment_service.dart';
import 'package:ar_campus_nav/services/venue_codec.dart';

Venue section(String prefix, bool rotated, {double error = 0}) {
  // Incoming frame = rotate -90 degrees and translate. One extra point
  // extends the existing corridor without inventing a shared origin.
  final coordinates = <List<double>>[
    [0,0,1.4], [4,0,1.4], [4,3,1.4], [7,3,1.4],
  ];
  final nodes = [
    for (var i=0; i<coordinates.length; i++)
      NavNode(id: '$prefix$i', label: 'Sample $i', floor: 1,
        x: rotated ? coordinates[i][1]+10+(i==2?error:0) : coordinates[i][0],
        y: rotated ? -coordinates[i][0]+20 : coordinates[i][1],
        upMeters: coordinates[i][2]+(rotated?2:0), type: 'destination'),
  ];
  return Venue(id:'campus',name:'Campus',description:'',
    defaultStartNodeId:nodes.first.id,floors:const [1],nodes:nodes,
    edges:[for(var i=1;i<nodes.length;i++)
      NavEdge(from:nodes[i-1].id,to:nodes[i].id,distanceMeters:3,measured3D:true)],
    destinations:[
      for(var i=0;i<3;i++)
        Destination(id:'${prefix}d$i',name:'JOIN $i',nodeId:nodes[i].id,category:'place'),
      Destination(id:'${prefix}end',name:'${prefix} Room',nodeId:nodes.last.id,category:'place'),
    ],
    anchors: rotated ? [
      const AnchorPoint(id:'east',label:'East Entrance',nodeId:'b3',floor:1,
        checkpointRightMeters:13,checkpointForwardMeters:13,checkpointUpMeters:3.4,
        checkpointFacingDegrees:90,offlineVisualReferencePngBase64:'YWJj'),
    ] : const [],
  );
}

void main() {
  const service = SectionAlignmentService();
  test('gravity-aligned yaw, translation and elevation preserve recorded section and anchor', () {
    final a=section('a',false), b=section('b',true);
    final result=service.align(a,b);
    expect(result.sharedNames,hasLength(3));
    expect(result.maxErrorMeters,closeTo(0,1e-8));
    final end=result.venue.nodeById('b3');
    expect(end.x,closeTo(7,1e-8)); expect(end.y,closeTo(3,1e-8));
    expect(end.upMeters,closeTo(1.4,1e-8));
    final anchor=result.venue.anchors.single;
    expect(anchor.checkpointRightMeters,closeTo(7,1e-8));
    expect(anchor.checkpointForwardMeters,closeTo(3,1e-8));
    expect(anchor.checkpointUpMeters,closeTo(1.4,1e-8));
    expect(anchor.checkpointFacingDegrees,closeTo(0,1e-8));
    expect(anchor.offlineVisualReferencePngBase64,'YWJj');
    expect(b.nodeById('b3').x,13); // original is untouched
    expect(result.venue.destinations,hasLength(5));
    final restored=const VenueCodec().fromJson(const VenueCodec().toJson(result.venue));
    final route=const RouteEngine().shortestPath(venue:restored,
      startNodeId:'a0',destinationNodeId:'b3');
    expect(route.hasMeasured3DContinuity,isFalse);
    expect(route.legs.any((e)=>!e.measured3D),isTrue);
  });

  test('contradictory common landmarks are rejected', () {
    expect(()=>service.align(section('a',false),section('b',true,error:3)),
        throwsStateError);
    expect(()=>service.align(section('a',false),section('a',false)),
        throwsStateError);
  });

  test('recorded QR-relative height is transmitted separately from raw height', () {
    final route=ArRouteCoordinates.from3DCheckpointNodes(
      section('a',false).nodes,
      checkpointRightMeters:0,checkpointForwardMeters:0,
      checkpointFacingDegrees:0,checkpointUpMeters:0.9);
    expect(route.first['up'],1.4);
    expect(route.first['checkpoint_relative_up'] as double,closeTo(0.5,1e-8));
  });
}
