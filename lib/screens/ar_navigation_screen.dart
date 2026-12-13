import 'dart:async';
import 'dart:convert';
import 'dart:math' as math;
import 'dart:typed_data';
import 'dart:ui' as ui;

import 'package:flutter/material.dart';
import 'package:flutter/services.dart' show MethodChannel, MissingPluginException;
import 'package:qr_flutter/qr_flutter.dart';

import '../models/anchor_point.dart';
import '../models/destination.dart';
import '../models/route_result.dart';
import '../models/venue.dart';
import '../services/ar_pose_service.dart';
import '../services/ar_route_coordinates.dart';
import '../services/route_scenes.dart';
import '../services/find_me.dart';
import '../services/anchor_codec.dart';
import '../services/route_engine.dart';
import '../services/visual_anchor_spec.dart';
import 'qr_anchor_scanner_screen.dart';

class ArNavigationResult {
  const ArNavigationResult({
    required this.route,
    required this.anchor,
    required this.mapToCompassOffset,
    this.report,
  });

  final RouteResult route;
  final AnchorPoint? anchor;
  final double? mapToCompassOffset;
  final String? report;
}

/// Pass 7 world-space AR navigation.
///
/// Flutter prepares the selected graph route in a route-local meter frame.
/// Native ARCore owns the camera while navigation is active, aligns that
/// meter frame to the user's real starting pose, and renders breadcrumbs.
class ArNavigationScreen extends StatefulWidget {
  const ArNavigationScreen({
    super.key,
    required this.venue,
    required this.destination,
    required this.initialRoute,
    this.initialAnchor,
    this.initialMapToCompassOffset,
    this.ar = const ArPoseService(),
  });

  final Venue venue;
  final Destination destination;
  final RouteResult initialRoute;
  final AnchorPoint? initialAnchor;
  final double? initialMapToCompassOffset;
  final ArPoseService ar;

  @override
  State<ArNavigationScreen> createState() => _ArNavigationScreenState();
}

class _ArNavigationScreenState extends State<ArNavigationScreen> {
  ArPoseService get _ar => widget.ar;
  static const _channel = MethodChannel('ar_campus_nav/find_me');
  late final _search = FindMe(widget.venue);
  bool _searchActive = false;
  String? _report;

  // The selected photo is just a hint. Defer the route and optional QR
  // until the camera has verified the actual entrance and its heading.
  void _listenForEntrance() {
    _searchActive = true;
    _channel.setMethodCallHandler((call) async {
      if (!mounted || !_searchActive || _nativeClosed) {
        throw MissingPluginException();
      }
      final args = call.arguments as Map;
      final id = args['id'] as String;
      try {
        final anchor = _search.candidates.singleWhere((a) => a.id == id);
        if (call.method == 'photo') {
          return base64Decode(anchor.offlineVisualReferencePngBase64!);
        }
        if (call.method == 'virtualQr') {
          return await _visualAnchorPng(anchor);
        }
        if (call.method != 'route') throw MissingPluginException();
        return _search.resolve(
          id: id,
          destination: widget.destination.nodeId,
          right: (args['right'] as num).toDouble(),
          forward: (args['forward'] as num).toDouble(),
          up: (args['up'] as num).toDouble(),
        );
      } on StateError {
        return {'message': 'No continuous route from here to ${widget.destination.name}. Try another entrance.'};
      }
    });
  }

  void _stopSearch() {
    if (!_searchActive) return;
    _searchActive = false;
    _channel.setMethodCallHandler(null);
  }
  final AnchorCodec _anchorCodec = const AnchorCodec();
  final RouteEngine _routeEngine = const RouteEngine();

  StreamSubscription<ArPose>? _poseSubscription;
  late RouteResult _route;
  AnchorPoint? _anchor;

  String _status = 'Preparing ARCore...';
  bool _starting = true;
  bool _nativeClosed = false;
  bool _handlingReanchor = false;
  bool _arrived = false;

  @override
  void initState() {
    super.initState();

    _route = widget.initialRoute;
    _anchor = widget.initialAnchor;

    _poseSubscription = _ar.poses.listen(
      (pose) {
        if (!mounted) return;

        if (pose.tracking == 'NAV_CLOSED') {
          _nativeClosed = true;
          _report = pose.errorMessage;
          // A route request alone is provisional. Use only a start the
          // native session actually installed, never a stale scan reply.
          if (_searchActive && pose.startId != null) {
            try {
              final anchor = _search.candidates.singleWhere((a) => a.id == pose.startId);
              _route = _search.routeFrom(anchor, widget.destination.nodeId);
              _anchor = anchor;
            } on StateError {
              // An unknown ID cannot overwrite the last valid preview.
            }
          }
          _stopSearch();
          _finish();
          return;
        }

        if (pose.tracking == 'REANCHOR_REQUEST') {
          if (!_handlingReanchor) {
            unawaited(_reanchorFromQr());
          }
          return;
        }

        if (pose.tracking == 'OFFLINE_VISUAL_START_LOCKED') {
          setState(() {
            _status =
                'Start restored offline. The virtual QR and route are locked '
                'to the saved entrance scene.';
          });
          return;
        }

        if (pose.tracking == 'VISUAL_ANCHOR_LOCKED') {
          setState(() {
            _status =
                'Visual QR locked. Position + direction are anchored to the '
                'physical marker.';
          });
          return;
        }

        if (pose.tracking == 'ARRIVED') {
          setState(() {
            _arrived = true;
            _status = 'Destination reached.';
          });
          return;
        }

        if (pose.tracking == 'TRACKING') {
          if (_status != 'World tracking active') {
            setState(() => _status = 'World tracking active');
          }
          return;
        }

        if (pose.tracking == 'ERROR') {
          setState(() {
            _status = pose.errorMessage ?? 'ARCore tracking error.';
            _starting = false;
          });
        }
      },
      onError: (Object error) {
        if (!mounted) return;
        setState(() {
          _status = 'ARCore stream error: $error';
          _starting = false;
        });
      },
    );

    WidgetsBinding.instance.addPostFrameCallback((_) {
      _startNavigation();
    });
  }

  ({
    double forwardX,
    double forwardY,
    double rightX,
    double rightY,
  })? _routeFrameBasis() {
    final nodes = _route.nodes;
    if (nodes.length < 2) return null;

    final start = nodes.first;
    const preferredFitMeters = 2.5;
    final prefix = <({double x, double y})>[
      (x: start.x, y: start.y),
    ];

    var cumulative = 0.0;
    for (var i = 1; i < nodes.length; i++) {
      final previous = nodes[i - 1];
      final current = nodes[i];
      final dx = current.x - previous.x;
      final dy = current.y - previous.y;
      cumulative += math.sqrt(dx * dx + dy * dy);
      prefix.add((x: current.x, y: current.y));

      if (cumulative >= preferredFitMeters && prefix.length >= 4) {
        break;
      }
    }

    final end = prefix.last;
    final endDx = end.x - start.x;
    final endDy = end.y - start.y;
    final endDistance = math.sqrt(endDx * endDx + endDy * endDy);
    if (endDistance < 0.0001) return null;

    var meanX = 0.0;
    var meanY = 0.0;
    for (final point in prefix) {
      meanX += point.x;
      meanY += point.y;
    }
    meanX /= prefix.length;
    meanY /= prefix.length;

    var covXX = 0.0;
    var covXY = 0.0;
    var covYY = 0.0;
    for (final point in prefix) {
      final x = point.x - meanX;
      final y = point.y - meanY;
      covXX += x * x;
      covXY += x * y;
      covYY += y * y;
    }

    final angle = 0.5 * math.atan2(
      2.0 * covXY,
      covXX - covYY,
    );

    var forwardX = math.cos(angle);
    var forwardY = math.sin(angle);
    if (forwardX * endDx + forwardY * endDy < 0) {
      forwardX = -forwardX;
      forwardY = -forwardY;
    }

    return (
      forwardX: forwardX,
      forwardY: forwardY,
      rightX: -forwardY,
      rightY: forwardX,
    );
  }

  List<Map<String, dynamic>> _routeLocalPoints() {
    final nodes = _route.nodes;
    if (nodes.length < 2) return const [];

    final start = nodes.first;

    // V13: the virtual QR's real pose can differ from the linked walkable
    // route node. Map right/forward into the checkpoint's own metric frame.
    // This is what makes each independently placed entrance face correctly.
    if (_anchor?.offlineCheckpointReady == true &&
        _anchor?.nodeId == start.id) {
      final checkpoint = _anchor!;
      return ArRouteCoordinates.from3DCheckpointNodes(
        nodes,
        checkpointRightMeters: checkpoint.checkpointRightMeters!,
        checkpointForwardMeters: checkpoint.checkpointForwardMeters!,
        checkpointFacingDegrees: checkpoint.checkpointFacingDegrees!,
        checkpointUpMeters: checkpoint.checkpointUpMeters!,
      );
    }

    // Legacy offline visual starts used a different Y-axis venue transform;
    // retain support for imported old maps without confusing V13's raw XYZ.
    if (_anchor?.offlineVisualReady == true &&
        _anchor?.nodeId == start.id) {
      return ArRouteCoordinates.fromMappedVenueNodes(
        nodes,
        mapHeadingDegrees: _anchor?.headingDegrees ?? 0,
      );
    }

    // Backward-compatible fallback for older/manual routes, which lack a
    // preserved physical origin and therefore infer a path heading.
    final basis = _routeFrameBasis();
    if (basis == null) return const [];

    return [
      for (final node in nodes)
        {
          'right': (node.x - start.x) * basis.rightX +
              (node.y - start.y) * basis.rightY,
          'forward': (node.x - start.x) * basis.forwardX +
              (node.y - start.y) * basis.forwardY,
          'label': node.label,
          'semantic': node.type != 'path',
        },
    ];
  }

  double? _visualAnchorRouteOffsetDegrees(AnchorPoint anchor) {
    if (!anchor.visualPoseReady) return null;
    final basis = _routeFrameBasis();
    if (basis == null) return null;

    var routeHeading =
        math.atan2(basis.forwardX, -basis.forwardY) * 180.0 / math.pi;
    routeHeading %= 360.0;
    if (routeHeading < 0) routeHeading += 360.0;

    var delta = routeHeading - anchor.headingDegrees!;
    while (delta > 180.0) delta -= 360.0;
    while (delta <= -180.0) delta += 360.0;
    return delta;
  }

  Future<Uint8List?> _visualAnchorPng(AnchorPoint anchor) async {
    final payload = _anchorCodec.encode(
      venue: widget.venue,
      anchor: anchor,
    );
    final painter = QrPainter(
      data: payload,
      version: QrVersions.auto,
      errorCorrectionLevel: QrErrorCorrectLevel.L,
      gapless: true,
      eyeStyle: const QrEyeStyle(
        eyeShape: QrEyeShape.square,
        color: Color(0xFF000000),
      ),
      dataModuleStyle: const QrDataModuleStyle(
        dataModuleShape: QrDataModuleShape.square,
        color: Color(0xFF000000),
      ),
    );
    final size = VisualAnchorSpec.renderPixels;
    final recorder = ui.PictureRecorder();
    final canvas = ui.Canvas(recorder);
    canvas.drawRect(
      ui.Rect.fromLTWH(0, 0, size.toDouble(), size.toDouble()),
      ui.Paint()..color = const Color(0xFFFFFFFF),
    );
    painter.paint(
      canvas,
      ui.Size(size.toDouble(), size.toDouble()),
    );
    final image = await recorder.endRecording().toImage(size, size);
    final bytes = await image.toByteData(format: ui.ImageByteFormat.png);
    image.dispose();
    if (bytes == null) return null;
    return bytes.buffer.asUint8List(
      bytes.offsetInBytes,
      bytes.lengthInBytes,
    );
  }

  Future<bool> _startNavigation() async {
    if (!mounted) return false;
    // A multi-floor path is safe to attempt ONLY when all edges carry
    // measured XYZ from one 3D recording and a visual checkpoint can
    // restore that recording's yaw and translation before AR is rendered.
    if ((_route.crossesFloors || _anchor?.offlineCheckpointReady == true ||
            _anchor?.offlineSceneBase64 != null) &&
        (!_route.hasMeasured3DContinuity ||
         _anchor?.offlineCheckpointReady != true ||
         _route.nodes.first.id != _anchor!.nodeId)) {
      setState(() {
        _status = 'SAFETY GATE: Live AR needs continuously '
            'measured XYZ, a saved offline start checkpoint and verified '
            'camera relocalization. No manual alignment across floors.';
        _starting = false;
      });
      return false;
    }

    final offlineAnchor = _anchor != null &&
            _anchor!.offlineVisualReady &&
            _route.nodes.isNotEmpty &&
            _route.nodes.first.id == _anchor!.nodeId
        ? _anchor
        : null;

    final visualAnchor = _anchor != null &&
            _anchor!.visualPoseReady &&
            _route.nodes.isNotEmpty &&
            _route.nodes.first.id == _anchor!.nodeId
        ? _anchor
        : null;
    final points = _routeLocalPoints();
    if (points.length < 2) {
      setState(() {
        _status = 'This route does not contain enough spatial points.';
        _starting = false;
      });
      return false;
    }

    final permission = await _ar.ensureCameraPermission();
    if (!mounted) return false;

    if (!permission) {
      setState(() {
        _status = 'Camera permission is required for AR navigation.';
        _starting = false;
      });
      return false;
    }

    try {
      _stopSearch();
      final automatic = offlineAnchor?.offlineSceneBase64 != null &&
          _search.candidates.length > 1;
      final findScenes = automatic
          ? _search.searchData(guideId: offlineAnchor!.id)
          : const <Map<String, dynamic>>[];
      final scenes = offlineAnchor == null || automatic
          ? const <Map<String, dynamic>>[]
          : RouteScenes.build(
              nodes: _route.nodes,
              start: offlineAnchor,
              anchors: widget.venue.anchors,
            );
      Uint8List? visualPng;
      if (automatic) {
        _listenForEntrance();
      } else if (scenes.isNotEmpty && offlineAnchor != null) {
        // The virtual marker is a display preference, never a source of pose.
        try {
          visualPng = await _visualAnchorPng(offlineAnchor);
        } catch (_) {
          visualPng = null;
        }
      } else if (visualAnchor != null) {
        visualPng = await _visualAnchorPng(visualAnchor);
      }
      Uint8List? offlineReferencePng;
      if (offlineAnchor != null && scenes.isEmpty && !automatic) {
        try {
          offlineReferencePng = base64Decode(
            offlineAnchor.offlineVisualReferencePngBase64!,
          );
        } on FormatException {
          offlineReferencePng = null;
        }
      }

      final result = await _ar.startNavigation(
        destinationName: widget.destination.name,
        startLabel: _anchor?.label ?? _route.nodes.first.label,
        anchorLocalized: !automatic && _anchor != null,
        requireVerifiedOffline: _anchor?.offlineCheckpointReady == true,
        heightAware: _anchor?.offlineCheckpointReady == true &&
            _route.hasMeasured3DContinuity,
        points: automatic ? const [] : points,
        findScenes: findScenes,
        visualAnchorPng: visualPng,
        visualAnchorWidthMeters: visualAnchor == null
            ? null
            : VisualAnchorSpec.qrWidthMeters,
        visualAnchorLabel: visualAnchor?.label,
        visualAnchorRouteOffsetDegrees: visualAnchor == null
            ? null
            : _visualAnchorRouteOffsetDegrees(visualAnchor),
        routeScenes: scenes,
        offlineReferencePng: offlineReferencePng,
        offlineReferenceWidthMeters:
            offlineAnchor?.offlineVisualReferenceWidthMeters,
        offlineStartOffsetX: offlineAnchor?.offlineVisualStartOffsetX,
        offlineStartOffsetY: offlineAnchor?.offlineVisualStartOffsetY,
        offlineStartOffsetZ: offlineAnchor?.offlineVisualStartOffsetZ,
        offlineStartForwardX: offlineAnchor?.offlineVisualStartForwardX,
        offlineStartForwardY: offlineAnchor?.offlineVisualStartForwardY,
        offlineStartForwardZ: offlineAnchor?.offlineVisualStartForwardZ,
        offlineExtraReferenceJson: offlineAnchor?.offlineExtraReferenceJson,
      );
      if (!mounted) return false;

      setState(() {
        _status = switch (result) {
          'STARTED' when automatic =>
            'Aim at any saved entrance. Wait for the camera to verify the view.',
          'STARTED' when scenes.isNotEmpty =>
            'Match the guide photo and move your phone slightly sideways. '
            'Wait for the route before walking.',
          'STARTED' => offlineAnchor != null
              ? _route.crossesFloors
                  ? 'V17 LIVE 3D ROUTE: recognize the SAME saved entrance '
                    'door/sign/wall offline. Only then will the ribbon climb '
                    'along the measured stairs into the upper floor. '
                    'Stay alert to real steps and tracking loss.'
                  : 'Finding saved start offline. Look around the mapped entrance '
                    'and aim at the same detailed door/sign/wall area used when '
                    'the route was recorded.'
              : visualAnchor != null
                  ? 'Visual localization ready. Point the AR camera at the '
                      '16 cm ${visualAnchor.label} QR and hold it steady until '
                      'the app locks position + direction.'
                  : _anchor == null
                      ? 'Manual start: stand exactly at the selected mapped point, '
                          'FACE the first real corridor and tap FACE PATH & START. '
                          'This is approximate: verify the arrow in the real world.'
                      : 'This anchor is position-only. Use manual alignment now, '
                          'or re-map it with an offline visual start.',
          'INSTALL_REQUESTED' =>
            'Install/update Google Play Services for AR, then retry.',
          _ => 'ARCore: $result',
        };
        _starting = false;
      });
      return result == 'STARTED';
    } catch (error) {
      if (!mounted) return false;
      setState(() {
        _status = 'Could not start spatial AR: $error';
        _starting = false;
      });
      return false;
    }
  }

  Future<void> _reanchorFromQr() async {
    if (_handlingReanchor || _arrived) return;

    setState(() {
      _handlingReanchor = true;
      _status = 'Pausing ARCore to scan a known location...';
    });

    try {
      // ARCore must fully release the camera before MobileScanner opens it.
      await _ar.stopNavigation();
      if (!mounted) return;

      final raw = await Navigator.of(context).push<String>(
        MaterialPageRoute<String>(
          builder: (_) => const QrAnchorScannerScreen(),
        ),
      );
      if (!mounted) return;

      if (raw == null) {
        setState(() {
          _status =
              'Location scan cancelled. Start the AR guide again when ready.';
          _starting = false;
        });
        return;
      }

      final anchor = _anchorCodec.resolve(
        venue: widget.venue,
        rawValue: raw,
      );

      final route = _routeEngine.shortestPath(
        venue: widget.venue,
        startNodeId: anchor.nodeId,
        destinationNodeId: widget.destination.nodeId,
      );

      if (!mounted) return;

      if (route.legs.isEmpty &&
          anchor.nodeId == widget.destination.nodeId) {
        setState(() {
          _anchor = anchor;
          _route = route;
          _arrived = true;
          _status = 'Destination confirmed by QR: ${anchor.label}';
        });
        return;
      }

      setState(() {
        _anchor = anchor;
        _route = route;
        _arrived = false;
        _starting = true;
        _status =
            'Anchor confirmed: ${anchor.label}. Restarting ARCore...';
      });

      final result = await _startNavigation();
      if (!mounted) return;

      if (result) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text(
              anchor.visualPoseReady
                  ? 'Location confirmed at ${anchor.label}. Point the AR '
                      'camera at its 16 cm QR and hold steady for visual lock.'
                  : 'Location confirmed at ${anchor.label}. Face the real next '
                      'corridor, then tap FACE PATH & START. '
                      'Verify the first arrow before walking.',
            ),
          ),
        );
      }
    } on FormatException catch (error) {
      if (!mounted) return;
      setState(() {
        _status = error.message;
        _starting = false;
      });
    } catch (error) {
      if (!mounted) return;
      setState(() {
        _status = 'Could not scan location: $error';
        _starting = false;
      });
    } finally {
      if (mounted) {
        setState(() => _handlingReanchor = false);
      }
    }
  }

  Future<void> _retry() async {
    setState(() {
      _starting = true;
      _status = 'Preparing ARCore...';
    });
    await _startNavigation();
  }

  void _finish() {
    if (!mounted) return;
    Navigator.of(context).pop(
      ArNavigationResult(
        route: _route,
        anchor: _anchor,
        mapToCompassOffset: widget.initialMapToCompassOffset,
        report: _report,
      ),
    );
  }

  @override
  void dispose() {
    _stopSearch();
    _poseSubscription?.cancel();
    if (!_nativeClosed) {
      unawaited(_ar.stopNavigation());
    }
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return PopScope(
      onPopInvokedWithResult: (didPop, _) {
        if (didPop && !_nativeClosed) {
          unawaited(_ar.stopNavigation());
        }
      },
      child: Scaffold(
        backgroundColor: const Color(0xFF07101F),
        appBar: AppBar(
          title: const Text('Spatial AR Guide'),
        ),
        body: Center(
          child: Padding(
            padding: const EdgeInsets.all(28),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                if (_starting)
                  const CircularProgressIndicator()
                else
                  const Icon(
                    Icons.view_in_ar_rounded,
                    color: Color(0xFF72A7FF),
                    size: 56,
                  ),
                const SizedBox(height: 18),
                Text(
                  widget.destination.name,
                  textAlign: TextAlign.center,
                  style: const TextStyle(
                    fontSize: 24,
                    fontWeight: FontWeight.w900,
                  ),
                ),
                const SizedBox(height: 10),
                Text(
                  _status,
                  textAlign: TextAlign.center,
                  style: const TextStyle(
                    color: Colors.white60,
                    height: 1.45,
                  ),
                ),
                const SizedBox(height: 22),
                Text(
                  _anchor?.offlineVisualReady == true
                      ? 'This route restores its start fully offline from the '
                          'saved entrance scene. No GPS, internet, printed QR, '
                          'or direction walk is required.'
                      : 'Older routes may still use the visual-QR or manual '
                          'alignment fallback until they are re-mapped with an '
                          'offline visual start.',
                  textAlign: TextAlign.center,
                  style: const TextStyle(
                    color: Colors.white38,
                    fontSize: 12,
                    height: 1.45,
                  ),
                ),
                if (_arrived) ...[
                  const SizedBox(height: 24),
                  const Icon(
                    Icons.check_circle_rounded,
                    color: Color(0xFF3DDC97),
                    size: 44,
                  ),
                  const SizedBox(height: 8),
                  const Text(
                    'Destination reached',
                    style: TextStyle(fontWeight: FontWeight.w900),
                  ),
                ] else if (!_starting) ...[
                  const SizedBox(height: 24),
                  OutlinedButton.icon(
                    onPressed: _handlingReanchor ? null : _retry,
                    icon: const Icon(Icons.refresh_rounded),
                    label: const Text('RETRY ARCORE'),
                  ),
                ],
              ],
            ),
          ),
        ),
      ),
    );
  }
}
