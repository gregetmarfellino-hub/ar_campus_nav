import 'dart:math' as math;

class MappingPoint {
  const MappingPoint({
    required this.xMeters,
    required this.yMeters,
    required this.headingDegrees,
    required this.stepIndex,
    required this.timestampMs,
    this.upMeters = 0,
    this.qx = 0,
    this.qy = 0,
    this.qz = 0,
    this.qw = 1,
  });

  /// Local right/left axis in meters.
  final double xMeters;

  /// Local forward/back axis in meters.
  final double yMeters;

  /// Vertical offset from the mapping origin in meters.
  final double upMeters;

  /// Compass heading snapshot. For ARCore sessions this is metadata only;
  /// geometry comes from ARCore, not from compass integration.
  final double headingDegrees;

  /// Legacy name retained for JSON/backward compatibility.
  /// For spatial sessions this is simply the sample index.
  final int stepIndex;

  final int timestampMs;

  /// ARCore relative orientation quaternion.
  final double qx;
  final double qy;
  final double qz;
  final double qw;

  Map<String, dynamic> toJson() => {
        'x_m': xMeters,
        'y_m': yMeters,
        'up_m': upMeters,
        'heading_deg': headingDegrees,
        'step_index': stepIndex,
        'timestamp_ms': timestampMs,
        'qx': qx,
        'qy': qy,
        'qz': qz,
        'qw': qw,
      };

  factory MappingPoint.fromJson(Map<String, dynamic> json) {
    double number(String key, [double fallback = 0]) {
      final value = json[key];
      return value is num ? value.toDouble() : fallback;
    }

    return MappingPoint(
      xMeters: number('x_m'),
      yMeters: number('y_m'),
      upMeters: number('up_m'),
      headingDegrees: number('heading_deg'),
      stepIndex: (json['step_index'] as num?)?.toInt() ?? 0,
      timestampMs: (json['timestamp_ms'] as num?)?.toInt() ?? 0,
      qx: number('qx'),
      qy: number('qy'),
      qz: number('qz'),
      qw: number('qw', 1),
    );
  }
}

class MappingMarker {
  const MappingMarker({
    required this.id,
    required this.label,
    required this.type,
    required this.floor,
    required this.xMeters,
    required this.yMeters,
    required this.pointIndex,
    this.upMeters = 0,
    this.referenceAnchorId,
    this.anchorFacingDegrees,
    this.checkpointRightMeters,
    this.checkpointForwardMeters,
    this.checkpointUpMeters,
    this.offlineSceneBase64,
    this.offlineVisualReferencePngBase64,
    this.offlineVisualReferenceWidthMeters,
    this.offlineVisualStartOffsetX,
    this.offlineVisualStartOffsetY,
    this.offlineVisualStartOffsetZ,
    this.offlineVisualStartForwardX,
    this.offlineVisualStartForwardY,
    this.offlineVisualStartForwardZ,
    this.offlineExtraReferenceJson,
  });

  final String id;
  final String label;
  final String type;
  final int floor;
  final double xMeters;
  final double yMeters;
  final double upMeters;
  final int pointIndex;

  /// Existing venue anchor represented by this marker, when the mapper
  /// scanned a known location QR instead of creating a new anchor.
  final String? referenceAnchorId;

  /// Mapping-local heading of the QR poster's outward-facing normal.
  /// Captured only when the mapper explicitly records QR installation facing.
  final double? anchorFacingDegrees;
  /// Actual camera-measured virtual checkpoint pose in the uninterrupted
  /// mapping frame. The semantic graph node can be nearby, not coincident.
  final double? checkpointRightMeters;
  final double? checkpointForwardMeters;
  final double? checkpointUpMeters;
  /// 3D landmarks in the checkpoint's local frame, when recorded with V24.
  final String? offlineSceneBase64;
  final String? offlineVisualReferencePngBase64;
  final double? offlineVisualReferenceWidthMeters;
  final double? offlineVisualStartOffsetX;
  final double? offlineVisualStartOffsetY;
  final double? offlineVisualStartOffsetZ;
  final double? offlineVisualStartForwardX;
  final double? offlineVisualStartForwardY;
  final double? offlineVisualStartForwardZ;
  final String? offlineExtraReferenceJson;

  Map<String, dynamic> toJson() => {
        'id': id,
        'label': label,
        'type': type,
        'floor': floor,
        'x_m': xMeters,
        'y_m': yMeters,
        'up_m': upMeters,
        'point_index': pointIndex,
        if (referenceAnchorId != null)
          'reference_anchor_id': referenceAnchorId,
        if (anchorFacingDegrees != null)
          'anchor_facing_degrees': anchorFacingDegrees,
        if (checkpointRightMeters != null)
          'checkpoint_right_m': checkpointRightMeters,
        if (checkpointForwardMeters != null)
          'checkpoint_forward_m': checkpointForwardMeters,
        if (checkpointUpMeters != null)
          'checkpoint_up_m': checkpointUpMeters,
        if (offlineSceneBase64 != null) 'offline_scene_b64': offlineSceneBase64,
        if (offlineVisualReferencePngBase64 != null)
          'offline_visual_reference_png_b64': offlineVisualReferencePngBase64,
        if (offlineVisualReferenceWidthMeters != null)
          'offline_visual_reference_width_m': offlineVisualReferenceWidthMeters,
        if (offlineVisualStartOffsetX != null)
          'offline_visual_start_offset_x': offlineVisualStartOffsetX,
        if (offlineVisualStartOffsetY != null)
          'offline_visual_start_offset_y': offlineVisualStartOffsetY,
        if (offlineVisualStartOffsetZ != null)
          'offline_visual_start_offset_z': offlineVisualStartOffsetZ,
        if (offlineVisualStartForwardX != null)
          'offline_visual_start_forward_x': offlineVisualStartForwardX,
        if (offlineVisualStartForwardY != null)
          'offline_visual_start_forward_y': offlineVisualStartForwardY,
        if (offlineVisualStartForwardZ != null)
          'offline_visual_start_forward_z': offlineVisualStartForwardZ,
        if (offlineExtraReferenceJson != null)
          'offline_extra_reference_json': offlineExtraReferenceJson,
      };

  factory MappingMarker.fromJson(Map<String, dynamic> json) {
    return MappingMarker(
      id: json['id'] as String,
      label: json['label'] as String,
      type: json['type'] as String,
      floor: (json['floor'] as num).toInt(),
      xMeters: (json['x_m'] as num).toDouble(),
      yMeters: (json['y_m'] as num).toDouble(),
      upMeters: (json['up_m'] as num?)?.toDouble() ?? 0,
      pointIndex: (json['point_index'] as num).toInt(),
      referenceAnchorId: json['reference_anchor_id'] as String?,
      anchorFacingDegrees:
          (json['anchor_facing_degrees'] as num?)?.toDouble(),
      checkpointRightMeters: (json['checkpoint_right_m'] as num?)?.toDouble(),
      checkpointForwardMeters: (json['checkpoint_forward_m'] as num?)?.toDouble(),
      checkpointUpMeters: (json['checkpoint_up_m'] as num?)?.toDouble(),
      offlineSceneBase64: json['offline_scene_b64'] as String?,
      offlineVisualReferencePngBase64:
          json['offline_visual_reference_png_b64'] as String?,
      offlineVisualReferenceWidthMeters:
          (json['offline_visual_reference_width_m'] as num?)?.toDouble(),
      offlineVisualStartOffsetX:
          (json['offline_visual_start_offset_x'] as num?)?.toDouble(),
      offlineVisualStartOffsetY:
          (json['offline_visual_start_offset_y'] as num?)?.toDouble(),
      offlineVisualStartOffsetZ:
          (json['offline_visual_start_offset_z'] as num?)?.toDouble(),
      offlineVisualStartForwardX:
          (json['offline_visual_start_forward_x'] as num?)?.toDouble(),
      offlineVisualStartForwardY:
          (json['offline_visual_start_forward_y'] as num?)?.toDouble(),
      offlineVisualStartForwardZ:
          (json['offline_visual_start_forward_z'] as num?)?.toDouble(),
      offlineExtraReferenceJson:
          json['offline_extra_reference_json'] as String?,
    );
  }
}

class MappingSession {
  const MappingSession({
    required this.id,
    required this.venueId,
    required this.venueName,
    required this.floor,
    required this.createdAt,
    required this.startAnchorId,
    required this.startAnchorLabel,
    this.offlineVisualReferencePngBase64,
    this.offlineVisualReferenceWidthMeters,
    this.offlineVisualStartOffsetX,
    this.offlineVisualStartOffsetY,
    this.offlineVisualStartOffsetZ,
    this.offlineVisualStartForwardX,
    this.offlineVisualStartForwardY,
    this.offlineVisualStartForwardZ,
    this.offlineExtraReferenceJson,
    required this.originHeadingDegrees,
    required this.stepLengthMeters,
    required this.points,
    required this.markers,
    this.segmentStarts = const [0],
    this.source = 'step_compass',
    this.rawPointCount = 0,
    this.trackingInterruptions = 0,
    this.rejectedPoseJumps = 0,
  });

  final String id;
  final String venueId;
  final String venueName;
  final int floor;
  final DateTime createdAt;
  final String? startAnchorId;
  final String? startAnchorLabel;

  final String? offlineVisualReferencePngBase64;
  final double? offlineVisualReferenceWidthMeters;
  final double? offlineVisualStartOffsetX;
  final double? offlineVisualStartOffsetY;
  final double? offlineVisualStartOffsetZ;
  final double? offlineVisualStartForwardX;
  final double? offlineVisualStartForwardY;
  final double? offlineVisualStartForwardZ;
  final String? offlineExtraReferenceJson;

  /// One rotation metadata value for placing separate sessions into a shared
  /// 2D venue frame. ARCore still owns the actual path geometry.
  final double originHeadingDegrees;

  /// Retained for legacy step recordings. Spatial sessions store 0.
  final double stepLengthMeters;

  /// step_compass | arcore_spatial
  final String source;

  final List<MappingPoint> points;
  final List<MappingMarker> markers;

  /// Index of the FIRST point of each recorded, disconnected trajectory.
  /// [0] means one continuous line. Starting at i>0 explicitly means there
  /// is NO route edge from point i-1 to point i.
  /// Legacy v2 recordings default to a single continuous segment.
  final List<int> segmentStarts;

  List<int> get effectiveSegmentStarts {
    if (points.isEmpty) return const [];
    return (<int>{
      0,
      for (final index in segmentStarts)
        if (index >= 0 && index < points.length) index,
    }.toList()..sort());
  }

  int get segmentCount => effectiveSegmentStarts.length;

  /// Number of raw accepted ARCore geometry samples before save-time
  /// simplification. Legacy sessions and old JSON default to points.length.
  final int rawPointCount;

  /// Number of times ARCore tracking paused while a recording was live.
  final int trackingInterruptions;

  /// Impossible pose jumps rejected by the mapper before they could corrupt
  /// route geometry.
  final int rejectedPoseJumps;

  // A V10 3D route is recorded in ONE uninterrupted ARCore session.
  // It is NOT a single-floor venue override and cannot be flattened into one.
  bool get isDraft3D => source == 'arcore_spatial_3d_draft';

  bool get isContinuous3D =>
      source == 'arcore_spatial_3d' || isDraft3D;

  bool get isSpatial => source == 'arcore_spatial' || isContinuous3D;

  int get effectiveRawPointCount =>
      rawPointCount > 0 ? rawPointCount : points.length;

  String get qualityLabel {
    if (isDraft3D) return 'DRAFT';
    if (!isSpatial) return 'LEGACY';
    if (trackingInterruptions >= 3 || rejectedPoseJumps >= 3) return 'REVIEW';
    if (trackingInterruptions > 0 || rejectedPoseJumps > 0) return 'CAUTION';
    return 'GOOD';
  }

  double get totalDistanceMeters {
    if (points.length < 2) return 0;

    var total = 0.0;
    final breaks = effectiveSegmentStarts.toSet();
    for (var i = 1; i < points.length; i++) {
      if (breaks.contains(i)) continue;
      final a = points[i - 1];
      final b = points[i];
      final dx = b.xMeters - a.xMeters;
      final dy = b.yMeters - a.yMeters;
      final dz = b.upMeters - a.upMeters;
      total += math.sqrt(dx * dx + dy * dy + dz * dz);
    }
    return total;
  }

  double get horizontalExtentMeters {
    if (points.isEmpty) return 0;
    var minX = points.first.xMeters;
    var maxX = points.first.xMeters;
    var minY = points.first.yMeters;
    var maxY = points.first.yMeters;

    for (final point in points.skip(1)) {
      minX = math.min(minX, point.xMeters);
      maxX = math.max(maxX, point.xMeters);
      minY = math.min(minY, point.yMeters);
      maxY = math.max(maxY, point.yMeters);
    }

    final dx = maxX - minX;
    final dy = maxY - minY;
    return math.sqrt(dx * dx + dy * dy);
  }

  Map<String, dynamic> toJson() => {
        'schema': 'ar_campus_nav.mapping.v3',
        'id': id,
        'venue_id': venueId,
        'venue_name': venueName,
        'floor': floor,
        'created_at': createdAt.toIso8601String(),
        'start_anchor_id': startAnchorId,
        'start_anchor_label': startAnchorLabel,
        if (offlineVisualReferencePngBase64 != null)
          'offline_visual_reference_png_b64': offlineVisualReferencePngBase64,
        if (offlineVisualReferenceWidthMeters != null)
          'offline_visual_reference_width_m': offlineVisualReferenceWidthMeters,
        if (offlineVisualStartOffsetX != null)
          'offline_visual_start_offset_x': offlineVisualStartOffsetX,
        if (offlineVisualStartOffsetY != null)
          'offline_visual_start_offset_y': offlineVisualStartOffsetY,
        if (offlineVisualStartOffsetZ != null)
          'offline_visual_start_offset_z': offlineVisualStartOffsetZ,
        if (offlineVisualStartForwardX != null)
          'offline_visual_start_forward_x': offlineVisualStartForwardX,
        if (offlineVisualStartForwardY != null)
          'offline_visual_start_forward_y': offlineVisualStartForwardY,
        if (offlineVisualStartForwardZ != null)
          'offline_visual_start_forward_z': offlineVisualStartForwardZ,
        if (offlineExtraReferenceJson != null)
          'offline_extra_reference_json': offlineExtraReferenceJson,
        'origin_heading_deg': originHeadingDegrees,
        'step_length_m': stepLengthMeters,
        'source': source,
        'raw_point_count': effectiveRawPointCount,
        'tracking_interruptions': trackingInterruptions,
        'rejected_pose_jumps': rejectedPoseJumps,
        'segment_starts': effectiveSegmentStarts,
        'points': points.map((point) => point.toJson()).toList(growable: false),
        'markers': markers.map((marker) => marker.toJson()).toList(growable: false),
      };

  factory MappingSession.fromJson(Map<String, dynamic> json) {
    return MappingSession(
      id: json['id'] as String,
      venueId: json['venue_id'] as String,
      venueName: json['venue_name'] as String,
      floor: (json['floor'] as num).toInt(),
      createdAt: DateTime.parse(json['created_at'] as String),
      startAnchorId: json['start_anchor_id'] as String?,
      startAnchorLabel: json['start_anchor_label'] as String?,
      offlineVisualReferencePngBase64:
          json['offline_visual_reference_png_b64'] as String?,
      offlineVisualReferenceWidthMeters:
          (json['offline_visual_reference_width_m'] as num?)?.toDouble(),
      offlineVisualStartOffsetX:
          (json['offline_visual_start_offset_x'] as num?)?.toDouble(),
      offlineVisualStartOffsetY:
          (json['offline_visual_start_offset_y'] as num?)?.toDouble(),
      offlineVisualStartOffsetZ:
          (json['offline_visual_start_offset_z'] as num?)?.toDouble(),
      offlineVisualStartForwardX:
          (json['offline_visual_start_forward_x'] as num?)?.toDouble(),
      offlineVisualStartForwardY:
          (json['offline_visual_start_forward_y'] as num?)?.toDouble(),
      offlineVisualStartForwardZ:
          (json['offline_visual_start_forward_z'] as num?)?.toDouble(),
      offlineExtraReferenceJson: json['offline_extra_reference_json'] as String?,
      originHeadingDegrees:
          (json['origin_heading_deg'] as num?)?.toDouble() ?? 0,
      stepLengthMeters: (json['step_length_m'] as num?)?.toDouble() ?? 0,
      source: json['source'] as String? ?? 'step_compass',
      rawPointCount: (json['raw_point_count'] as num?)?.toInt() ?? 0,
      trackingInterruptions:
          (json['tracking_interruptions'] as num?)?.toInt() ?? 0,
      rejectedPoseJumps:
          (json['rejected_pose_jumps'] as num?)?.toInt() ?? 0,
      segmentStarts: (json['segment_starts'] as List<dynamic>? ?? const [0])
          .map((item) => (item as num).toInt())
          .toList(growable: false),
      points: (json['points'] as List<dynamic>)
          .map((item) => MappingPoint.fromJson(item as Map<String, dynamic>))
          .toList(growable: false),
      markers: (json['markers'] as List<dynamic>)
          .map((item) => MappingMarker.fromJson(item as Map<String, dynamic>))
          .toList(growable: false),
    );
  }
}
