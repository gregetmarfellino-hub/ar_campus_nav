import 'dart:async';
import 'dart:convert';
import 'dart:typed_data';
import 'dart:ui' as ui;

import 'package:qr_flutter/qr_flutter.dart';
import 'dart:math' as math;

import 'package:flutter/material.dart';

import '../models/mapping_session.dart';
import '../models/venue.dart';
import '../services/ar_pose_service.dart';
import '../services/continuous_3d_trace.dart';
import '../services/loop_closure_diagnostics.dart';
import '../services/mapping_path_simplifier.dart';
import '../services/mapping_storage.dart';
import '../services/route_endpoint_policy.dart';
import '../services/visual_anchor_spec.dart';
import '../widgets/mapping_landmark_dialog.dart';
import 'mapping_review_screen.dart';

/// V10 experiment: record a REAL 3D trajectory in ONE running ARCore world.
///
/// This deliberately does NOT apply a floor-flattened venue override or
/// pretend that separate saved 2D floors already share a 6DoF alignment.
class Continuous3DMappingScreen extends StatefulWidget {
  const Continuous3DMappingScreen({
    super.key,
    required this.venue,
    required this.startFloor,
  });

  final Venue venue;
  final int startFloor;

  @override
  State<Continuous3DMappingScreen> createState() =>
      _Continuous3DMappingScreenState();
}

class _Continuous3DMappingScreenState
    extends State<Continuous3DMappingScreen> {
  static const _blue = Color(0xFF66B7FF);
  static const _green = Color(0xFF3DDC97);
  static const _requiredStableSamples = 10;

  final _ar = const ArPoseService();
  final _storage = const MappingStorage();
  StreamSubscription<ArPose>? _poses;

  final List<MappingPoint> _points = [];
  final List<MappingMarker> _markers = [];
  ArPose _pose = const ArPose(tracking: 'STOPPED');
  int _floor = 1;
  late int _startFloor;
  MappingSession? _finishedSession;
  int _stableSamples = 0;
  int _recoverySamples = 0;
  bool _automaticRecoveryPending = false;
  int _trackingInterruptions = 0;
  int _rejectedJumps = 0;
  int _lastRefreshMs = 0;
  bool _starting = false;
  bool _arStarted = false;
  bool _recording = false;
  bool _paused = false;
  bool _trackingInterrupted = false;
  int _resumeAfterPoseNanos = 0;
  bool _restartEmptyStartAfterEntrance = false;
  MappingPoint? _emptyStartRecoveryPose;
  bool _busy = false;
  String _message = 'Start at the beginning of the path you want to record.';
  // Every recording has a stable ID. Periodic local drafts are overwritten by
  // the final saved route, so a crash never creates dozens of orphan files.
  String? _recordingId;
  DateTime? _recordingStartedAt;
  Future<void>? _pendingDraftSave;
  bool _draftSaving = false;
  int _lastDraftSaveMs = 0;
  int _draftSavedPoints = 0;
  String? _draftError;

  @override
  void initState() {
    super.initState();
    _startFloor = widget.startFloor;
    _floor = _startFloor;
    _poses = _ar.poses.listen(_onPose, onError: (Object error) {
      if (!mounted) return;
      setState(() => _message = 'ARCore event: $error');
    });
  }

  @override
  void dispose() {
    _poses?.cancel();
    if (_arStarted) unawaited(_ar.stop());
    super.dispose();
  }

  String _floorName(int floor) =>
      floor < 0 ? 'Basement ${floor.abs()}' : 'Floor $floor';

  // ARCore camera yaw is relative to THIS tracking session, not magnetic
  // north. Keep a compass-style readout without a second mapping engine.
  double get _relativeYawDegrees {
    final p = _pose;
    final sinY = 2 * (p.qw * p.qy + p.qx * p.qz);
    final cosY = 1 - 2 * (p.qy * p.qy + p.qz * p.qz);
    return (math.atan2(sinY, cosY) * 180 / math.pi + 360) % 360;
  }

  MappingPoint _pointFrom(ArPose pose) => MappingPoint(
        xMeters: pose.x,
        yMeters: pose.forward,
        upMeters: pose.y,
        headingDegrees: 0,
        stepIndex: _points.length,
        timestampMs: pose.timestampNanos ~/ 1000000,
      );

  double _distance(MappingPoint a, MappingPoint b) {
    final dx = b.xMeters - a.xMeters;
    final dy = b.yMeters - a.yMeters;
    final dz = b.upMeters - a.upMeters;
    return math.sqrt(dx * dx + dy * dy + dz * dz);
  }

  void _refresh({bool force = false}) {
    if (!mounted) return;
    final now = DateTime.now().millisecondsSinceEpoch;
    if (force || now - _lastRefreshMs >= 125) {
      _lastRefreshMs = now;
      setState(() {});
    }
  }

  void _onPose(ArPose pose) {
    if (!mounted || !_arStarted) return;
    final real = pose.isTracking && pose.timestampNanos > 0;
    if (!real) {
      if (_restartEmptyStartAfterEntrance) {
        _recoverySamples = 0;
        _emptyStartRecoveryPose = null;
      }
      if (_recording && !_trackingInterrupted &&
          pose.tracking == 'PAUSED') {
        _trackingInterruptions++;
        _trackingInterrupted = true;
        _automaticRecoveryPending = !_paused && !_busy;
        _paused = true;
        _recoverySamples = 0;
        _message =
            'TRACKING PAUSED — the saved path is protected. '
            'Hold steady near your last location; recording will resume '
            'automatically only if ARCore returns to that same 3D point.';
        _refresh(force: true);
      }
      return;
    }

    _pose = pose;
    if (_starting && !_recording) {
      _stableSamples++;
      if (_stableSamples >= _requiredStableSamples) {
        _recording = true;
        _starting = false;
        _points
          ..clear()
          ..add(_pointFrom(pose));
        _markers.clear();
        _message =
            'Walk to record the path. Add an entrance at a fixed sign or '
            'door whenever needed. You can record without an entrance.';
      }
      _refresh(force: _recording);
      return;
    }
    if (!_recording) return;
    // Capture, naming and previews are explicit stops, not walking.
    // Never append samples or auto-resume while any modal operation is open.
    if (_busy) {
      _refresh();
      return;
    }
    // A cancelled entrance at the beginning must not strand an empty route.
    // Replace only an unsaved, unmarked initial sketch, not any real path.
    // ARCore's existing XYZ coordinate frame is unchanged.
    if (_restartEmptyStartAfterEntrance) {
      if (pose.timestampNanos <= _resumeAfterPoseNanos) return;
      final next = _pointFrom(pose);
      final previous = _emptyStartRecoveryPose;
      if (previous == null || _distance(previous, next) > 0.15) {
        _emptyStartRecoveryPose = next;
        _recoverySamples = 1;
      } else {
        _recoverySamples++;
      }
      if (_recoverySamples >= 6) {
        _points
          ..clear()
          ..add(next);
        _restartEmptyStartAfterEntrance = false;
        _emptyStartRecoveryPose = null;
        _trackingInterrupted = false;
        _automaticRecoveryPending = false;
        _recoverySamples = 0;
        _paused = false;
        _message = 'Ready. Walk to record your path, or add an entrance at a fixed sign.';
        _refresh(force: true);
      } else {
        _refresh();
      }
      return;
    }
    if (_trackingInterrupted) {
      if (pose.timestampNanos <= _resumeAfterPoseNanos) return;
      final gap = _points.isEmpty
          ? double.infinity
          : _distance(_points.last, _pointFrom(pose));
      if (gap <= 0.80) {
        _recoverySamples++;
      } else {
        _recoverySamples = 0;
      }
      if (_recoverySamples >= 6) {
        _trackingInterrupted = false;
        if (_automaticRecoveryPending) {
          _paused = false;
          _message =
              'TRACKING RESTORED at the same physical point. '
              '3D recording resumed automatically; no staircase gap added.';
        } else {
          _message = 'Tracking restored. Press RESUME when ready.';
        }
        _automaticRecoveryPending = false;
        _recoverySamples = 0;
        _refresh(force: true);
      } else if (gap > 1.20) {
        _message =
            'ARCore recovered but shifted ${gap.toStringAsFixed(1)} m '
            'from the last trusted sample. Path stays stopped to avoid '
            'a false staircase. You can FINISH & SAVE the safe portion '
            'instead of losing your entire recording.';
        _refresh();
      } else {
        _refresh();
      }
      return;
    }
    if (_paused) {
      _refresh();
      return;
    }
    final next = _pointFrom(pose);
    if (_points.isEmpty) {
      _points.add(next);
      _refresh(force: true);
      return;
    }
    final previous = _points.last;
    final delta = _distance(previous, next);
    final elapsed = (next.timestampMs - previous.timestampMs) / 1000.0;
    if (delta > 1.5 ||
        (elapsed > 0 && delta > 0.35 + 3.0 * elapsed)) {
      _rejectedJumps++;
      _paused = true;
      _trackingInterrupted = true;
      _automaticRecoveryPending = true;
      _recoverySamples = 0;
      _message =
          'SUDDEN ARCORE JUMP rejected (${delta.toStringAsFixed(1)} m). '
          'Hold steady: tracking resumes itself if it returns to the '
          'last trusted location. Otherwise SAVE the safe part of this route.';
      _refresh(force: true);
      return;
    }
    if (delta >= 0.10 && next.timestampMs > previous.timestampMs) {
      if (_points.length >= 12000) {
        _paused = true;
        _message = 'Recording limit reached. Save this route.';
      } else {
        _points.add(next);
        _autoSaveDraft();
      }
    }
    _refresh();
  }

  MappingSession _sessionSnapshot({
    required List<MappingPoint> points,
    required List<MappingMarker> markers,
    required bool isDraft,
    required int rawPointCount,
  }) {
    final id = _recordingId;
    final created = _recordingStartedAt;
    if (id == null || created == null) {
      throw StateError('Recording identity is not initialized.');
    }
    return MappingSession(
      id: id,
      venueId: widget.venue.id,
      venueName: widget.venue.name,
      floor: _startFloor,
      createdAt: created,
      startAnchorId: null,
      startAnchorLabel:
          '${_floorName(_startFloor)} live 3D session origin',
      originHeadingDegrees: 0,
      stepLengthMeters: 0,
      source: isDraft ? 'arcore_spatial_3d_draft' : 'arcore_spatial_3d',
      points: points,
      markers: markers,
      rawPointCount: rawPointCount,
      trackingInterruptions: _trackingInterruptions,
      rejectedPoseJumps: _rejectedJumps,
    );
  }

  void _autoSaveDraft({bool force = false}) {
    if (!_recording || _busy || _draftSaving || _points.length < 3 ||
        _recordingId == null) return;
    final now = DateTime.now().millisecondsSinceEpoch;
    if (!force && now - _lastDraftSaveMs < 10000) return;
    if (!force && _points.length == _draftSavedPoints) return;

    _draftSaving = true;
    _lastDraftSaveMs = now;
    final pointCount = _points.length;
    final snapshot = _sessionSnapshot(
      points: List<MappingPoint>.unmodifiable(_points),
      markers: List<MappingMarker>.unmodifiable(_markers),
      isDraft: true,
      rawPointCount: pointCount,
    );
    _pendingDraftSave = _persistDraft(snapshot, pointCount);
  }

  Future<void> _persistDraft(MappingSession snapshot, int count) async {
    try {
      await _storage.save(snapshot);
      _draftSavedPoints = count;
      _draftError = null;
    } catch (error) {
      _draftError = error.toString();
    } finally {
      _draftSaving = false;
      _refresh();
    }
  }

  Future<void> _startRecording() async {
    if (_starting || _arStarted || _busy) return;
    setState(() {
      _starting = true;
      _stableSamples = 0;
      _recording = false;
      _paused = false;
      _trackingInterrupted = false;
      _recoverySamples = 0;
      _automaticRecoveryPending = false;
      _floor = _startFloor;
      _trackingInterruptions = 0;
      _rejectedJumps = 0;
      _finishedSession = null;
      _resumeAfterPoseNanos = 0;
      _restartEmptyStartAfterEntrance = false;
      _emptyStartRecoveryPose = null;
      _pose = const ArPose(tracking: 'STOPPED');
      _recordingStartedAt = DateTime.now();
      _recordingId =
          'continuous3d_${_recordingStartedAt!.microsecondsSinceEpoch}';
      _lastDraftSaveMs = DateTime.now().millisecondsSinceEpoch;
      _draftSavedPoints = 0;
      _draftError = null;
      _pendingDraftSave = null;
      _draftSaving = false;
      _points.clear();
      _markers.clear();
      _message = 'Checking camera and starting continuous ARCore tracking...';
    });
    try {
      final granted = await _ar.ensureCameraPermission();
      if (!granted) {
        if (mounted) setState(() {
          _starting = false;
          _message = 'Camera permission is required for this experiment.';
        });
        return;
      }
      final status = await _ar.start();
      if (!mounted) return;
      if (status != 'STARTED') {
        setState(() {
          _starting = false;
          _message = 'ARCore could not start: $status';
        });
        return;
      }
      setState(() {
        _arStarted = true;
        _message = 'Hold steady until ARCore is stable: '
            '0/$_requiredStableSamples tracking samples.';
      });
    } catch (error) {
      if (mounted) setState(() {
        _starting = false;
        _message = 'Failed to start 3D capture: $error';
      });
    }
  }

  void _togglePause() {
    if (!_recording || _busy || _restartEmptyStartAfterEntrance) return;
    if (!_paused) {
      setState(() {
        _paused = true;
        _automaticRecoveryPending = false;
        _message =
            'Paused. The same ARCore session is still tracking. '
            'Do NOT move far away before resuming a continuous path.';
      });
      return;
    }
    if (!_pose.isTracking || _trackingInterrupted || _points.isEmpty) return;
    if (_pose.timestampNanos <= _resumeAfterPoseNanos) {
      setState(() => _message = 'Waiting for a fresh camera pose. Hold still and retry RESUME.');
      return;
    }
    final gap = _distance(_points.last, _pointFrom(_pose));
    if (gap > 0.60) {
      setState(() {
        _message =
            'Cannot resume: ${gap.toStringAsFixed(1)} m from the last '
            'recorded point. Walk back. V10 never invents a staircase '
            'connection across a tracking gap.';
      });
      return;
    }
    setState(() {
      _paused = false;
      _message = 'Continuous 3D recording resumed in the same ARCore frame.';
    });
  }

  // One tap at a known landing; NO keyboard, route reset, or interruption.
  // A floor marker is OPTIONAL metadata — measured XYZ is already recorded.
  void _markFloor({required bool upstairs}) {
    if (!_recording || _paused || _trackingInterrupted || _points.isEmpty) {
      return;
    }
    final next = upstairs
        ? (_floor == -1 ? 1 : _floor + 1)
        : (_floor == 1 ? -1 : _floor - 1);
    if (_markers.any((m) => m.type == 'floor_level' &&
        m.pointIndex == _points.length - 1)) {
      setState(() => _message = 'A floor label already exists here. Walk to the next landing before marking another floor.');
      return;
    }
    final last = _points.last;
    setState(() {
      _floor = next;
      _markers.add(MappingMarker(
        id: 'v10_level_${_markers.length + 1}_$next',
        label: 'Reached ${_floorName(next)}',
        type: 'floor_level',
        floor: next,
        xMeters: last.xMeters,
        yMeters: last.yMeters,
        upMeters: last.upMeters,
        pointIndex: _points.length - 1,
      ));
      _message = '${_floorName(next)} noted at relative height '
          '${last.upMeters.toStringAsFixed(1)} m. '
          'Mapping continues in the SAME ARCore session.';
    });
    _autoSaveDraft(force: true);
  }

  // Only the person at the physical start can confirm a real loop closure.
  // This saves a diagnostic marker; it NEVER snaps or corrects the path.
  void _markLoopClosure() {
    if (!_recording || _paused || _trackingInterrupted || _busy ||
        !_pose.isTracking || _points.length < 2) return;
    final index = _points.length - 1;
    final check = LoopClosureDiagnostics.measure(
      points: _points,
      pointIndex: index,
    );
    if (check == null || check.traveledMeters < 10) return;
    final p = _points[index];
    setState(() {
      _markers.add(MappingMarker(
        id: 'v11_loop_check_${DateTime.now().microsecondsSinceEpoch}',
        label: 'Return to start (drift check)',
        type: LoopClosureDiagnostics.markerType,
        floor: _floor,
        xMeters: p.xMeters,
        yMeters: p.yMeters,
        upMeters: p.upMeters,
        pointIndex: index,
      ));
      _message = 'LOOP CHECK: ${check.discrepancyMeters.toStringAsFixed(2)} m '
          '3D start-to-return separation after '
          '${check.traveledMeters.toStringAsFixed(1)} m traveled. '
          'Only meaningful if you physically returned to the original '
          'start. Includes phone placement error; NO geometry was changed.';
    });
    _autoSaveDraft(force: true);
  }

  Future<Uint8List> _renderCheckpointQr(String anchorId) async {
    final payload = Uri(
      scheme: 'arnav',
      host: 'anchor',
      queryParameters: <String, String>{
        'venue': widget.venue.id,
        'id': anchorId,
      },
    ).toString();
    final painter = QrPainter(
      data: payload,
      version: QrVersions.auto,
      errorCorrectionLevel: QrErrorCorrectLevel.L,
    );
    final data = await painter.toImageData(
      VisualAnchorSpec.renderPixels.toDouble(),
      format: ui.ImageByteFormat.png,
    );
    if (data == null) throw StateError('Could not render offline checkpoint QR.');
    return data.buffer.asUint8List(data.offsetInBytes, data.lengthInBytes);
  }

  /// Keep naming optional and open the camera immediately.
  /// A cancelled/empty name uses a safe default rather than losing captured AR.
  Future<String> _nameOfflineCheckpoint(String suggested) async {
    var value = suggested;
    final chosen = await showDialog<String>(
      context: context,
      builder: (dialogContext) => AlertDialog(
        title: const Text('Name this entrance'),
        content: TextFormField(
          autofocus: true,
          initialValue: suggested,
          maxLength: 80,
          decoration: const InputDecoration(
            labelText: 'Entrance / checkpoint name',
            helperText: 'The guide photo travels with the map.',
          ),
          onChanged: (name) => value = name,
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(dialogContext).pop(suggested),
            child: const Text('Keep default'),
          ),
          FilledButton(
            onPressed: () => Navigator.of(dialogContext).pop(value.trim()),
            child: const Text('Save name'),
          ),
        ],
      ),
    );
    final text = chosen?.trim() ?? '';
    return text.length >= 2 && text.length <= 80 ? text : suggested;
  }

  Future<void> _placeOfflineCheckpoint() async {
    if (!_recording || _trackingInterrupted || _busy ||
        _points.isEmpty || !_arStarted || !_pose.isTracking) return;
    if (_distance(_points.last, _pointFrom(_pose)) > 0.60) {
      setState(() => _message = 'Return near the last recorded point before adding an entrance.');
      return;
    }

    final wasPaused = _paused;
    // No saved route or marker depends on this tiny initial sketch yet.
    final emptyStart = _markers.isEmpty && _points.length <= 3 &&
        _draftSavedPoints == 0 && !_draftSaving &&
        List.generate(_points.length - 1,
          (i) => _distance(_points[i], _points[i + 1]))
            .fold<double>(0, (sum, d) => sum + d) <= 0.30;

    // Any entrance on any mapped floor; never reset the original XYZ basis.
    var linkedPoint = _points.last;
    var linkedIndex = _points.length - 1;
    final checkpointNumber = _markers.where((m) => m.type == 'anchor').length + 1;
    final defaultLabel = checkpointNumber == 1
        ? 'Main Entrance'
        : 'Entrance $checkpointNumber';
    setState(() {
      _paused = true;
      _automaticRecoveryPending = false;
      _busy = true;
      _message = 'Keep the entrance in view and slide your phone sideways.';
    });
    var stored = false;
    var message = 'Entrance cancelled. Your path is unchanged.';
    try {
      final id = 'v14_anchor_${DateTime.now().microsecondsSinceEpoch}';
      // Showing a virtual QR is optional. Its rendering cannot block capture.
      Uint8List qr;
      try {
        qr = await _renderCheckpointQr(id);
      } catch (_) {
        qr = Uint8List(0);
      }
      if (!mounted || !_recording) return;

      // The scene-first native flow measures a real landmark and places
      // a virtual QR on it, preserving the existing XYZ frame.
      final placement = await _ar.placeVisualQrAnchor(
        qrPng: qr,
        widthMeters: VisualAnchorSpec.qrWidthMeters,
        preserveMappingFrame: true,
      );
      if (!mounted || !_recording) return;
      if (placement == null) return;
      if (!placement.hasOfflineReference ||
          !placement.rightMeters.isFinite ||
          !placement.forwardMeters.isFinite ||
          !placement.upMeters.isFinite ||
          !placement.facingDegrees.isFinite) {
        message = 'AR QR was placed, but the offline scene reference '
            'is incomplete. Aim at a textured door/sign and retry. '
            'Original route is unchanged.';
        return;
      }

      // The native AR camera has closed before this optional naming step.
      final label = await _nameOfflineCheckpoint(defaultLabel);
      if (!mounted || !_recording) return;
      setState(() {
        // At an empty start, scanning may require a small step sideways.
        // Link the first entrance to the actual measured scan position,
        // rather than forcing a walk back to an arbitrary empty sketch.
        final right = placement.captureCameraRightMeters;
        final forward = placement.captureCameraForwardMeters;
        final up = placement.captureCameraUpMeters;
        final time = placement.captureCameraTimestampMs;
        if (emptyStart && right != null && right.isFinite &&
            forward != null && forward.isFinite && up != null &&
            up.isFinite && time != null && time > 0) {
          linkedPoint = MappingPoint(
            xMeters: right, yMeters: forward, upMeters: up,
            headingDegrees: 0, stepIndex: 0, timestampMs: time,
          );
          linkedIndex = 0;
          _points
            ..clear()
            ..add(linkedPoint);
        }
        _markers.add(MappingMarker(
        id: id,
        label: label,
        type: 'anchor',
        floor: _floor,
        xMeters: linkedPoint.xMeters,
        yMeters: linkedPoint.yMeters,
        upMeters: linkedPoint.upMeters,
        pointIndex: linkedIndex,
        checkpointRightMeters: placement.rightMeters,
        checkpointForwardMeters: placement.forwardMeters,
        checkpointUpMeters: placement.upMeters,
        anchorFacingDegrees: placement.facingDegrees,
        offlineSceneBase64: placement.offlineScene == null
            ? null
            : base64Encode(placement.offlineScene!),
        offlineVisualReferencePngBase64:
            base64Encode(placement.offlineReferencePng!),
        offlineVisualReferenceWidthMeters: placement.offlineReferenceWidthMeters,
        offlineVisualStartOffsetX: placement.offlineStartOffsetX,
        offlineVisualStartOffsetY: placement.offlineStartOffsetY,
        offlineVisualStartOffsetZ: placement.offlineStartOffsetZ,
        offlineVisualStartForwardX: placement.offlineStartForwardX,
        offlineVisualStartForwardY: placement.offlineStartForwardY,
        offlineVisualStartForwardZ: placement.offlineStartForwardZ,
        offlineExtraReferenceJson: placement.offlineExtraReferenceJson,
        ));
      });
      stored = true;
      message = '$label saved with its guide photo.';
    } catch (error) {
      message = 'COULD NOT OPEN/SAVE VIRTUAL QR: $error. '
          'The existing route remains unchanged.';
    } finally {
      if (mounted) {
        // QR placement suppresses regular mapping pose events. The cached
        // pose at overlay close may be stale; do not restart from it.
        setState(() {
          _busy = false;
          _paused = true;
          _resumeAfterPoseNanos = _pose.timestampNanos;
          _recoverySamples = 0;
          _restartEmptyStartAfterEntrance = !stored && emptyStart;
          _emptyStartRecoveryPose = null;
          _automaticRecoveryPending = !wasPaused && !_restartEmptyStartAfterEntrance;
          // Real routes continue using the existing proximity-checked recovery.
          _trackingInterrupted = true;
          _message = _restartEmptyStartAfterEntrance
              ? 'Entrance not saved. Hold steady; the empty path will restart here.'
              : '$message Return to the last mapped point to resume safely.';
        });
        if (stored) _autoSaveDraft(force: true);
      }
    }
  }

  Future<void> _markLandmark() async {
    if (!_recording || _paused || _trackingInterrupted ||
        _points.isEmpty || _busy) return;
    final point = _points.last;
    final index = _points.length - 1;
    final wasPaused = _paused;
    setState(() {
      _paused = true;
      _automaticRecoveryPending = false;
    });
    final chosen = await showDialog<MappingLandmarkInput>(
      context: context,
      builder: (_) => const MappingLandmarkDialog(),
    );
    if (!mounted || !_recording) return;
    // Pin to the measured position where the mapper was paused.
    setState(() {
      if (chosen != null) {
        final id = 'v11_${chosen.type}_${DateTime.now().microsecondsSinceEpoch}';
        _markers.add(MappingMarker(
          id: id,
          label: chosen.label,
          type: chosen.type,
          floor: _floor,
          xMeters: point.xMeters,
          yMeters: point.yMeters,
          upMeters: point.upMeters,
          pointIndex: index,
        ));
      }
      final safelyNearby = _pose.isTracking && !_trackingInterrupted &&
          _distance(point, _pointFrom(_pose)) <= 0.8;
      if (!wasPaused && safelyNearby) {
        _paused = false;
        _message = chosen == null
            ? 'Marker canceled. Continuing the same 3D recording.'
            : '${chosen.label} pinned to measured XYZ. Recording resumed.';
      } else {
        _paused = true;
        _message = chosen == null
            ? 'Marker canceled. Resume at the last trusted point.'
            : '${chosen.label} pinned. Return near the last recorded '
                'point and RESUME before walking farther.';
      }
    });
    if (chosen != null) _autoSaveDraft(force: true);
  }

  void _undoLastFloor() {
    if (!_recording || _markers.isEmpty) return;
    final last = _markers.last;
    if (last.type != 'floor_level') return;
    setState(() {
      _markers.removeLast();
      _floor = _markers.where((m) => m.type == 'floor_level').isEmpty
          ? _startFloor
          : _markers.last.floor;
      _message = 'Last floor label removed. Recorded XYZ samples unchanged.';
    });
    _autoSaveDraft(force: true);
  }

  Future<void> _previewInAr() async {
    if (!_recording || _trackingInterrupted ||
        _points.length < 3 || _busy) {
      return;
    }
    // Opening the native live preview automatically pauses the recording:
    // the user never needs to perform a separate pause step.
    final wasPaused = _paused;
    setState(() {
      _busy = true;
      _paused = true;
      _automaticRecoveryPending = false;
    });
    try {
      final simplified = const MappingPathSimplifier().simplify(
        points: _points,
        markers: _markers,
        toleranceMeters: 0.13,
      );
      final preview = Continuous3DTrace.toLivePreviewPoints(
        points: simplified.points,
        markers: simplified.markers,
        segmentStarts: simplified.segmentStarts,
      );
      final status = await _ar.previewContinuous3dTrace(preview);
      if (!mounted) return;
      setState(() {
        if (status != 'PREVIEW_STARTED') _paused = wasPaused;
        _message = status == 'PREVIEW_STARTED'
            ? '3D TRACE PREVIEW: look around and back toward the stairs. '
              'BACK TO MAPPER preserves the ARCore session; resume or save next.'
            : 'Could not preview in AR: $status';
      });
    } catch (error) {
      if (mounted) setState(() {
        _paused = wasPaused;
        _message = '3D preview error: $error';
      });
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _saveAndStop() async {
    if (!_recording || _busy) return;
    final wasPaused = _paused;
    setState(() {
      _busy = true;
      _paused = true;
    });
    try {
      // A route is not a meaningful user destination until its last trusted
      // sample is named. The user is asked ONCE at the end, never repeatedly
      // during a walk or before placing virtual QR checkpoints.
      final terminalIndex = _points.length - 1;
      final alreadyNamed = _markers.any((marker) =>
          marker.type == 'destination' && marker.pointIndex == terminalIndex);
      final defaultName = _trackingInterrupted
          ? 'Last trusted point - ${_floorName(_floor)}'
          : 'Route End - ${_floorName(_floor)}';
      String finishName = defaultName;
      if (!alreadyNamed) {
        final chosen = await showDialog<String>(
          context: context,
          builder: (dialogContext) {
            var name = defaultName;
            return AlertDialog(
              title: const Text('Finish at this mapped location?'),
              content: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    _trackingInterrupted
                        ? 'Tracking was interrupted. The endpoint will be '
                          'the LAST TRUSTED measured point, not the phone\'s '
                          'uncertain current position.'
                        : 'This final measured XYZ point becomes a selectable '
                          'destination and future connection endpoint.',
                  ),
                  const SizedBox(height: 12),
                  TextFormField(
                    initialValue: defaultName,
                    autofocus: true,
                    maxLength: 80,
                    decoration: const InputDecoration(
                      labelText: 'Name this finish / location',
                      helperText: 'A blank name uses the suggested default.',
                    ),
                    onChanged: (value) => name = value,
                  ),
                  const Text(
                    'All corridor/stair samples are kept for accurate routing '
                    'and later joining. Nothing is deleted.',
                    style: TextStyle(color: Colors.white60, fontSize: 12),
                  ),
                ],
              ),
              actions: [
                TextButton(
                  onPressed: () => Navigator.of(dialogContext).pop(),
                  child: const Text('Keep recording'),
                ),
                FilledButton(
                  onPressed: () => Navigator.of(dialogContext).pop(name.trim()),
                  child: const Text('END & SAVE'),
                ),
              ],
            );
          },
        );
        if (!mounted || !_recording) return;
        if (chosen == null) {
          setState(() => _paused = wasPaused);
          return;
        }
        if (chosen.length >= 2 && chosen.length <= 80) {
          finishName = chosen;
        }
      }

      // A background draft must finish writing BEFORE the final recording
      // overwrites the same file ID. Never save stale points over the final.
      await _pendingDraftSave;
      final withEndpoint = const RouteEndpointPolicy().withFinishDestination(
        points: _points,
        markers: _markers,
        floor: _floor,
        label: finishName,
        id: 'v16_end_${_recordingId ?? DateTime.now().microsecondsSinceEpoch}',
      );
      final simplified = const MappingPathSimplifier().simplify(
        points: _points,
        markers: withEndpoint,
        toleranceMeters: 0.10,
      );
      final analysis = Continuous3DTrace.analyze(
        points: simplified.points,
        markers: simplified.markers,
        segmentStarts: simplified.segmentStarts,
        startFloor: _startFloor,
      );
      if (analysis.pathMeters < 2.0) {
        throw StateError('Walk at least 2 metres of actual 3D route.');
      }
      final session = _sessionSnapshot(
        points: simplified.points,
        markers: simplified.markers,
        isDraft: false,
        rawPointCount: _points.length,
      );
      await _storage.save(session);
      if (_arStarted) await _ar.stop();
      if (!mounted) return;
      setState(() {
        _arStarted = false;
        _recording = false;
        _starting = false;
        _paused = false;
        _automaticRecoveryPending = false;
        _trackingInterrupted = false;
        _finishedSession = session;
        _message = 'Saved offline. '
            '${analysis.pathMeters.toStringAsFixed(1)} m path, '
            '${analysis.netHeightMeters.toStringAsFixed(1)} m height delta, '
            '${analysis.visitedFloors.length} labeled floor(s). '
            'Review, edit or connect this recording, or start a new path.';
      });
    } catch (error) {
      if (mounted) setState(() {
        _paused = wasPaused;
        _message = 'Cannot save 3D route: $error';
      });
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  /// A new path is a new ARCore session and a new recording ID. Never
  /// connect a paused route to a distant entrance by inventing a line.
  Future<void> _startAnotherPath() async {
    if (_busy || _arStarted || _recording || _starting) return;
    final levels = <int>{
      ...widget.venue.floors, _floor,
      for (var f = -3; f <= 10; f++) if (f != 0) f,
    }.where((f) => f != 0).toList()..sort();
    var selected = _floor == 0 ? 1 : _floor;
    final floor = await showDialog<int>(
      context: context,
      builder: (ctx) => StatefulBuilder(builder: (ctx, update) => AlertDialog(
        title: const Text('Start a separate path'),
        content: Column(mainAxisSize: MainAxisSize.min, children: [
          const Text('Walk to the new starting location first. This creates a fresh recording; the previous path remains saved.'),
          DropdownButton<int>(
            isExpanded: true, value: selected,
            items: [for (final level in levels)
              DropdownMenuItem(value: level, child: Text(_floorName(level)))],
            onChanged: (value) {
              if (value != null) update(() => selected = value);
            },
          ),
        ]),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx), child: const Text('Cancel')),
          FilledButton(onPressed: () => Navigator.pop(ctx, selected),
            child: const Text('Start new path')),
        ],
      )),
    );
    if (!mounted || floor == null) return;
    _startFloor = floor;
    await _startRecording();
  }

  Future<void> _reviewFinishedPath() async {
    final session = _finishedSession;
    if (session == null || _busy || _arStarted) return;
    await Navigator.of(context).push<bool>(MaterialPageRoute<bool>(
      builder: (_) => MappingReviewScreen(session: session, currentVenue: widget.venue),
    ));
  }

  Future<void> _confirmDiscard() async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('Discard this recording?'),
        content: const Text('Only the current unfinished recording is removed. Saved paths stay intact.'),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx, false), child: const Text('Keep recording')),
          TextButton(onPressed: () => Navigator.pop(ctx, true), child: const Text('Discard')),
        ],
      ),
    );
    if (mounted && confirmed == true) await _discard();
  }

  Future<void> _discard() async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      await _pendingDraftSave;
      if (_arStarted) await _ar.stop();
      final id = _recordingId;
      if (id != null && _draftSavedPoints > 0) {
        // Explicit discard should remove the last offline draft too.
        await _storage.delete(id);
      }
      if (!mounted) return;
      setState(() {
        _arStarted = false;
        _starting = false;
        _recording = false;
        _paused = false;
        _trackingInterrupted = false;
        _automaticRecoveryPending = false;
        _points.clear();
        _markers.clear();
        _message = '3D recording discarded. Existing venue unchanged.';
      });
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final height = _points.isEmpty ? 0.0
        : _points.last.upMeters - _points.first.upMeters;
    final summary = _points.length >= 2
        ? Continuous3DTrace.analyze(
            points: _points, markers: _markers, startFloor: _startFloor,
          )
        : null;
    final loopMarkers = _markers.where(
      (m) => m.type == LoopClosureDiagnostics.markerType,
    ).toList();
    final latestLoopCheck = loopMarkers.isEmpty ? null
        : LoopClosureDiagnostics.measure(
            points: _points, pointIndex: loopMarkers.last.pointIndex,
          );
    final status = _restartEmptyStartAfterEntrance ? 'Getting ready'
        : _trackingInterrupted ? 'Tracking uncertain'
        : _paused ? 'Paused' : _recording ? 'Recording'
        : _starting ? 'Starting camera' : _finishedSession != null ? 'Saved' : 'Ready';
    final canMark = _recording && !_busy && !_paused && !_trackingInterrupted;
    final saved = _finishedSession;
    return Scaffold(
      appBar: AppBar(
        title: const Text('Record path'),
        actions: [
          if (_recording)
            PopupMenuButton<String>(
              enabled: !_busy,
              onSelected: (action) {
                switch (action) {
                  case 'preview': unawaited(_previewInAr()); break;
                  case 'loop': _markLoopClosure(); break;
                  case 'undoFloor': _undoLastFloor(); break;
                  case 'discard': unawaited(_confirmDiscard()); break;
                }
              },
              itemBuilder: (_) => [
                PopupMenuItem(value: 'preview',
                  enabled: !_trackingInterrupted && _points.length >= 3,
                  child: const Text('Preview path in AR')),
                PopupMenuItem(value: 'loop',
                  enabled: canMark && (summary?.pathMeters ?? 0) >= 10,
                  child: const Text('Check drift at original start')),
                PopupMenuItem(value: 'undoFloor',
                  enabled: _markers.isNotEmpty && _markers.last.type == 'floor_level',
                  child: const Text('Undo last floor label')),
                const PopupMenuItem(value: 'discard', child: Text('Discard unfinished path')),
              ],
            ),
        ],
      ),
      body: ListView(
        padding: const EdgeInsets.fromLTRB(18, 8, 18, 24),
        children: [
          Card(child: Padding(
            padding: const EdgeInsets.all(16),
            child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
              Row(children: [
                Expanded(child: Text(_floorName(_floor),
                    style: const TextStyle(fontSize: 20, fontWeight: FontWeight.w800))),
                Text(status, style: TextStyle(
                  color: _trackingInterrupted ? const Color(0xFFFFC978)
                      : _recording && !_paused ? _green : _blue,
                  fontWeight: FontWeight.w700)),
                if (_recording)
                  PopupMenuButton<bool>(
                    tooltip: 'Change floor at landing',
                    enabled: canMark,
                    icon: const Icon(Icons.layers_rounded),
                    onSelected: (upstairs) => _markFloor(upstairs: upstairs),
                    itemBuilder: (_) => const [
                      PopupMenuItem(value: true, child: Text('Reached upper floor')),
                      PopupMenuItem(value: false, child: Text('Reached lower floor')),
                    ],
                  ),
              ]),
              const SizedBox(height: 8),
              Text('${(summary?.pathMeters ?? 0).toStringAsFixed(1)} m recorded',
                style: const TextStyle(fontSize: 26, fontWeight: FontWeight.w900)),
              Text('${_markers.where((m) => m.type == 'destination').length} locations · '
                  '${_markers.where((m) => m.type == 'anchor').length} entrances'),
              const SizedBox(height: 8),
              Text(_message, style: const TextStyle(height: 1.4)),
              if (_recording && _draftError != null)
                Text('Safety backup error: $_draftError',
                  style: const TextStyle(color: Color(0xFFFFC978))),
            ]),
          )),
          const SizedBox(height: 12),
          if (_starting) ...[
            const LinearProgressIndicator(),
            TextButton(onPressed: _busy ? null : _confirmDiscard,
              child: const Text('Cancel')),
          ] else if (_recording) ...[
            FilledButton.tonalIcon(
              onPressed: canMark ? _markLandmark : null,
              icon: const Icon(Icons.add_location_alt_rounded),
              label: const Text('Add location'),
            ),
            const SizedBox(height: 8),
            FilledButton.tonalIcon(
              onPressed: _busy || _trackingInterrupted ? null : _placeOfflineCheckpoint,
              icon: const Icon(Icons.qr_code_2_rounded),
              label: const Text('Add entrance'),
            ),
            const Text('Add one along your route to use it as a checkpoint.',
                textAlign: TextAlign.center, style: TextStyle(fontSize: 12)),
            const SizedBox(height: 12),
            Row(children: [
              Expanded(child: OutlinedButton.icon(
                onPressed: _busy || _trackingInterrupted ? null : _togglePause,
                icon: Icon(_paused ? Icons.play_arrow_rounded : Icons.pause_rounded),
                label: Text(_paused ? 'Resume' : 'Pause'),
              )),
              const SizedBox(width: 8),
              Expanded(child: FilledButton.icon(
                onPressed: _busy || _points.length < 2 ? null : _saveAndStop,
                icon: const Icon(Icons.stop_rounded),
                label: const Text('Finish & save'),
              )),
            ]),
            const SizedBox(height: 8),
            Text(_trackingInterrupted
              ? (_restartEmptyStartAfterEntrance
                  ? 'Hold steady. No route has been lost.'
                  : 'Finish saves only the last trusted path.')
              : _paused
                ? 'Resume only near the last point, or finish and start a separate path.'
                : 'Use the floor menu at stair landings. Finish whenever this section is complete.',
              style: const TextStyle(color: Colors.white60, fontSize: 12)),
          ] else if (saved != null) ...[
            FilledButton.icon(onPressed: _busy ? null : _reviewFinishedPath,
              icon: const Icon(Icons.folder_open_rounded),
              label: const Text('Review saved path')),
            const SizedBox(height: 8),
            OutlinedButton.icon(onPressed: _busy ? null : _startAnotherPath,
              icon: const Icon(Icons.add_road_rounded),
              label: const Text('Start new path')),
            TextButton(onPressed: _busy ? null : () => Navigator.pop(context),
              child: const Text('Back to campus')),
          ] else ...[
            FilledButton.icon(onPressed: _busy ? null : _startRecording,
              icon: const Icon(Icons.play_arrow_rounded),
              label: const Text('Start recording')),
          ],
          if (_busy) const LinearProgressIndicator(),
          const SizedBox(height: 12),
          ExpansionTile(
            title: const Text('Tracking details'),
            children: [
              Wrap(spacing: 8, runSpacing: 8, children: [
                _metric('HEIGHT DELTA', '${height.toStringAsFixed(1)} m'),
                _metric('SAMPLES', '${_points.length}'),
                _metric('TRACKING PAUSES', '$_trackingInterruptions'),
                _metric('POSE JUMPS REJECTED', '$_rejectedJumps'),
                _metric('AR YAW (REL.)', '${_relativeYawDegrees.toStringAsFixed(0)}°'),
                if (latestLoopCheck != null) _metric('LAST LOOP GAP',
                    '${latestLoopCheck.discrepancyMeters.toStringAsFixed(2)} m'),
                _metric('SAFETY COPY', '$_draftSavedPoints points'),
              ]),
              const SizedBox(height: 12),
              SizedBox(height: 160, child: CustomPaint(
                painter: _ElevationProfile(points: List.unmodifiable(_points),
                  floorMarkers: List.unmodifiable(_markers)),
                child: const SizedBox.expand(),
              )),
              const Text('Loop checks report a gap, not a correction. Only check at the original physical start.',
                style: TextStyle(color: Colors.white60, fontSize: 12)),
            ],
          ),
        ],
      ),
    );
  }

  Widget _metric(String label, String value) => Container(
        padding: const EdgeInsets.symmetric(horizontal: 13, vertical: 11),
        decoration: BoxDecoration(
          color: const Color(0xFF131D31),
          borderRadius: BorderRadius.circular(12),
        ),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(label, style: const TextStyle(
              color: Colors.white54, fontSize: 10,
            )),
            const SizedBox(height: 4),
            Text(value, style: const TextStyle(
              fontWeight: FontWeight.w800, fontSize: 14,
            )),
          ],
        ),
      );
}

/// A real side-elevation profile: X = accumulated 3D path length,
/// Y = relative ARCore height. No invented stairs or per-floor offsets.
class _ElevationProfile extends CustomPainter {
  const _ElevationProfile({
    required this.points,
    required this.floorMarkers,
  });

  final List<MappingPoint> points;
  final List<MappingMarker> floorMarkers;

  @override
  void paint(Canvas canvas, Size size) {
    const pad = 17.0;
    final grid = Paint()
      ..color = const Color(0x224D6E91)
      ..strokeWidth = 1;
    for (var i = 0; i <= 4; i++) {
      final y = pad + i * (size.height - 2 * pad) / 4;
      canvas.drawLine(Offset(pad, y),
          Offset(size.width - pad, y), grid);
    }
    if (points.length < 2) return;

    final cumulative = <double>[0];
    var minH = points.first.upMeters;
    var maxH = points.first.upMeters;
    for (var i = 1; i < points.length; i++) {
      final a = points[i - 1];
      final b = points[i];
      final dx = b.xMeters - a.xMeters;
      final dy = b.yMeters - a.yMeters;
      final dz = b.upMeters - a.upMeters;
      cumulative.add(cumulative.last + math.sqrt(
          dx * dx + dy * dy + dz * dz));
      minH = math.min(minH, b.upMeters);
      maxH = math.max(maxH, b.upMeters);
    }
    final spanX = math.max(1.0, cumulative.last);
    final spanY = math.max(0.5, maxH - minH);
    Offset project(int i) => Offset(
      pad + cumulative[i] / spanX * (size.width - 2 * pad),
      size.height - pad -
          (points[i].upMeters - minH) / spanY * (size.height - 2 * pad),
    );
    final path = Path();
    final start = project(0);
    path.moveTo(start.dx, start.dy);
    for (var i = 1; i < points.length; i++) {
      final p = project(i);
      path.lineTo(p.dx, p.dy);
    }
    canvas.drawPath(
      path,
      Paint()
        ..color = const Color(0xFF66B7FF)
        ..strokeWidth = 3
        ..style = PaintingStyle.stroke
        ..strokeCap = StrokeCap.round
        ..strokeJoin = StrokeJoin.round,
    );
    canvas.drawCircle(start, 5,
        Paint()..color = const Color(0xFF3DDC97));
    canvas.drawCircle(project(points.length - 1), 5,
        Paint()..color = const Color(0xFFFFC978));
    for (final marker in floorMarkers) {
      if (marker.type != 'floor_level' ||
          marker.pointIndex < 0 ||
          marker.pointIndex >= points.length) continue;
      final p = project(marker.pointIndex);
      canvas.drawCircle(p, 7,
          Paint()..color = const Color(0xFFBC9BFF));
    }
  }

  @override
  bool shouldRepaint(_ElevationProfile oldDelegate) => true;
}
