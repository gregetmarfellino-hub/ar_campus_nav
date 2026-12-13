import 'dart:io';

import 'package:flutter_test/flutter_test.dart';

void main() {
  test('finish saves before stopping, and new paths choose their own floor', () {
    final mapper = File('lib/screens/continuous_3d_mapping_screen.dart')
        .readAsStringSync();
    final save = mapper.substring(
      mapper.indexOf('Future<void> _saveAndStop()'),
      mapper.indexOf('Future<void> _startAnotherPath()'),
    );
    expect(save.indexOf('await _storage.save(session)'),
        lessThan(save.indexOf('await _ar.stop()')));
    expect(save, contains('_finishedSession = session'));
    final next = mapper.substring(
      mapper.indexOf('Future<void> _startAnotherPath()'),
      mapper.indexOf('Future<void> _reviewFinishedPath()'),
    );
    expect(next, contains('_startFloor = floor'));
    expect(next, contains('await _startRecording()'));
    final start = mapper.substring(
      mapper.indexOf('Future<void> _startRecording()'),
      mapper.indexOf('void _togglePause()'),
    );
    expect(start, contains('_recordingId ='));
    expect(start, contains('_points.clear()'));
    expect(start, contains('_markers.clear()'));
    expect(start, contains('_floor = _startFloor'));
    expect(mapper, contains("Text('Start new path')"));
    expect(mapper, contains("Text('Review saved path')"));
  });

  test('connect is distinct from replacing an active 3D map', () {
    final review = File('lib/screens/mapping_review_screen.dart')
        .readAsStringSync();
    expect(review, contains("'Connect to campus map'"));
    expect(review, contains("'Use this walk as active map'"));
    expect(review, contains("'Test this walk'"));
    expect(review, contains('matches.length < 3'));
    expect(review, contains('matches.length < 3 ? null : _alignAndAddSection'));
    expect(review, contains("Text('Share project')"));
  });
}
