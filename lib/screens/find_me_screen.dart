import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../models/destination.dart';
import '../models/venue.dart';
import '../services/ar_pose_service.dart';
import '../services/find_me.dart';
import '../services/floor_landing.dart';

/// Both a published project and a private test walk use this exact flow.
/// Closing the camera never promotes the last matched place to a new GPS fix.
class FindMeScreen extends StatefulWidget {
  const FindMeScreen({
    super.key,
    required this.venue,
    this.testWalk = false,
    this.ar = const ArPoseService(),
  });
  final ArPoseService ar;
  final Venue venue;
  final bool testWalk;

  @override
  State<FindMeScreen> createState() => _FindMeScreenState();
}

class _FindMeScreenState extends State<FindMeScreen> {
  static const _channel = MethodChannel('ar_campus_nav/find_me');
  ArPoseService get _ar => widget.ar;
  late final _search = FindMe(widget.venue);
  late final _targets = _search.targets;
  late final _floors = {for (final n in widget.venue.nodes) n.id: n.floor};
  StreamSubscription<ArPose>? _poses;
  bool _busy = false;
  String _query = '';
  String? _message;
  String? _report;

  Future<void> _start(Destination target) async {
    if (_busy) return;
    setState(() {
      _busy = true;
      _message = null;
      _report = null;
    });
    try {
      if (!await _ar.ensureCameraPermission()) {
        throw const FormatException(
          'Allow camera access to start Find Me on Android.',
        );
      }
      if (!mounted) return;
      final data = _search.searchData();
      _channel.setMethodCallHandler((call) async {
        if (!mounted || !_busy || call.method != 'route') {
          throw MissingPluginException();
        }
        final args = call.arguments as Map;
        try {
          return _search.resolve(
            id: args['id'] as String,
            destination: target.nodeId,
            right: (args['right'] as num).toDouble(),
            forward: (args['forward'] as num).toDouble(),
            up: (args['up'] as num).toDouble(),
          );
        } on StateError {
          return {
            'message':
                'No continuous walk from here to ${target.name}. Choose a destination on this walk.',
          };
        }
      });
      _poses = _ar.poses.listen(
        (pose) {
          if (!mounted || !_busy) return;
          if (pose.tracking == 'NAV_CLOSED') {
            _report = pose.errorMessage;
            _end();
          } else if (pose.tracking == 'ERROR') {
            _end(message: pose.errorMessage ?? 'Camera error.', stop: true);
          }
        },
        onError: (Object error) =>
            _end(message: 'Camera interrupted.', stop: true),
      );
      final status = await _ar.startNavigation(
        destinationName: target.name,
        startLabel: 'Find Me',
        anchorLocalized: false,
        requireVerifiedOffline: true,
        heightAware: true,
        points: const [],
        findScenes: data,
      );
      if (!mounted || !_busy) return;
      if (status != 'STARTED') {
        _end(message: 'Could not start the camera ($status).', stop: true);
      }
    } on FormatException catch (e) {
      _end(message: e.message);
    } catch (e) {
      _end(message: 'Could not open this search. $e', stop: true);
    }
  }

  void _end({String? message, bool stop = false}) {
    if (!mounted || !_busy) return;
    _channel.setMethodCallHandler(null);
    unawaited(_poses?.cancel());
    _poses = null;
    if (stop) unawaited(_ar.stopNavigation());
    setState(() {
      _busy = false;
      _message = message;
    });
  }

  @override
  void dispose() {
    _channel.setMethodCallHandler(null);
    unawaited(_poses?.cancel());
    if (_busy) unawaited(_ar.stopNavigation());
    super.dispose();
  }

  Future<void> _copy() async {
    await Clipboard.setData(ClipboardData(text: _report!));
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(
      const SnackBar(content: Text('Copied scan details. No photos included.')),
    );
  }

  @override
  Widget build(BuildContext context) {
    final places = _search.candidates;
    final results = _targets
        .where((d) => d.name.toLowerCase().contains(_query))
        .toList();
    return Scaffold(
      appBar: AppBar(
        title: Text(widget.testWalk ? 'Test this walk' : 'Find Me'),
      ),
      body: SafeArea(
        child: ListView(
          padding: const EdgeInsets.all(16),
          children: [
            if (widget.testWalk)
              const Text(
                'Only this recording is in use. Your active map stays unchanged.',
              ),
            if (places.isEmpty)
              const Text(
                'This path has no saved 3D views. Record a walk with Add entrance to use Find Me.',
              )
            else ...[
              const SizedBox(height: 12),
              Text(
                'Where are you going?',
                style: Theme.of(context).textTheme.headlineSmall,
              ),
              const SizedBox(height: 8),
              const Text(
                'Tap a destination. Aim at any saved view and slide the phone slightly sideways. Wait for the blue path.',
              ),
              if (_report != null)
                OutlinedButton.icon(
                  onPressed: _copy,
                  icon: const Icon(Icons.copy_rounded),
                  label: const Text('Copy last test report'),
                ),
              if (_message != null)
                Padding(
                  padding: const EdgeInsets.symmetric(vertical: 8),
                  child: Text(
                    _message!,
                    style: const TextStyle(color: Color(0xFFFFC978)),
                  ),
                ),
              ExpansionTile(
                tilePadding: EdgeInsets.zero,
                title: Text('Saved views (${places.length})'),
                children: [
                  SizedBox(
                    height: 166,
                    child: ListView.builder(
                      scrollDirection: Axis.horizontal,
                      itemCount: places.length,
                      itemBuilder: (context, index) {
                        final a = places[index];
                        return SizedBox(
                          width: 132,
                          child: Column(
                            children: [
                              Expanded(
                                child: Image.memory(
                                  base64Decode(
                                    a.offlineVisualReferencePngBase64!,
                                  ),
                                  cacheWidth: 180,
                                  fit: BoxFit.contain,
                                  errorBuilder: (_, _, _) =>
                                      const Icon(Icons.broken_image_outlined),
                                ),
                              ),
                              Text(
                                a.label,
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                              ),
                              Text(FloorLanding.name(a.floor)),
                            ],
                          ),
                        );
                      },
                    ),
                  ),
                ],
              ),
              if (_busy) const LinearProgressIndicator(),
              if (_targets.length > 6)
                TextField(
                  decoration: const InputDecoration(
                    prefixIcon: Icon(Icons.search),
                    hintText: 'Search all floors',
                  ),
                  onChanged: (value) =>
                      setState(() => _query = value.trim().toLowerCase()),
                ),
              if (results.isEmpty) const Text('No matching destinations.'),
              for (final d in results)
                Card(
                  child: ListTile(
                    enabled: !_busy,
                    title: Text(d.name),
                    subtitle: Text(FloorLanding.name(_floors[d.nodeId]!)),
                    trailing: const Icon(Icons.my_location_rounded),
                    onTap: () => _start(d),
                  ),
                ),
            ],
          ],
        ),
      ),
    );
  }
}
