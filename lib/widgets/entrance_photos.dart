import 'dart:convert';
import 'dart:typed_data';

import 'package:flutter/material.dart';

import '../models/anchor_point.dart';
import '../models/entrance_scene.dart';
import '../services/floor_landing.dart';

/// Picking a photo changes the preview. Only camera evidence can start AR.
class EntrancePhotos extends StatelessWidget {
  const EntrancePhotos({
    super.key,
    required this.starts,
    required this.selectedId,
    required this.onSelected,
  });

  final List<AnchorPoint> starts;
  final String? selectedId;
  final ValueChanged<AnchorPoint> onSelected;

  Uint8List? _photoFor(AnchorPoint a) {
    if (!a.offlineCheckpointReady) return null;
    try {
      final bytes = base64Decode(a.offlineVisualReferencePngBase64!);
      return EntranceSceneData.validPhoto(bytes) ? bytes : null;
    } on FormatException {
      return null;
    }
  }

  @override
  Widget build(BuildContext context) {
    const green = Color(0xFF3DDC97);
    final ordered = [
      ...starts.where((a) => a.id == selectedId),
      ...starts.where((a) => a.id != selectedId),
    ];
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(
          'Entrance photos (${ordered.length})',
          style: Theme.of(context).textTheme.titleMedium,
        ),
        const SizedBox(height: 4),
        const Text('Tap a photo to preview the route from there.'),
        const SizedBox(height: 8),
        SizedBox(
          height: 114 + MediaQuery.textScalerOf(context).scale(56),
          child: ListView.separated(
            key: ValueKey(selectedId),
            scrollDirection: Axis.horizontal,
            itemCount: ordered.length,
            separatorBuilder: (_, _) => const SizedBox(width: 8),
            itemBuilder: (context, index) {
              final a = ordered[index];
              final selected = a.id == selectedId;
              final photo = _photoFor(a);
              final ready = photo != null;
              return Semantics(
                selected: selected,
                button: true,
                enabled: ready,
                child: Material(
                  color: selected
                      ? const Color(0x193DDC97)
                      : const Color(0x14FFFFFF),
                  shape: RoundedRectangleBorder(
                    borderRadius: BorderRadius.circular(14),
                    side: BorderSide(color: selected ? green : Colors.white24),
                  ),
                  clipBehavior: Clip.antiAlias,
                  child: InkWell(
                    key: ValueKey('entrance-${a.id}'),
                    onTap: ready ? () => onSelected(a) : null,
                    child: Container(
                      width: 144,
                      padding: const EdgeInsets.all(7),
                      child: Column(
                        children: [
                          Expanded(
                            child: ready
                                ? Image.memory(
                                    photo,
                                    cacheWidth: 160,
                                    fit: BoxFit.contain,
                                    semanticLabel: 'Saved view of ${a.label}',
                                    errorBuilder: (_, _, _) =>
                                        const Text('Unreadable photo'),
                                  )
                                : const Center(
                                    child: Text(
                                      'Incomplete entrance',
                                      textAlign: TextAlign.center,
                                    ),
                                  ),
                          ),
                          const SizedBox(height: 4),
                          Text(
                            a.label,
                            maxLines: 2,
                            overflow: TextOverflow.ellipsis,
                            textAlign: TextAlign.center,
                            style: const TextStyle(
                              fontWeight: FontWeight.w700,
                              fontSize: 13,
                            ),
                          ),
                          Row(
                            mainAxisAlignment: MainAxisAlignment.center,
                            children: [
                              if (selected)
                                const Icon(
                                  Icons.check_circle,
                                  size: 15,
                                  color: green,
                                ),
                              const SizedBox(width: 4),
                              Flexible(
                                child: Text(
                                  FloorLanding.name(a.floor),
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                  style: TextStyle(
                                    fontSize: 12,
                                    color: selected ? green : Colors.white70,
                                  ),
                                ),
                              ),
                            ],
                          ),
                        ],
                      ),
                    ),
                  ),
                ),
              );
            },
          ),
        ),
      ],
    );
  }
}
