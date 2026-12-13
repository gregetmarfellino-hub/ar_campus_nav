import 'package:flutter/material.dart';

import '../models/mapping_session.dart';
import '../services/mapping_storage.dart';
import '../services/venue_project_bundle.dart';
import '../services/venue_project_transfer.dart';
import '../models/venue.dart';
import '../services/venue_mapping_service.dart';
import '../services/continuous_3d_trace.dart';
import '../services/loop_closure_diagnostics.dart';
import '../services/venue_override_storage.dart';
import '../services/venue_3d_graph_service.dart';
import '../services/section_alignment_service.dart';
import '../widgets/mapping_session_map.dart';
import 'recording_editor_3d_screen.dart';
import 'find_me_screen.dart';

class MappingReviewScreen extends StatefulWidget {
  const MappingReviewScreen({
    super.key,
    required this.session,
    required this.currentVenue,
  });

  final MappingSession session;
  final Venue currentVenue;

  @override
  State<MappingReviewScreen> createState() => _MappingReviewScreenState();
}

class _MappingReviewScreenState extends State<MappingReviewScreen> {
  final VenueMappingService _mappingService = const VenueMappingService();
  final VenueOverrideStorage _overrideStorage = const VenueOverrideStorage();

  VenueOverrideDocument? _document;
  bool _loading = true;
  bool _busy = false;

  @override
  void initState() {
    super.initState();
    _loadOverride();
  }

  Future<void> _loadOverride() async {
    final document = await _overrideStorage.load(widget.currentVenue.id);
    if (!mounted) return;
    setState(() {
      _document = document;
      _loading = false;
    });
  }

  Future<void> _editRecording() async {
    final edited = await Navigator.of(context).push<bool>(
      MaterialPageRoute<bool>(builder: (_) => RecordingEditor3DScreen(
        session: widget.session, venue: widget.currentVenue,
      )),
    );
    if (!mounted || edited != true) return;
    ScaffoldMessenger.of(context).showSnackBar(const SnackBar(
      content: Text('Edited copy saved. Open the newest recording to publish it.'),
    ));
    Navigator.of(context).pop(true);
  }

  Future<void> _shareProject() async {
    if (_busy || _loading) return;
    setState(() => _busy = true);
    try {
      final document = await _overrideStorage.load(widget.currentVenue.id) ??
          VenueOverrideDocument(venue: widget.currentVenue,
              coordinateSpace: 'sample', appliedSessionIds: const [],
              updatedAt: DateTime.now());
      final recordings = (await const MappingStorage().listSessions())
          .where((session) => session.venueId == widget.currentVenue.id).toList();
      final bundle = VenueProjectBundle(document: document, recordings: recordings);
      await const VenueProjectTransfer().shareFile(
        name: bundle.suggestedFileName, content: bundle.encode(),
      );
    } catch (error) {
      if (mounted) ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text('Could not share project: $error')),
      );
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _testWalk() async {
    if (_busy || _loading) return;
    try {
      final walk = const Venue3DGraphService().build(
          template: widget.currentVenue, session: widget.session);
      await Navigator.push<void>(context, MaterialPageRoute(
          builder: (_) => FindMeScreen(venue: walk, testWalk: true)));
    } on StateError catch (e) {
      if (mounted) ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text(e.message)));
    }
  }

  Future<void> _alignAndAddSection() async {
    final current = _document;
    if (_busy || current == null || !current.isContinuous3D ||
        current.appliedSessionIds.contains(widget.session.id)) return;
    setState(() => _busy = true);
    try {
      final section = const Venue3DGraphService().build(
          template: current.venue, session: widget.session);
      final result = const SectionAlignmentService().align(current.venue, section);
      if (!mounted) return;
      final confirmed = await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          title: const Text('Check shared physical junctions'),
          content: SingleChildScrollView(child: Text(
            'Matched: ${result.sharedNames.join(', ')}\n\n'
            'Maximum alignment residual: ${result.maxErrorMeters.toStringAsFixed(2)} m.\n\n'
            'Confirm these are the SAME real physical points in both walks, '
            'not merely similar names. This experimental merge preserves '
            'both recordings and backs up the active graph. Routes using '
            'the new joins are MAP PREVIEW ONLY until field validation.',
          )),
          actions: [
            TextButton(onPressed: () => Navigator.pop(ctx, false),
                child: const Text('Cancel')),
            FilledButton(onPressed: () => Navigator.pop(ctx, true),
                child: const Text('Add aligned section')),
          ],
        ),
      ) ?? false;
      if (!mounted || !confirmed) return;
      await _overrideStorage.saveGraphBackup(current);
      await _overrideStorage.save(VenueOverrideDocument(
        venue: result.venue,
        coordinateSpace: 'world_xyz_3d',
        appliedSessionIds: [...current.appliedSessionIds, widget.session.id],
        updatedAt: DateTime.now(),
      ));
      if (!mounted) return;
      Navigator.pop(context, true);
    } catch (error) {
      if (mounted) ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(duration: const Duration(seconds: 8),
          content: Text(error is StateError ? error.message : 'Could not connect these walks. $error')),
      );
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _publishContinuous3D() async {
    final session = widget.session;
    if (!session.isContinuous3D || session.isDraft3D || _busy) return;
    final already = _document?.isContinuous3D == true &&
        _document!.appliedSessionIds.contains(session.id);
    if (already) return;
    final accepted = await showDialog<bool>(
          context: context,
          builder: (ctx) => AlertDialog(
            title: const Text('Use this walk as the active map?'),
            content: const Text(
              'Home will use this walk and all its entrances. The current '
              'map will be backed up and your recordings will stay saved. '
              'Use Test this walk if you only want to try it.',
            ),
            actions: [
              TextButton(
                onPressed: () => Navigator.pop(ctx, false),
                child: const Text('Cancel'),
              ),
              FilledButton(
                onPressed: () => Navigator.pop(ctx, true),
                child: const Text('Use this walk'),
              ),
            ],
          ),
        ) ??
        false;
    if (!accepted || !mounted) return;
    setState(() => _busy = true);
    try {
      final venue = const Venue3DGraphService().build(
        template: widget.currentVenue,
        session: session,
      );
      final current = _document ??
          VenueOverrideDocument(
            venue: widget.currentVenue,
            coordinateSpace: 'sample',
            appliedSessionIds: const [],
            updatedAt: DateTime.now(),
          );
      // Do not destroy the previous graph when the new recording is published.
      await _overrideStorage.saveGraphBackup(current);
      await _overrideStorage.save(VenueOverrideDocument(
        venue: venue,
        coordinateSpace: 'world_xyz_3d',
        appliedSessionIds: [session.id],
        updatedAt: DateTime.now(),
      ));
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(
          content: Text(
            '3D campus graph published! The active map now contains '
            'your measured rooms, QR landmarks, stairs and XYZ heights.',
          ),
        ),
      );
      Navigator.of(context).pop(true);
    } catch (error) {
      if (!mounted) return;
      setState(() => _busy = false);
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text('Could not publish 3D graph: $error')),
      );
    }
  }

  Future<void> _apply() async {
    final confirmed = await showDialog<bool>(
          context: context,
          builder: (context) => AlertDialog(
            title: Text('Replace Floor ${widget.session.floor}?'),
            content: const Text(
              'This recording will become the active geometry for this floor. '
              'Other floors are preserved. You can restore the bundled sample '
              'from Saved Mappings if needed.',
            ),
            actions: [
              TextButton(
                onPressed: () => Navigator.pop(context, false),
                child: const Text('Cancel'),
              ),
              FilledButton(
                onPressed: () => Navigator.pop(context, true),
                child: const Text('Apply recording'),
              ),
            ],
          ),
        ) ??
        false;

    if (!confirmed || !mounted) return;

    setState(() => _busy = true);

    try {
      final venue = _mappingService.applySession(
        venue: widget.currentVenue,
        session: widget.session,
      );

      final document = VenueOverrideDocument(
        venue: venue,
        coordinateSpace: 'world_meters',
        appliedSessionIds: <String>[widget.session.id],
        updatedAt: DateTime.now(),
      );

      await _overrideStorage.save(document);
      if (!mounted) return;

      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(
          content: Text('Recording applied to the venue.'),
        ),
      );
      Navigator.of(context).pop(true);
    } catch (error) {
      if (!mounted) return;
      setState(() => _busy = false);
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text('Could not apply recording: $error')),
      );
    }
  }

  Future<void> _merge() async {
    final currentDocument = _document;
    if (currentDocument == null || !currentDocument.usesRecordedMeters) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(
          content: Text(
            'Apply one recording first. Merge needs an existing recorded venue.',
          ),
        ),
      );
      return;
    }

    if (currentDocument.appliedSessionIds.contains(widget.session.id)) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(
          content: Text('This recording is already part of the active venue.'),
        ),
      );
      return;
    }

    setState(() => _busy = true);

    try {
      final venue = _mappingService.mergeSession(
        venue: currentDocument.venue,
        session: widget.session,
      );

      final document = VenueOverrideDocument(
        venue: venue,
        coordinateSpace: 'world_meters',
        appliedSessionIds: <String>[
          ...currentDocument.appliedSessionIds,
          widget.session.id,
        ],
        updatedAt: DateTime.now(),
      );

      await _overrideStorage.save(document);
      if (!mounted) return;

      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('Recording merged into the venue.')),
      );
      Navigator.of(context).pop(true);
    } catch (error) {
      if (!mounted) return;
      setState(() => _busy = false);
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text('Could not merge recording: $error')),
      );
    }
  }

  String _dateLabel(DateTime value) {
    final y = value.year.toString().padLeft(4, '0');
    final m = value.month.toString().padLeft(2, '0');
    final d = value.day.toString().padLeft(2, '0');
    final hh = value.hour.toString().padLeft(2, '0');
    final mm = value.minute.toString().padLeft(2, '0');
    return '$y-$m-$d  $hh:$mm';
  }

  @override
  Widget build(BuildContext context) {
    final session = widget.session;
    final trace = session.isContinuous3D
        ? Continuous3DTrace.analyze(
            points: session.points,
            markers: session.markers,
            segmentStarts: session.segmentStarts,
            startFloor: session.floor,
          )
        : null;
    final loopChecks = LoopClosureDiagnostics.fromSession(session);
    final spatialAlignmentReady =
        session.isSpatial &&
        _document != null &&
        _mappingService.hasSpatialAlignment(
          venue: _document!.venue,
          session: session,
        );
    final canMerge =
        !_loading &&
        _document != null &&
        _document!.usesRecordedMeters &&
        (!session.isSpatial || spatialAlignmentReady);
    final alreadyApplied =
        _document?.appliedSessionIds.contains(session.id) ?? false;

    final hasMap = _document?.isContinuous3D == true;
    final publishOrConnect = hasMap ? _alignAndAddSection : _publishContinuous3D;
    final savedViews = session.markers.where((m) =>
        m.type == 'anchor' && m.offlineSceneBase64 != null).length;
    final matches = SectionAlignmentService.sharedJoinNames(
        _document?.venue.destinations.map((d) => d.name) ?? const <String>[],
        session.markers.where((m) => m.type == 'destination' ||
            m.type == 'stairs' || m.type == 'elevator').map((m) => m.label));
    final missingLanding = trace != null && !trace.hasLabeledTransition &&
        trace.netHeightMeters.abs() >= 1.8;

    return Scaffold(
      appBar: AppBar(
        title: const Text(
          'Review Mapping',
          style: TextStyle(fontWeight: FontWeight.w900),
        ),
      ),
      body: ListView(
        padding: const EdgeInsets.fromLTRB(18, 8, 18, 32),
        children: [
          if (session.isContinuous3D && !session.isDraft3D) ...[
            Text(alreadyApplied ? 'In active campus map' : 'Saved path · not yet added to map',
              style: const TextStyle(fontWeight: FontWeight.w700)),
            const SizedBox(height: 10),
            if (missingLanding)
              const Padding(padding: EdgeInsets.only(bottom: 10), child: Text(
                'Height changed during this walk. If you used stairs, open Edit path '
                'and mark the landing on a copy.', style: TextStyle(color: Color(0xFFFFC978)))),
            if (savedViews > 0) ...[
              FilledButton.icon(
                onPressed: _busy || _loading ? null : _testWalk,
                icon: const Icon(Icons.my_location_rounded),
                label: const Text('Test this walk'),
              ),
              Text('Find Me can search $savedViews saved ${savedViews == 1 ? "view" : "views"}. '
                  'Your active map stays unchanged.', style: const TextStyle(fontSize: 12)),
              const SizedBox(height: 8),
            ],
            if (!alreadyApplied && !_loading)
              OutlinedButton.icon(
                onPressed: _busy ? null : hasMap ? _publishContinuous3D : publishOrConnect,
                icon: const Icon(Icons.map_rounded),
                label: Text(hasMap ? 'Use this walk as active map' : 'Use as first campus path'),
              ),
            Row(children: [
              Expanded(child: OutlinedButton.icon(
                onPressed: _busy || _loading || session.points.length < 2 ||
                    session.effectiveSegmentStarts.length != 1 ? null : _editRecording,
                icon: const Icon(Icons.edit_rounded), label: const Text('Edit path'),
              )),
              const SizedBox(width: 8),
              Expanded(child: OutlinedButton.icon(
                onPressed: _busy || _loading ? null : _shareProject,
                icon: const Icon(Icons.share_rounded), label: const Text('Share project'),
              )),
            ]),
            if (!alreadyApplied)
              const Text('Share project includes the active map and saved walks. '
                  'To open this walk on Home, make it active first.',
                  style: TextStyle(fontSize: 12, color: Colors.white60)),
            if (hasMap && !alreadyApplied)
              ExpansionTile(
                title: const Text('Combine separate recordings'),
                subtitle: Text('${matches.length} of 3 shared locations found'),
                children: [
                  const Text('Only use this to join two different walks. In Edit path, '
                      'tag the same three physical spots on both walks as destinations '
                      'named JOIN A, JOIN B and JOIN C. Spread them over at least 3 m. '
                      'Entrances on a single walk need no JOIN tags. Routes across '
                      'separate walks are for map preview only.'),
                  if (matches.isNotEmpty) Text('Shared locations · ${matches.join(", ")}'),
                  OutlinedButton.icon(
                    onPressed: _busy || _loading || matches.length < 3 ? null : publishOrConnect,
                    icon: const Icon(Icons.merge_rounded),
                    label: const Text('Connect to campus map'),
                  ),
                ],
              ),
            const SizedBox(height: 12),
          ],
          MappingSessionMap(session: session),
          const SizedBox(height: 16),
          Row(
            children: [
              Expanded(
                child: _Metric(
                  value: session.isSpatial
                      ? '${session.points.length}'
                      : '${session.points.length - 1}',
                  label: session.isSpatial ? 'Geometry pts' : 'Steps',
                ),
              ),
              Expanded(
                child: _Metric(
                  value: '${session.totalDistanceMeters.toStringAsFixed(1)} m',
                  label: 'Distance',
                ),
              ),
              Expanded(
                child: _Metric(
                  value: session.isContinuous3D
                      ? '${trace!.netHeightMeters.toStringAsFixed(1)} m'
                      : '${session.markers.length}',
                  label: session.isContinuous3D ? 'Height Δ' : 'Markers',
                ),
              ),
            ],
          ),
          const SizedBox(height: 12),
          if (session.segmentCount > 1) ...[
            Card(
              child: Padding(
                padding: const EdgeInsets.all(14),
                child: Text(
                  '${session.segmentCount} separate path sections recorded. '
                  'The preview deliberately leaves the gaps OPEN. '
                  'Apply this mapping first, then open Saved Mappings → '
                  'EDIT SAVED VENUE WAYPOINTS and use ALIGN SECTIONS '
                  'only at matching physical junctions. '
                  'Unconnected destinations will not route until linked.',
                ),
              ),
            ),
            const SizedBox(height: 12),
          ],
          const SizedBox(height: 6),
          _InfoCard(
            children: [
              _InfoRow(
                label: session.isContinuous3D ? 'Floor span' : 'Floor',
                value: session.isContinuous3D
                    ? trace!.visitedFloors.map((floor) =>
                        floor < 0 ? 'B${floor.abs()}' : 'F$floor').join(' → ')
                    : 'Floor ${session.floor}',
              ),
              _InfoRow(
                label: 'Separate sections',
                value: '${session.segmentCount}',
              ),
              _InfoRow(
                label: 'Geometry',
                value: session.isContinuous3D
                    ? 'V10 measured XYZ (one ARCore session)'
                    : session.isSpatial ? 'ARCore spatial' : 'Legacy step + compass',
              ),
              _InfoRow(
                label: 'Start anchor',
                value: session.startAnchorLabel ?? 'No anchor',
              ),
              _InfoRow(
                label: 'Created',
                value: _dateLabel(session.createdAt),
              ),
              _InfoRow(
                label: 'Origin heading',
                value: '${session.originHeadingDegrees.toStringAsFixed(0)}°',
              ),
              if (session.isSpatial)
                _InfoRow(
                  label: 'Mapping quality',
                  value: session.qualityLabel,
                ),
              if (session.isSpatial)
                _InfoRow(
                  label: 'Geometry reduction',
                  value: '${session.effectiveRawPointCount} raw → '
                      '${session.points.length} saved',
                ),
              if (session.isSpatial)
                _InfoRow(
                  label: 'Tracking pauses',
                  value: '${session.trackingInterruptions}',
                ),
              if (session.isSpatial)
                _InfoRow(
                  label: 'Pose jumps blocked',
                  value: '${session.rejectedPoseJumps}',
                ),
            ],
          ),
          if (loopChecks.isNotEmpty) ...[
            const SizedBox(height: 14),
            Card(
              child: Padding(
                padding: const EdgeInsets.all(14),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    const Text(
                      'RETURN-TO-START DRIFT CHECKS',
                      style: TextStyle(fontWeight: FontWeight.w800),
                    ),
                    const SizedBox(height: 6),
                    for (final check in loopChecks)
                      Text(
                        '${check.discrepancyMeters.toStringAsFixed(2)} m '
                        '3D separation after '
                        '${check.traveledMeters.toStringAsFixed(1)} m walked',
                      ),
                    const SizedBox(height: 6),
                    const Text(
                      'Operator-confirmed approximate loop discrepancy. '
                      'Phone placement and physical return errors are included. '
                      'No map points were shifted or automatically corrected.',
                      style: TextStyle(color: Colors.white60, fontSize: 12),
                    ),
                  ],
                ),
              ),
            ),
          ],
          const SizedBox(height: 18),
          const Text(
            'MARKERS',
            style: TextStyle(
              color: Colors.white54,
              fontSize: 11,
              fontWeight: FontWeight.w800,
              letterSpacing: 1.2,
            ),
          ),
          const SizedBox(height: 8),
          if (session.markers.isEmpty)
            const _EmptyMarkers()
          else
            for (final marker in session.markers)
              Card(
                margin: const EdgeInsets.only(bottom: 8),
                child: ListTile(
                  leading: Icon(_markerIcon(marker.type)),
                  title: Text(
                    marker.label,
                    style: const TextStyle(fontWeight: FontWeight.w700),
                  ),
                  subtitle: Text(
                    marker.referenceAnchorId == null
                        ? '${marker.type.toUpperCase()} · Floor ${marker.floor}'
                        : 'KNOWN ANCHOR · Floor ${marker.floor} · '
                            '${marker.referenceAnchorId}',
                  ),
                ),
              ),
          const SizedBox(height: 16),
          if (alreadyApplied)
            Container(
              padding: const EdgeInsets.all(12),
              decoration: BoxDecoration(
                color: const Color(0x143DDC97),
                borderRadius: BorderRadius.circular(14),
                border: Border.all(color: const Color(0x333DDC97)),
              ),
              child: const Row(
                children: [
                  Icon(Icons.check_circle_rounded, color: Color(0xFF3DDC97)),
                  SizedBox(width: 9),
                  Expanded(
                    child: Text(
                      'This session is already part of the active venue.',
                      style: TextStyle(color: Colors.white70),
                    ),
                  ),
                ],
              ),
            ),
          if (alreadyApplied) const SizedBox(height: 12),
          if (session.isContinuous3D) ...[
            if (session.isDraft3D)
              const Text('Unfinished safety copy. Not eligible to connect or publish.'),
          ] else ...[
          FilledButton.icon(
            onPressed: _busy ? null : _apply,
            icon: const Icon(Icons.layers_rounded),
            label: Text('APPLY TO FLOOR ${session.floor}'),
          ),
          const SizedBox(height: 10),
          OutlinedButton.icon(
            onPressed: _busy || !canMerge || alreadyApplied ? null : _merge,
            icon: const Icon(Icons.merge_rounded),
            label: const Text('MERGE INTO ACTIVE VENUE'),
          ),
          const SizedBox(height: 8),
          Text(
            session.isSpatial
                ? spatialAlignmentReady
                    ? 'Two known anchors are available. Merge will solve one '
                        'rigid rotation + translation and connect this route '
                        'into the existing venue graph.'
                    : 'Spatial merge needs two known anchors. Start from one '
                        'existing anchor, then mark another existing anchor '
                        'while recording using QR anchor → Reference existing.'
                : canMerge
                    ? 'Merge aligns this recording to its existing start QR '
                        'anchor and keeps the current venue geometry.'
                    : 'Apply one recording first. That establishes the real '
                        'meter-based coordinate frame used by later merges.',
            style: const TextStyle(
              color: Colors.white38,
              fontSize: 10,
              height: 1.4,
            ),
          ),
          ],
          if (_busy) ...[
            const SizedBox(height: 18),
            const Center(child: CircularProgressIndicator()),
          ],
        ],
      ),
    );
  }

  static IconData _markerIcon(String type) {
    return switch (type) {
      'destination' => Icons.flag_rounded,
      'stairs' => Icons.stairs_rounded,
      'floor_level' => Icons.layers_rounded,
      LoopClosureDiagnostics.markerType => Icons.analytics_outlined,
      'anchor' => Icons.qr_code_2_rounded,
      _ => Icons.add_location_alt_rounded,
    };
  }
}

class _Metric extends StatelessWidget {
  const _Metric({required this.value, required this.label});

  final String value;
  final String label;

  @override
  Widget build(BuildContext context) {
    return Column(
      children: [
        Text(
          value,
          style: const TextStyle(fontSize: 18, fontWeight: FontWeight.w900),
        ),
        const SizedBox(height: 2),
        Text(
          label,
          style: const TextStyle(color: Colors.white38, fontSize: 10),
        ),
      ],
    );
  }
}

class _InfoCard extends StatelessWidget {
  const _InfoCard({required this.children});

  final List<Widget> children;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.all(14),
      decoration: BoxDecoration(
        color: const Color(0xFF111A2E),
        borderRadius: BorderRadius.circular(18),
        border: Border.all(color: const Color(0x223B82F6)),
      ),
      child: Column(children: children),
    );
  }
}

class _InfoRow extends StatelessWidget {
  const _InfoRow({required this.label, required this.value});

  final String label;
  final String value;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 5),
      child: Row(
        children: [
          Expanded(
            child: Text(
              label,
              style: const TextStyle(color: Colors.white38, fontSize: 11),
            ),
          ),
          Expanded(
            child: Text(
              value,
              textAlign: TextAlign.right,
              style: const TextStyle(
                color: Colors.white70,
                fontSize: 11,
                fontWeight: FontWeight.w600,
              ),
            ),
          ),
        ],
      ),
    );
  }
}

class _EmptyMarkers extends StatelessWidget {
  const _EmptyMarkers();

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.all(14),
      decoration: BoxDecoration(
        color: const Color(0xFF111A2E),
        borderRadius: BorderRadius.circular(16),
      ),
      child: const Text(
        'No semantic markers were added to this recording.',
        style: TextStyle(color: Colors.white54, fontSize: 11),
      ),
    );
  }
}
