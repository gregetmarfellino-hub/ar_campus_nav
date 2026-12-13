import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../models/anchor_point.dart';
import '../models/destination.dart';
import '../models/nav_node.dart';
import '../models/venue.dart';
import '../services/anchor_codec.dart';
import '../services/route_engine.dart';
import '../services/venue_loader.dart';
import '../services/venue_map_semantics.dart';
import '../services/venue_override_storage.dart';
import '../widgets/venue_map.dart';
import 'anchor_qr_screen.dart';
import 'find_me_screen.dart';
import '../services/find_me.dart';
import 'continuous_3d_mapping_screen.dart';
import 'mapping_sessions_screen.dart';
import 'qr_anchor_scanner_screen.dart';
import 'route_screen.dart';

class HomeScreen extends StatefulWidget {
  const HomeScreen({super.key});

  @override
  State<HomeScreen> createState() => _HomeScreenState();
}

class _HomeScreenState extends State<HomeScreen> {
  static const _demoPackage = 'assets/venues/demo_campus';

  final VenueLoader _loader = const VenueLoader();
  final VenueOverrideStorage _overrideStorage = const VenueOverrideStorage();
  final RouteEngine _routeEngine = const RouteEngine();
  final AnchorCodec _anchorCodec = const AnchorCodec();

  Venue? _venue;
  bool _is3DGraph = false;
  String? _startNodeId;
  AnchorPoint? _activeAnchor;
  // The preview choice is not a physical location fix. Two guide photos
  // can also share one walkable node.
  AnchorPoint? _previewAnchor;
  String _query = '';
  int _mapFloor = 1;
  String? _error;

  @override
  void initState() {
    super.initState();
    _loadVenue();
  }

  Future<void> _loadVenue() async {
    try {
      final venue = await _loader.load(_demoPackage);
      final document = await _overrideStorage.load(venue.id);
      if (!mounted) return;

      final is3D = document?.isContinuous3D ?? false;
      // A fresh visual entrance is the useful AR starting reference;
      // 'Recorded start' is merely the first ARCore sample, which might be
      // several metres away and cannot localize a restarted phone.
      var preferredStart = venue.defaultStartNodeId;
      if (is3D) {
        for (final anchor in venue.anchors) {
          if (anchor.offlineCheckpointReady) {
            preferredStart = anchor.nodeId;
            break;
          }
        }
      }

      setState(() {
        _venue = venue;
        _is3DGraph = is3D;
        _startNodeId = preferredStart;
        _previewAnchor = null;
        if (!venue.floors.contains(_mapFloor)) {
          _mapFloor = venue.nodeById(preferredStart).floor;
        }
        // Selecting a target is NOT proof of physical camera localization.
        _activeAnchor = null;
        _error = null;
      });
    } catch (error) {
      if (!mounted) return;
      setState(() => _error = error.toString());
    }
  }

  Future<bool> _scanAnchor() async {
    final venue = _venue;
    if (venue == null) return false;

    final raw = await Navigator.of(context).push<String>(
      MaterialPageRoute<String>(
        builder: (_) => const QrAnchorScannerScreen(),
      ),
    );

    if (!mounted || raw == null) return false;

    try {
      final anchor = _anchorCodec.resolve(
        venue: venue,
        rawValue: raw,
      );

      setState(() {
        _startNodeId = anchor.nodeId;
        _mapFloor = anchor.floor;
        _activeAnchor = anchor;
      });

      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text(
            _is3DGraph
                ? 'QR ID identifies ${anchor.label}. Position/rotation '
                    'in a new ARCore session are NOT aligned yet.'
                : 'Location confirmed: ${anchor.label}. '
                    'Start navigation before moving away.',
          ),
        ),
      );
      return true;
    } on FormatException catch (error) {
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text(error.message)),
      );
      return false;
    } catch (error) {
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text('Could not use this anchor: $error')),
      );
      return false;
    }
  }

  Future<void> _openAnchorQrLibrary({String? initialAnchorId}) async {
    final venue = _venue;
    if (venue == null) return;

    final selected = await Navigator.of(context).push<AnchorPoint>(
      MaterialPageRoute<AnchorPoint>(
        builder: (_) => AnchorQrScreen(
          venue: venue,
          initialAnchorId: initialAnchorId,
          is3DGraph: _is3DGraph,
        ),
      ),
    );

    if (!mounted || selected == null) return;

    setState(() {
      _startNodeId = selected.nodeId;
      _mapFloor = selected.floor;
      _activeAnchor = selected;
    });

    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Text(
          selected.visualPoseReady
              ? 'AR start target set: ${selected.label}. AR will confirm '
                  'the physical QR pose when guidance opens.'
              : 'Legacy start target set: ${selected.label}. Manual '
                  'direction alignment is still required.',
        ),
      ),
    );
  }

  Future<void> _openMapper() async {
    final venue = _venue;
    if (venue == null) return;
    final levels = <int>{...venue.floors, _mapFloor,
      for (var f = -3; f <= 10; f++) if (f != 0) f,
    }.where((f) => f != 0).toList()..sort();
    var selectedFloor = _mapFloor == 0 ? 1 : _mapFloor;
    final startFloor = await showDialog<int>(
      context: context,
      builder: (ctx) => StatefulBuilder(builder: (ctx, update) => AlertDialog(
        title: const Text('Where does this recording start?'),
        content: DropdownButton<int>(
          isExpanded: true, value: selectedFloor,
          items: [for (final floor in levels) DropdownMenuItem(
            value: floor, child: Text(floor < 0 ? 'Basement ${floor.abs()}' : 'Floor $floor'),
          )],
          onChanged: (floor) { if (floor != null) update(() => selectedFloor = floor); },
        ),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx), child: const Text('Cancel')),
          FilledButton(onPressed: () => Navigator.pop(ctx, selectedFloor), child: const Text('Open mapper')),
        ],
      )),
    );
    if (!mounted || startFloor == null) return;
    await Navigator.of(context).push<void>(
      MaterialPageRoute<void>(
        builder: (_) => Continuous3DMappingScreen(
          venue: venue,
          startFloor: startFloor,
        ),
      ),
    );
    if (!mounted) return;
    await _loadVenue();
  }

  Future<void> _openSavedMappings() async {
    await Navigator.of(context).push<void>(
      MaterialPageRoute<void>(
        builder: (_) => const MappingSessionsScreen(
          packagePath: _demoPackage,
        ),
      ),
    );

    if (!mounted) return;
    await _loadVenue();
  }



  AnchorPoint? _anchorForStartNode(Venue venue) {
    final nodeId = _startNodeId;
    if (nodeId == null) return null;
    if (_activeAnchor?.nodeId == nodeId) return _activeAnchor;
    if (_previewAnchor?.nodeId == nodeId) return _previewAnchor;

    AnchorPoint? fallback;
    for (final anchor in venue.anchors) {
      if (anchor.nodeId != nodeId) continue;
      if (anchor.offlineCheckpointReady || (!_is3DGraph && anchor.visualPoseReady)) return anchor;
      fallback ??= anchor;
    }
    return fallback;
  }

  Future<void> _openRoute(Destination destination) async {
    final venue = _venue;
    if (venue == null) return;

    if (_is3DGraph) {
      // V13: 3D route stays viewable on every phone, but live AR is allowed
      // only if the selected start has a saved visual checkpoint. Native
      // ARCore must still recognize the local scene before drawing arrows.
      try {
        final route = _routeEngine.shortestPath(
          venue: venue,
          startNodeId: _startNodeId ?? venue.defaultStartNodeId,
          destinationNodeId: destination.nodeId,
        );
        if (!mounted) return;
        await Navigator.of(context).push<void>(
          MaterialPageRoute<void>(
            builder: (_) => RouteScreen(
              venue: venue,
              destination: destination,
              initialRoute: route,
              initialAnchor: _anchorForStartNode(venue),
              requireOfflineCheckpoint: true,
              allowArGuidance: true,
            ),
          ),
        );
      } catch (error) {
        if (!mounted) return;
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('3D route unavailable: $error')),
        );
      }
      return;
    }

    // A visual-ready anchor does NOT need the old standalone scanner first.
    // It is only an expected physical target here; ARCore confirms its pose
    // inside the AR camera when navigation starts.
    var routeAnchor = _activeAnchor ?? _anchorForStartNode(venue);

    if (routeAnchor == null || !routeAnchor.visualPoseReady) {
      final choice = await showModalBottomSheet<String>(
        context: context,
        showDragHandle: true,
        backgroundColor: const Color(0xFF111A2E),
        builder: (sheetContext) {
          final selected = routeAnchor;
          return SafeArea(
            top: false,
            child: Padding(
              padding: const EdgeInsets.fromLTRB(20, 4, 20, 22),
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  const Row(
                    children: [
                      Icon(
                        Icons.location_searching_rounded,
                        color: Color(0xFFF9C74F),
                      ),
                      SizedBox(width: 10),
                      Text(
                        'CHOOSE LOCALIZATION',
                        style: TextStyle(
                          fontWeight: FontWeight.w900,
                          letterSpacing: 0.7,
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 12),
                  Text(
                    selected == null
                        ? 'This start has no visual-ready QR. Use the legacy '
                            'scanner to choose a known location, or continue '
                            'with manual preview.'
                        : 'The selected QR is a legacy position-only anchor. '
                            'It can identify the location, but AR still needs '
                            'manual direction calibration until this anchor is '
                            're-mapped with visual facing.',
                    style: const TextStyle(
                      color: Colors.white70,
                      height: 1.45,
                    ),
                  ),
                  const SizedBox(height: 16),
                  SizedBox(
                    width: double.infinity,
                    child: FilledButton.icon(
                      onPressed: () =>
                          Navigator.of(sheetContext).pop('scan'),
                      icon: const Icon(Icons.qr_code_scanner_rounded),
                      label: const Text('SCAN LEGACY LOCATION'),
                    ),
                  ),
                  const SizedBox(height: 8),
                  SizedBox(
                    width: double.infinity,
                    child: OutlinedButton.icon(
                      onPressed: () =>
                          Navigator.of(sheetContext).pop('preview'),
                      icon: const Icon(Icons.science_outlined),
                      label: const Text('CONTINUE IN MANUAL PREVIEW'),
                    ),
                  ),
                ],
              ),
            ),
          );
        },
      );

      if (!mounted || choice == null) return;

      if (choice == 'scan') {
        final confirmed = await _scanAnchor();
        if (!mounted || !confirmed) return;
        routeAnchor = _activeAnchor;
      } else {
        routeAnchor = _activeAnchor;
      }
    }

    final startNodeId = routeAnchor?.nodeId ?? _startNodeId;
    if (startNodeId == null) return;

    try {
      final route = _routeEngine.shortestPath(
        venue: venue,
        startNodeId: startNodeId,
        destinationNodeId: destination.nodeId,
      );

      if (!mounted) return;

      Navigator.of(context).push(
        MaterialPageRoute<void>(
          builder: (_) => RouteScreen(
            venue: venue,
            destination: destination,
            initialRoute: route,
            initialAnchor: routeAnchor,
          ),
        ),
      );
    } catch (error) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text(error.toString())),
      );
    }
  }


  Destination _navigationTargetForNode(Venue venue, NavNode node) {
    for (final destination in venue.destinations) {
      if (destination.nodeId == node.id) {
        return destination;
      }
    }

    final category = switch (node.type) {
      'stairs' => 'stairs',
      'elevator' => 'elevator',
      'anchor' => 'anchor',
      'waypoint' => 'waypoint',
      _ => 'place',
    };

    return Destination(
      id: 'marker_${node.id}',
      name: node.label,
      nodeId: node.id,
      category: category,
      description: 'Mapped point on Floor ${node.floor}',
    );
  }

  AnchorPoint? _anchorForNode(Venue venue, NavNode node) {
    AnchorPoint? fallback;
    for (final anchor in venue.anchors) {
      if (anchor.nodeId != node.id) continue;
      if (anchor.offlineCheckpointReady || (!_is3DGraph && anchor.visualPoseReady)) return anchor;
      fallback ??= anchor;
    }
    return fallback;
  }

  String _markerKind(Venue venue, NavNode node) {
    if (venue.destinations.any((item) => item.nodeId == node.id) ||
        node.type == 'destination') {
      return 'Destination';
    }
    if (node.type == 'stairs') return 'Stairs';
    if (node.type == 'elevator') return 'Elevator';
    if (_anchorForNode(venue, node) != null || node.type == 'anchor') {
      return 'QR anchor';
    }
    return 'Waypoint';
  }

  IconData _markerIcon(Venue venue, NavNode node) {
    return switch (_markerKind(venue, node)) {
      'Destination' => Icons.flag_rounded,
      'Stairs' => Icons.stairs_rounded,
      'Elevator' => Icons.elevator_rounded,
      'QR anchor' => Icons.qr_code_2_rounded,
      _ => Icons.add_location_alt_rounded,
    };
  }

  Color _markerColor(Venue venue, NavNode node) {
    return switch (_markerKind(venue, node)) {
      'Destination' => const Color(0xFFFF6B8A),
      'Stairs' => const Color(0xFFF9C74F),
      'Elevator' => const Color(0xFFBC9BFF),
      'QR anchor' => const Color(0xFF3DDC97),
      _ => const Color(0xFFCBA6F7),
    };
  }

  void _setStartFromNode(Venue venue, NavNode node) {
    final anchor = _anchorForNode(venue, node);

    setState(() {
      _startNodeId = node.id;
      _activeAnchor = anchor;
    });

    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Text(
          anchor == null
              ? 'Start point set: ${node.label}'
              : anchor.visualPoseReady
                  ? 'AR start target: ${node.label}. The AR camera will '
                      'confirm its QR pose.'
                  : 'Legacy AR start target: ${node.label}.',
        ),
      ),
    );
  }

  Future<void> _showAnchorPayload(AnchorPoint anchor) async {
    await _openAnchorQrLibrary(initialAnchorId: anchor.id);
  }

  void _showSemanticNodeActions(NavNode node) {
    final venue = _venue;
    if (venue == null) return;

    final kind = _markerKind(venue, node);
    final icon = _markerIcon(venue, node);
    final color = _markerColor(venue, node);
    final isCurrent = node.id == _startNodeId;

    showModalBottomSheet<void>(
      context: context,
      showDragHandle: true,
      backgroundColor: const Color(0xFF111A2E),
      builder: (sheetContext) {
        return SafeArea(
          top: false,
          child: Padding(
            padding: const EdgeInsets.fromLTRB(20, 4, 20, 22),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Container(
                      width: 46,
                      height: 46,
                      decoration: BoxDecoration(
                        color: color.withValues(alpha: 0.12),
                        borderRadius: BorderRadius.circular(14),
                        border: Border.all(
                          color: color.withValues(alpha: 0.35),
                        ),
                      ),
                      child: Icon(icon, color: color),
                    ),
                    const SizedBox(width: 12),
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            node.label,
                            style: const TextStyle(
                              fontSize: 18,
                              fontWeight: FontWeight.w900,
                            ),
                          ),
                          const SizedBox(height: 3),
                          Text(
                            '$kind • Floor ${node.floor}',
                            style: const TextStyle(
                              color: Colors.white54,
                              fontSize: 12,
                            ),
                          ),
                        ],
                      ),
                    ),
                    if (isCurrent)
                      const _Badge(
                        icon: Icons.my_location_rounded,
                        text: 'CURRENT',
                      ),
                  ],
                ),
                const SizedBox(height: 18),
                SizedBox(
                  width: double.infinity,
                  child: FilledButton.icon(
                    onPressed: () {
                      Navigator.of(sheetContext).pop();
                      _openRoute(_navigationTargetForNode(venue, node));
                    },
                    icon: const Icon(Icons.navigation_rounded),
                    label: const Text('NAVIGATE HERE'),
                  ),
                ),
                const SizedBox(height: 8),
                SizedBox(
                  width: double.infinity,
                  child: OutlinedButton.icon(
                    onPressed: () {
                      Navigator.of(sheetContext).pop();
                      _setStartFromNode(venue, node);
                    },
                    icon: Icon(
                      kind == 'QR anchor'
                          ? Icons.my_location_rounded
                          : Icons.trip_origin_rounded,
                    ),
                    label: Text(
                      kind == 'QR anchor'
                          ? 'USE AS AR START'
                          : 'SET AS START POINT',
                    ),
                  ),
                ),
                if (_anchorForNode(venue, node) case final anchor?) ...[
                  const SizedBox(height: 8),
                  SizedBox(
                    width: double.infinity,
                    child: OutlinedButton.icon(
                      onPressed: () {
                        Navigator.of(sheetContext).pop();
                        _showAnchorPayload(anchor);
                      },
                      icon: const Icon(Icons.qr_code_2_rounded),
                      label: const Text('SHOW LOCATION QR'),
                    ),
                  ),
                ],
                if (kind == 'Stairs' || kind == 'Elevator') ...[
                  const SizedBox(height: 10),
                  const Text(
                    'Floor transition point. Use Venue Editor → LINK FLOORS '
                    'to join this entrance to its matching floor portal.',
                    style: TextStyle(
                      color: Colors.white38,
                      fontSize: 11,
                      height: 1.4,
                    ),
                  ),
                ],
              ],
            ),
          ),
        );
      },
    );
  }

  @override
  Widget build(BuildContext context) {
    final venue = _venue;

    return Scaffold(
      appBar: AppBar(
        title: const Row(
          children: [
            Icon(Icons.explore_rounded, color: Color(0xFF72A7FF)),
            SizedBox(width: 10),
            Text(
              'AR Campus Nav',
              style: TextStyle(fontWeight: FontWeight.w900),
            ),
          ],
        ),
      ),
      body: _error != null
          ? _ErrorState(message: _error!, onRetry: _loadVenue)
          : venue == null
              ? const Center(child: CircularProgressIndicator())
              : _buildLoaded(venue),
    );
  }

  Widget _buildLoaded(Venue venue) {
    // A dense 3D trajectory can contain hundreds of sampled waypoints.
    // The start picker should list meaningful real-world locations, not
    // expose every internal tracking vertex as a navigation option.
    final entrances = <String, List<AnchorPoint>>{};
    if (_is3DGraph) {
      for (final a in venue.anchors.where((a) => a.offlineCheckpointReady)) {
        (entrances[a.nodeId] ??= []).add(a);
      }
    }
    final selected = _is3DGraph ? _anchorForStartNode(venue) : null;
    final choice = (_startNodeId!, selected?.offlineCheckpointReady == true
        ? selected!.id : null);
    final startNodes = venue.nodes
        .where((node) => node.type != 'restricted' &&
            (!_is3DGraph ||
                entrances.containsKey(node.id) ||
                node.type != 'waypoint' ||
                node.id == venue.defaultStartNodeId))
        .toList(growable: false);

    // The Floor chips must filter real named destinations AND the first
    // measured point on each newly reached level. These UI-only floor entry
    // targets let existing V14 graphs navigate upstairs without re-recording.
    final navigableTargets = <Destination>[
      ...venue.destinations,
      if (_is3DGraph) ...VenueMapSemantics.floorEntryTargets(venue),
      if (_is3DGraph) ...VenueMapSemantics.recordedRouteEndTargets(venue),
    ];
    final normalizedQuery = _query.trim().toLowerCase();
    final destinations = navigableTargets.where((destination) {
      if (_is3DGraph &&
          venue.nodeById(destination.nodeId).floor != _mapFloor) {
        return false;
      }
      if (normalizedQuery.isEmpty) return true;
      return destination.name.toLowerCase().contains(normalizedQuery) ||
          destination.category.toLowerCase().contains(normalizedQuery);
    }).toList(growable: false);

    final activeAnchor = _activeAnchor;

    return ListView(
      padding: const EdgeInsets.fromLTRB(18, 8, 18, 32),
      children: [
        Container(
          padding: const EdgeInsets.all(18),
          decoration: BoxDecoration(
            gradient: const LinearGradient(
              begin: Alignment.topLeft,
              end: Alignment.bottomRight,
              colors: [Color(0xFF182641), Color(0xFF111A2E)],
            ),
            borderRadius: BorderRadius.circular(24),
            border: Border.all(color: const Color(0x3372A7FF)),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              const Row(
                children: [
                  _Badge(icon: Icons.offline_bolt_rounded, text: 'OFFLINE'),
                  SizedBox(width: 8),
                  _Badge(icon: Icons.inventory_2_rounded, text: 'VENUE MODULE'),
                ],
              ),
              const SizedBox(height: 18),
              Text(
                venue.name,
                style: const TextStyle(
                  fontSize: 27,
                  fontWeight: FontWeight.w900,
                  letterSpacing: -0.7,
                ),
              ),
              const SizedBox(height: 6),
              Text(
                venue.description,
                style: const TextStyle(color: Colors.white60, height: 1.4),
              ),
              const SizedBox(height: 16),
              Text(
                '${venue.nodes.length} nodes  •  ${venue.edges.length} paths  •  '
                '${venue.destinations.length} destinations  •  '
                '${venue.anchors.length} anchors',
                style: const TextStyle(
                  color: Color(0xFF9DBEF7),
                  fontSize: 12,
                  fontWeight: FontWeight.w600,
                ),
              ),
            ],
          ),
        ),
        if (_is3DGraph && venue.anchors.any(FindMe.supported)) ...[
          const SizedBox(height: 14),
          FilledButton.icon(
            onPressed: () => Navigator.of(context).push<void>(MaterialPageRoute(
              builder: (_) => FindMeScreen(venue: venue),
            )),
            icon: const Icon(Icons.my_location_rounded),
            label: const Text('Find Me'),
          ),
          const Text('Choose a destination and scan any saved view.',
              textAlign: TextAlign.center, style: TextStyle(fontSize: 12)),
        ],
        const SizedBox(height: 18),
        Wrap(
          spacing: 8,
          runSpacing: 4,
          children: [
            for (final floor in (<int>{
              ...venue.floors,
              for (final node in venue.nodes) node.floor,
            }.toList()..sort()))
              ChoiceChip(
                selected: _mapFloor == floor,
                label: Text(
                  floor < 0 ? 'Basement ${floor.abs()}' : 'Floor $floor',
                ),
                onSelected: (_) => setState(() => _mapFloor = floor),
              ),
          ],
        ),
        if (_is3DGraph) ...[
          const SizedBox(height: 6),
          Text(
            'Floor $_mapFloor selected — map and destinations are filtered '
            'to this floor. Internal 3D tracking samples are hidden, not '
            'deleted. A floor entry target is not a tagged room.',
            style: const TextStyle(color: Colors.white54, fontSize: 11),
          ),
        ],
        const SizedBox(height: 10),
        VenueMap(
          venue: venue,
          floor: _mapFloor,
          height: 310,
          currentNodeId: venue.nodeById(_startNodeId!).floor == _mapFloor
              ? _startNodeId : null,
          onSemanticNodeTap: _showSemanticNodeActions,
        ),
        const SizedBox(height: 12),
        Row(children: [
          Expanded(child: FilledButton.icon(
            onPressed: _openMapper,
            icon: const Icon(Icons.add_road_rounded),
            label: const Text('Record path'),
          )),
          const SizedBox(width: 8),
          Expanded(child: OutlinedButton.icon(
            onPressed: _openSavedMappings,
            icon: const Icon(Icons.folder_open_rounded),
            label: const Text('Saved paths'),
          )),
        ]),
        if (!_is3DGraph)
          ExpansionTile(
            title: const Text('Legacy location tools'),
            children: [
              ListTile(
                leading: const Icon(Icons.qr_code_2_rounded),
                title: const Text('Location QR codes'),
                onTap: venue.anchors.isEmpty ? null : () => _openAnchorQrLibrary(),
              ),
            ],
          ),
        const SizedBox(height: 18),
        if (!_is3DGraph) ...[
        Text(
          activeAnchor == null ? 'LOCATION' : 'YOU ARE HERE',
          style: const TextStyle(
            color: Colors.white54,
            fontSize: 11,
            fontWeight: FontWeight.w800,
            letterSpacing: 1.2,
          ),
        ),
        const SizedBox(height: 8),
        if (activeAnchor != null)
          _AnchorStatus(anchor: activeAnchor)
        else
          Container(
            padding: const EdgeInsets.all(14),
            decoration: BoxDecoration(
              color: const Color(0x14F9C74F),
              borderRadius: BorderRadius.circular(16),
              border: Border.all(color: const Color(0x33F9C74F)),
            ),
            child: const Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Icon(Icons.location_searching_rounded,
                    color: Color(0xFFF9C74F)),
                SizedBox(width: 10),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        'Location not confirmed',
                        style: TextStyle(fontWeight: FontWeight.w900),
                      ),
                      SizedBox(height: 3),
                      Text(
                        'QR identifies the mapped location. '
                        'For a 3D graph the camera still needs a measured '
                        'physical alignment before AR guidance is safe.',
                        style: TextStyle(
                          color: Colors.white54,
                          fontSize: 11,
                          height: 1.4,
                        ),
                      ),
                    ],
                  ),
                ),
              ],
            ),
          ),
        const SizedBox(height: 10),
        FilledButton.icon(
          onPressed: _scanAnchor,
          icon: const Icon(Icons.qr_code_scanner_rounded),
          label: Text(
            activeAnchor == null ? 'SCAN LOCATION' : 'SCAN ANOTHER LOCATION',
          ),
        ),
        ] else
          const Text('For a route preview or a specific entrance, choose a start below.',
            style: TextStyle(color: Colors.white60, fontSize: 12)),
        const SizedBox(height: 14),
        Text(
          _is3DGraph ? 'START FROM' : 'PREVIEW START',
          style: TextStyle(
            color: Colors.white38,
            fontSize: 10,
            fontWeight: FontWeight.w800,
            letterSpacing: 1.0,
          ),
        ),
        const SizedBox(height: 7),
        DropdownButtonFormField<(String, String?)>(
          key: ValueKey(choice),
          initialValue: choice,
          isExpanded: true,
          decoration: const InputDecoration(
            prefixIcon: Icon(Icons.my_location_rounded),
          ),
          items: [
            for (final node in startNodes)
              if (entrances[node.id] case final starts?)
                for (final a in starts)
                  DropdownMenuItem(
                    value: (node.id, a.id),
                    child: Text('${a.label} · Floor ${node.floor}'),
                  )
              else
                DropdownMenuItem(value: (node.id, null), child: Text(node.label)),
          ],
          onChanged: (value) {
            if (value == null) return;
            setState(() {
              _startNodeId = value.$1;
              _previewAnchor = value.$2 == null ? null : venue.anchorById(value.$2!);
              _activeAnchor = null;
            });
          },
        ),
        const SizedBox(height: 22),
        Text(
          _is3DGraph
              ? 'DESTINATIONS ON ${_mapFloor < 0 ? 'BASEMENT ${_mapFloor.abs()}' : 'FLOOR $_mapFloor'}'
              : 'WHERE DO YOU WANT TO GO?',
          style: const TextStyle(
            color: Colors.white54,
            fontSize: 11,
            fontWeight: FontWeight.w800,
            letterSpacing: 1.2,
          ),
        ),
        const SizedBox(height: 8),
        TextField(
          onChanged: (value) => setState(() => _query = value),
          decoration: const InputDecoration(
            hintText: 'Search destinations...',
            prefixIcon: Icon(Icons.search_rounded),
          ),
        ),
        const SizedBox(height: 12),
        if (destinations.isEmpty)
          const Padding(
            padding: EdgeInsets.symmetric(vertical: 28),
            child: Center(
              child: Text(
                'No mapped destinations on this floor. '
                'Tag a room in the 3D mapper for a permanent place.',
                style: TextStyle(color: Color(0x73FFFFFF)),
              ),
            ),
          )
        else
          for (final destination in destinations)
            _DestinationCard(
              destination: destination,
              node: venue.nodeById(destination.nodeId),
              onTap: () => _openRoute(destination),
            ),
      ],
    );
  }
}

class _AnchorStatus extends StatelessWidget {
  const _AnchorStatus({required this.anchor});

  final AnchorPoint anchor;

  @override
  Widget build(BuildContext context) {
    final heading = anchor.headingDegrees;

    return Container(
      padding: const EdgeInsets.all(13),
      decoration: BoxDecoration(
        color: const Color(0x143DDC97),
        borderRadius: BorderRadius.circular(16),
        border: Border.all(color: const Color(0x333DDC97)),
      ),
      child: Row(
        children: [
          const Icon(Icons.location_on_rounded, color: Color(0xFF3DDC97)),
          const SizedBox(width: 10),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  anchor.label,
                  style: const TextStyle(fontWeight: FontWeight.w800),
                ),
                const SizedBox(height: 2),
                Text(
                  heading == null
                      ? 'Floor ${anchor.floor} • Heading not calibrated'
                      : 'Floor ${anchor.floor} • Heading ${heading.toStringAsFixed(0)}°',
                  style: const TextStyle(
                    color: Colors.white54,
                    fontSize: 11,
                  ),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

class _Badge extends StatelessWidget {
  const _Badge({required this.icon, required this.text});

  final IconData icon;
  final String text;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 9, vertical: 6),
      decoration: BoxDecoration(
        color: const Color(0x1672A7FF),
        borderRadius: BorderRadius.circular(999),
        border: Border.all(color: const Color(0x3372A7FF)),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Icon(icon, size: 13, color: const Color(0xFF8EB7FF)),
          const SizedBox(width: 5),
          Text(
            text,
            style: const TextStyle(
              color: Color(0xFFB9D0FA),
              fontSize: 9,
              fontWeight: FontWeight.w800,
              letterSpacing: 0.6,
            ),
          ),
        ],
      ),
    );
  }
}

class _DestinationCard extends StatelessWidget {
  const _DestinationCard({
    required this.destination,
    required this.node,
    required this.onTap,
  });

  final Destination destination;
  final NavNode node;
  final VoidCallback onTap;

  IconData get _icon {
    switch (destination.category) {
      case 'lab':
        return Icons.science_rounded;
      case 'stairs':
        return Icons.stairs_rounded;
      case 'elevator':
        return Icons.elevator_rounded;
      case 'entrance':
        return Icons.door_front_door_rounded;
      case 'landmark':
        return Icons.place_rounded;
      default:
        return Icons.location_on_rounded;
    }
  }

  @override
  Widget build(BuildContext context) {
    return Card(
      margin: const EdgeInsets.only(bottom: 10),
      child: InkWell(
        onTap: onTap,
        borderRadius: BorderRadius.circular(20),
        child: Padding(
          padding: const EdgeInsets.all(15),
          child: Row(
            children: [
              Container(
                width: 46,
                height: 46,
                decoration: BoxDecoration(
                  color: const Color(0x1572A7FF),
                  borderRadius: BorderRadius.circular(14),
                ),
                child: Icon(_icon, color: const Color(0xFF72A7FF)),
              ),
              const SizedBox(width: 13),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      destination.name,
                      style: const TextStyle(fontWeight: FontWeight.w800),
                    ),
                    const SizedBox(height: 4),
                    Text(
                      destination.description.isEmpty
                          ? 'Floor ${node.floor}'
                          : '${destination.description} • Floor ${node.floor}',
                      style: const TextStyle(
                        color: Color(0x73FFFFFF),
                        fontSize: 11,
                      ),
                    ),
                  ],
                ),
              ),
              const Icon(Icons.chevron_right_rounded, color: Colors.white38),
            ],
          ),
        ),
      ),
    );
  }
}

class _ErrorState extends StatelessWidget {
  const _ErrorState({required this.message, required this.onRetry});

  final String message;
  final VoidCallback onRetry;

  @override
  Widget build(BuildContext context) {
    return Center(
      child: Padding(
        padding: const EdgeInsets.all(24),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            const Icon(Icons.error_outline_rounded, size: 46),
            const SizedBox(height: 12),
            const Text(
              'Venue package could not be loaded.',
              style: TextStyle(fontWeight: FontWeight.w800),
            ),
            const SizedBox(height: 6),
            Text(
              message,
              textAlign: TextAlign.center,
              style: const TextStyle(color: Color(0x73FFFFFF), fontSize: 11),
            ),
            const SizedBox(height: 18),
            FilledButton(onPressed: onRetry, child: const Text('Retry')),
          ],
        ),
      ),
    );
  }
}
