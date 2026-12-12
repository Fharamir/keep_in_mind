import 'dart:convert';
import 'dart:io';
import 'dart:isolate';
import 'package:archive/archive_io.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:path/path.dart' as p;
import 'package:share_plus/share_plus.dart';
import '../models/memory_item.dart';
import '../utils/local_file_helper.dart';

class ParsedBackupPayload {
  final List<dynamic> rawItems;
  final List<dynamic> rawCustomTags;
  final Map<String, String> extractedAttachmentPaths;

  const ParsedBackupPayload({
    required this.rawItems,
    required this.rawCustomTags,
    this.extractedAttachmentPaths = const {},
  });
}

class BackupService {
  static const MethodChannel _shareChannel =
      MethodChannel('dev.fharamir.keepinmind/share');

  static const int maxJsonBytes = 100 * 1024 * 1024; // 100 MB safety cap

  static String _sanitizeFileName(String name) {
    final base = p.basename(name).replaceAll(RegExp(r'[^\w\.\-]'), '_');
    return base.isEmpty ? 'attachment.bin' : base;
  }

  /// Exports all items and existing attachment files into a streaming `.zip` archive.
  static Future<String> exportBackupZip({
    required List<MemoryItem> items,
    required WidgetConfig widgetConfig,
    required List<String> customTags,
  }) async {
    if (kIsWeb) {
      throw UnsupportedError('File export is not supported on Web');
    }

    final backupDirPath = await LocalFileHelper.getBackupCacheDirPath();
    final backupDir = Directory(backupDirPath);
    if (await backupDir.exists()) {
      await for (final entity in backupDir.list()) {
        if (entity is File && entity.path.endsWith('.zip')) {
          try {
            await entity.delete();
          } catch (_) {}
        }
      }
    }

    final now = DateTime.now();
    final stamp = '${now.year}'
        '${now.month.toString().padLeft(2, '0')}'
        '${now.day.toString().padLeft(2, '0')}_'
        '${now.hour.toString().padLeft(2, '0')}'
        '${now.minute.toString().padLeft(2, '0')}'
        '${now.second.toString().padLeft(2, '0')}';
    final zipPath = p.join(backupDirPath, 'keep_in_mind_backup_$stamp.zip');

    final entries = <Map<String, dynamic>>[];
    final filesToPack = <Map<String, String>>[];
    final usedRelPaths = <String>{};

    for (final item in items) {
      final jsonMap = item.toJson(includeBase64: false);
      final fp = item.filePath;
      if (fp != null && fp.isNotEmpty) {
        final rawName = item.fileName ?? p.basename(fp);
        final safeName = _sanitizeFileName(rawName);
        var relPath = 'attachments/${item.id}_$safeName';
        if (!usedRelPaths.add(relPath)) {
          relPath = 'attachments/${item.id}_${usedRelPaths.length}_$safeName';
          usedRelPaths.add(relPath);
        }
        jsonMap['attachmentRelPath'] = relPath;
        filesToPack.add({
          'src': fp,
          'rel': relPath,
        });
      }
      entries.add(jsonMap);
    }

    final manifestMap = {
      'app': 'Keep in Mind',
      'version': 2,
      'exportedAt': now.toIso8601String(),
      'widgetConfig': widgetConfig.toJson(),
      'customTags': customTags,
      'items': entries,
    };

    await Isolate.run(() async {
      final manifestBytes = utf8.encode(jsonEncode(manifestMap));
      final encoder = ZipFileEncoder();
      encoder.create(zipPath);
      encoder.addArchiveFile(
        ArchiveFile.bytes('backup.json', manifestBytes),
      );
      for (final f in filesToPack) {
        final srcFile = File(f['src']!);
        if (srcFile.existsSync()) {
          await encoder.addFile(srcFile, f['rel']!);
        }
      }
      await encoder.close();
    });

    return zipPath;
  }

  /// Opens the native share sheet for the generated `.zip` file,
  /// excluding Keep in Mind itself on Android.
  static Future<void> shareBackupFile(
    String zipPath, {
    String? subject,
    String? chooserTitle,
  }) async {
    if (!kIsWeb && Platform.isAndroid) {
      try {
        await _shareChannel.invokeMethod<bool>('shareBackupFile', {
          'filePath': zipPath,
          'subject': subject ?? 'Keep in Mind Backup',
          'chooserTitle': chooserTitle ?? 'Keep in Mind Backup',
        });
        return;
      } on MissingPluginException {
        // Fallback to SharePlus in tests or unsupported runners
      }
    }

    await SharePlus.instance.share(
      ShareParams(
        files: [XFile(zipPath, mimeType: 'application/zip')],
        subject: subject ?? 'Keep in Mind Backup',
      ),
    );
  }

  /// Parses a `.zip` or `.json` backup file in a background isolate.
  static Future<ParsedBackupPayload> parseBackupFile(String filePath) async {
    final lower = filePath.toLowerCase();
    if (lower.endsWith('.zip')) {
      final attachmentsDir = await LocalFileHelper.getAttachmentsDirPath();
      return Isolate.run(
        () => _parseZipInIsolate(filePath, attachmentsDir),
      );
    }

    // Legacy JSON file support
    final file = File(filePath);
    if (!await file.exists()) {
      throw const FormatException('File di backup non trovato');
    }
    final length = await file.length();
    if (length > maxJsonBytes) {
      throw const FormatException('File JSON troppo grande');
    }
    return Isolate.run(() {
      final content = file.readAsStringSync();
      return _decodeManifestJson(content, const {});
    });
  }

  static ParsedBackupPayload _parseZipInIsolate(
    String zipPath,
    String attachmentsDirPath,
  ) {
    final input = InputFileStream(zipPath);
    try {
      final archive = ZipDecoder().decodeStream(input);
      String? manifestJson;
      final extractedMap = <String, String>{};
      final timestamp = DateTime.now().millisecondsSinceEpoch;
      var counter = 0;

      final canonicalDestRoot =
          Directory(attachmentsDirPath).absolute.path;

      for (final entry in archive.files) {
        if (!entry.isFile) continue;
        final normalized = entry.name.replaceAll('\\', '/');
        if (normalized.contains('..') || normalized.startsWith('/')) {
          continue;
        }

        if (normalized == 'backup.json') {
          if (entry.size > maxJsonBytes) {
            throw const FormatException('backup.json troppo grande');
          }
          final bytes = entry.content as List<int>;
          manifestJson = utf8.decode(bytes);
          continue;
        }

        if (normalized.startsWith('attachments/')) {
          final safeBase = _sanitizeFileName(normalized);
          final outName = '${timestamp}_${counter++}_$safeBase';
          final destPath = p.join(canonicalDestRoot, outName);
          final outStream = OutputFileStream(destPath);
          try {
            entry.writeContent(outStream);
          } finally {
            outStream.closeSync();
          }
          extractedMap[normalized] = destPath;
        }
      }

      if (manifestJson == null || manifestJson.isEmpty) {
        throw const FormatException('Archivio non valido: backup.json mancante');
      }

      return _decodeManifestJson(manifestJson, extractedMap);
    } finally {
      input.closeSync();
    }
  }

  static ParsedBackupPayload _decodeManifestJson(
    String jsonString,
    Map<String, String> extractedAttachmentPaths,
  ) {
    final dynamic decodedRaw = jsonDecode(jsonString);
    if (decodedRaw is Map) {
      final decoded = Map<String, dynamic>.from(decodedRaw);
      final rawList = (decoded['items'] as List<dynamic>?) ?? const [];
      final rawCustomTags =
          (decoded['customTags'] as List<dynamic>?) ?? const [];
      return ParsedBackupPayload(
        rawItems: rawList,
        rawCustomTags: rawCustomTags,
        extractedAttachmentPaths: extractedAttachmentPaths,
      );
    } else if (decodedRaw is List) {
      return ParsedBackupPayload(
        rawItems: decodedRaw,
        rawCustomTags: const [],
        extractedAttachmentPaths: extractedAttachmentPaths,
      );
    } else {
      throw const FormatException('Formato backup non valido');
    }
  }
}
