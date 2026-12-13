import 'dart:convert';
import 'dart:typed_data';

/// ARS1 is a big-endian list of 3D points with two 32-byte ORB descriptors.
/// The PNG only tells a visitor where to aim.
abstract final class EntranceSceneData {
  static bool valid(Uint8List bytes) {
    if (bytes.length < 8) return false;
    final data = ByteData.sublistView(bytes);
    final count = data.getUint32(4);
    if (data.getUint32(0) != 0x41525331 ||
        count < 40 ||
        count > 384 ||
        bytes.length != 8 + 76 * count) {
      return false;
    }
    for (var i = 8; i < bytes.length; i += 76) {
      for (var j = 0; j < 12; j += 4) {
        final x = data.getFloat32(i + j);
        if (!x.isFinite || x.abs() > 16) return false;
      }
    }
    return true;
  }

  static void checkShared(String? scene, String? photo, bool hasPose) {
    if (scene == null) return;
    const invalid = FormatException('This entrance is incomplete. Export the map again.');
    if (!hasPose || scene.length > 40000 || !valid(base64Decode(scene)) ||
        photo == null || photo.length > 940000) {
      throw invalid;
    }
    if (!validPhoto(base64Decode(photo))) throw invalid;
  }

  static bool validPhoto(Uint8List bytes) {
    if (bytes.length < 45 || bytes.length > 700000) return false;
    final data = ByteData.sublistView(bytes);
    return data.getUint32(0) == 0x89504e47 &&
        data.getUint32(4) == 0x0d0a1a0a &&
        data.getUint32(12) == 0x49484452 &&
        data.getUint32(16) >= 1 && data.getUint32(16) <= 640 &&
        data.getUint32(20) >= 1 && data.getUint32(20) <= 640 &&
        data.getUint32(bytes.length - 8) == 0x49454e44;
  }
}
