import 'package:flutter/material.dart';

import '../models/mapping_session.dart';
import '../models/venue.dart';
import '../services/mapping_storage.dart';
import '../services/recording_editor_3d.dart';
import '../services/floor_landing.dart';
import '../services/venue_3d_graph_service.dart';
import '../widgets/mapping_session_map.dart';

class RecordingEditor3DScreen extends StatefulWidget {
  const RecordingEditor3DScreen({
    super.key, required this.session, required this.venue,
  });
  final MappingSession session;
  final Venue venue;

  @override
  State<RecordingEditor3DScreen> createState() => _RecordingEditor3DScreenState();
}

class _RecordingEditor3DScreenState extends State<RecordingEditor3DScreen> {
  final _editor = const RecordingEditor3D();
  final _history = <MappingSession>[];
  late MappingSession _working;
  int _index = 0;
  bool _busy = false;

  @override
  void initState() {
    super.initState();
    _working = widget.session;
    _index = _working.points.length - 1;
  }

  void _change(MappingSession Function() action) {
    try {
      final next = action();
      setState(() {
        _history.add(_working);
        _working = next;
        _index = _index.clamp(0, _working.points.length - 1).toInt();
      });
    } catch (error) {
      _error(error);
    }
  }

  void _error(Object error) {
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(content: Text('$error')),
    );
  }

  Future<String?> _name(String title, String initial) async {
    var value = initial;
    return showDialog<String>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Text(title),
        content: TextFormField(
          initialValue: initial,
          autofocus: true,
          maxLength: 80,
          onChanged: (s) => value = s,
          decoration: const InputDecoration(labelText: 'Location name'),
        ),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx), child: const Text('Cancel')),
          FilledButton(onPressed: () => Navigator.pop(ctx, value),
              child: const Text('Confirm')),
        ],
      ),
    );
  }

  Future<bool> _confirm(String title, String detail) async =>
      await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          title: Text(title),
          content: Text(detail),
          actions: [
            TextButton(onPressed: () => Navigator.pop(ctx, false),
                child: const Text('Cancel')),
            FilledButton(onPressed: () => Navigator.pop(ctx, true),
                child: const Text('Confirm')),
          ],
        ),
      ) ?? false;

  Future<void> _rename(MappingMarker marker) async {
    final value = await _name('Rename location', marker.label);
    if (!mounted || value == null) return;
    _change(() => _editor.rename(_working, marker.id, value));
  }

  Future<void> _delete(MappingMarker marker) async {
    final ok = await _confirm('Remove location tag?', marker.type == 'anchor'
        ? 'This removes the visual entrance from the edited copy only. '
          'The measured path and original recording remain unchanged.'
        : 'The location tag is removed, not the corridor or staircase.');
    if (!mounted || !ok) return;
    _change(() => _editor.deleteMarker(_working, marker.id));
  }

  Future<void> _add() async {
    final index = _index;
    final name = await _name('Add destination at selected point', '');
    if (!mounted || name == null) return;
    _change(() => _editor.addDestination(_working, index, name,
        'edit_dest_${DateTime.now().microsecondsSinceEpoch}'));
  }

  Future<void> _trim() async {
    final index = _index;
    final removed = _working.markers.where((m) => m.pointIndex > index).length;
    final ok = await _confirm('Trim route after selected point?',
        'Remove ${_working.points.length - index - 1} saved points and '
        '$removed associated tags from this copy. The earlier measured '
        'geometry and original file are preserved. Use Undo if needed.');
    if (!mounted || !ok) return;
    _change(() => _editor.trimAfter(_working, index));
  }

  Future<void> _save() async {
    if (_busy || _history.isEmpty) return;
    setState(() => _busy = true);
    try {
      final now = DateTime.now();
      final copy = _editor.saveAsCopy(_working,
          'edited_${now.microsecondsSinceEpoch}', now);
      // Verify that the copied data can still build a measured graph.
      const Venue3DGraphService().build(template: widget.venue, session: copy);
      await const MappingStorage().save(copy);
      if (!mounted) return;
      Navigator.pop(context, copy);
    } catch (error) {
      if (mounted) _error(error);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final p = _working.points[_index];
    final floor = _editor.floorAt(_working, _index);
    return Scaffold(
      appBar: AppBar(title: const Text('Edit 3D recording')),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          const Text('Edit a copy. The original recording and active map '
              'stay unchanged until you publish the edited copy.'),
          const SizedBox(height: 12),
          MappingSessionMap(session: _working, height: 240,
              selectedPointIndex: _index),
          const SizedBox(height: 8),
          Text('Point ${_index + 1} / ${_working.points.length} · '
              '${floor < 0 ? 'Basement ${floor.abs()}' : 'Floor $floor'} · '
              'Z ${p.upMeters.toStringAsFixed(2)} m'),
          Slider(
            min: 0,
            max: (_working.points.length - 1).toDouble(),
            divisions: _working.points.length - 1,
            value: _index.toDouble(),
            onChanged: _busy ? null : (v) => setState(() => _index = v.round()),
          ),
          const Text('Select an existing measured sample using the slider '
              'or tap a location below. The yellow ring shows the selection.'),
          const SizedBox(height: 8),
          const Text('Missed a landing? Select the point where you arrived.'),
          Wrap(spacing: 8, children: [
            for (final up in [true, false])
              OutlinedButton.icon(
                onPressed: _busy || _index == 0 || _working.markers.any((m) =>
                    m.pointIndex == _index && m.type == 'floor_level')
                    ? null : () => _change(() => _editor.markLanding(_working, _index, up)),
                icon: Icon(up ? Icons.arrow_upward : Icons.arrow_downward),
                label: Text('Reached ${FloorLanding.name(FloorLanding.next(floor, up))}'),
              ),
          ]),
          FilledButton.icon(onPressed: _busy ? null : _add,
              icon: const Icon(Icons.add_location_alt),
              label: const Text('ADD DESTINATION HERE')),
          OutlinedButton.icon(
              onPressed: _busy || _index == 0 ||
                  _index == _working.points.length - 1 ? null : _trim,
              icon: const Icon(Icons.content_cut),
              label: const Text('TRIM AFTER THIS POINT')),
          OutlinedButton.icon(
              onPressed: _busy || _history.isEmpty ? null : () => setState(() {
                _working = _history.removeLast();
                _index = _index.clamp(0, _working.points.length - 1).toInt();
              }),
              icon: const Icon(Icons.undo), label: const Text('UNDO')),
          const SizedBox(height: 14),
          const Text('SAVED LOCATIONS & STRUCTURAL MARKERS'),
          for (final marker in _working.markers)
            Card(
              child: ListTile(
                title: Text(marker.label),
                subtitle: Text('${marker.type} · Floor ${marker.floor} · '
                    'Point ${marker.pointIndex + 1}'),
                onTap: _busy ? null : () => setState(() {
                  _index = marker.pointIndex.clamp(0, _working.points.length - 1).toInt();
                }),
                trailing: _editor.canEditMarker(marker)
                    ? Row(mainAxisSize: MainAxisSize.min, children: [
                        IconButton(tooltip: 'Rename', icon: const Icon(Icons.edit),
                            onPressed: _busy ? null : () => _rename(marker)),
                        IconButton(tooltip: 'Remove tag', icon: const Icon(Icons.delete_outline),
                            onPressed: _busy ? null : () => _delete(marker)),
                      ])
                    : const Icon(Icons.lock_outline),
              ),
            ),
          const SizedBox(height: 12),
          FilledButton.icon(onPressed: _busy || _history.isEmpty ? null : _save,
              icon: const Icon(Icons.save_as),
              label: const Text('SAVE EDITED COPY')),
          if (_busy) const LinearProgressIndicator(),
        ],
      ),
    );
  }
}
