import 'dart:async';
import 'package:flutter/foundation.dart';
import 'package:path/path.dart' as p;
import 'package:sqflite/sqflite.dart';
import '../models/memory_item.dart';

class MemoryStats {
  final int totalCount;
  final int pinnedCount;

  const MemoryStats({
    required this.totalCount,
    required this.pinnedCount,
  });
}

class DeduplicationIndex {
  final Set<String> ids;
  final Map<String, String> urlToId;
  final Map<String, String> titleContentToId;

  const DeduplicationIndex({
    required this.ids,
    required this.urlToId,
    required this.titleContentToId,
  });

  static String urlKey(MemoryItemType type, String url) =>
      '${type.name}|${url.trim()}';

  static String titleContentKey(
    MemoryItemType type,
    String title,
    String content,
  ) =>
      '${type.name}|${title.trim().toLowerCase()}|${content.trim()}';
}

class MemoryDatabase {
  static const String dbFileName = 'keep_in_mind.db';
  static const int _dbVersion = 1;

  final String? databasePathOverride;
  Database? _db;

  MemoryDatabase({this.databasePathOverride});

  bool get isOpen => _db != null && _db!.isOpen;

  Future<Database> open() async {
    if (_db != null && _db!.isOpen) return _db!;

    final String path;
    if (databasePathOverride != null) {
      path = databasePathOverride!;
    } else {
      final dbDir = await getDatabasesPath();
      path = p.join(dbDir, dbFileName);
    }

    _db = await openDatabase(
      path,
      version: _dbVersion,
      onConfigure: (db) async {
        await db.execute('PRAGMA foreign_keys = ON');
      },
      onOpen: (db) async {
        if (path != inMemoryDatabasePath) {
          try {
            await db.rawQuery('PRAGMA journal_mode = WAL');
          } catch (_) {}
        }
      },
      onCreate: (db, version) async {
        await db.execute('''
          CREATE TABLE IF NOT EXISTS memory_items (
            id TEXT PRIMARY KEY,
            type TEXT NOT NULL,
            title TEXT NOT NULL,
            content TEXT NOT NULL,
            url TEXT,
            domain TEXT,
            file_path TEXT,
            file_name TEXT,
            mime_type TEXT,
            file_size_bytes INTEGER,
            is_pinned INTEGER NOT NULL DEFAULT 0,
            created_at TEXT NOT NULL,
            source TEXT NOT NULL
          )
        ''');

        await db.execute('''
          CREATE INDEX IF NOT EXISTS idx_items_pinned_created
          ON memory_items (is_pinned DESC, created_at DESC)
        ''');
        await db.execute('''
          CREATE INDEX IF NOT EXISTS idx_items_type
          ON memory_items (type)
        ''');
        await db.execute('''
          CREATE INDEX IF NOT EXISTS idx_items_url
          ON memory_items (url)
        ''');

        await db.execute('''
          CREATE TABLE IF NOT EXISTS item_tags (
            item_id TEXT NOT NULL,
            tag TEXT NOT NULL,
            PRIMARY KEY (item_id, tag),
            FOREIGN KEY (item_id) REFERENCES memory_items(id) ON DELETE CASCADE
          )
        ''');
        await db.execute('''
          CREATE INDEX IF NOT EXISTS idx_item_tags_tag
          ON item_tags (tag)
        ''');

        await db.execute('''
          CREATE TABLE IF NOT EXISTS custom_tags (
            tag TEXT PRIMARY KEY
          )
        ''');
      },
    );

    return _db!;
  }

  Future<void> insertItem(MemoryItem item) async {
    final db = await open();
    await db.transaction((txn) async {
      await txn.insert(
        'memory_items',
        item.toDbRow(),
        conflictAlgorithm: ConflictAlgorithm.replace,
      );
      await txn.delete(
        'item_tags',
        where: 'item_id = ?',
        whereArgs: [item.id],
      );
      for (final tag in item.tags.toSet()) {
        final clean = tag.trim().toLowerCase();
        if (clean.isEmpty) continue;
        await txn.insert(
          'item_tags',
          {'item_id': item.id, 'tag': clean},
          conflictAlgorithm: ConflictAlgorithm.ignore,
        );
      }
    });
  }

  Future<void> insertItemsBatch(
    List<MemoryItem> items, {
    Iterable<String> customTags = const [],
  }) async {
    if (items.isEmpty && customTags.isEmpty) return;
    final db = await open();
    await db.transaction((txn) async {
      final batch = txn.batch();
      for (final tag in customTags) {
        final clean = tag.trim().toLowerCase();
        if (clean.isNotEmpty) {
          batch.insert(
            'custom_tags',
            {'tag': clean},
            conflictAlgorithm: ConflictAlgorithm.ignore,
          );
        }
      }
      for (final item in items) {
        batch.insert(
          'memory_items',
          item.toDbRow(),
          conflictAlgorithm: ConflictAlgorithm.replace,
        );
        batch.delete(
          'item_tags',
          where: 'item_id = ?',
          whereArgs: [item.id],
        );
        for (final tag in item.tags.toSet()) {
          final clean = tag.trim().toLowerCase();
          if (clean.isEmpty) continue;
          batch.insert(
            'item_tags',
            {'item_id': item.id, 'tag': clean},
            conflictAlgorithm: ConflictAlgorithm.ignore,
          );
        }
      }
      await batch.commit(noResult: true);
    });
  }

  Future<void> updateItem(MemoryItem item) async {
    await insertItem(item);
  }

  Future<void> updatePin(String id, bool isPinned) async {
    final db = await open();
    await db.update(
      'memory_items',
      {'is_pinned': isPinned ? 1 : 0},
      where: 'id = ?',
      whereArgs: [id],
    );
  }

  Future<void> deleteItem(String id) async {
    final db = await open();
    await db.delete(
      'memory_items',
      where: 'id = ?',
      whereArgs: [id],
    );
  }

  Future<List<String>> getAllAttachmentPaths() async {
    final db = await open();
    final rows = await db.query(
      'memory_items',
      columns: ['file_path'],
      where: 'file_path IS NOT NULL AND file_path != ""',
    );
    return rows
        .map((r) => r['file_path'] as String?)
        .whereType<String>()
        .toList();
  }

  Future<void> clearAllItems() async {
    final db = await open();
    await db.transaction((txn) async {
      await txn.delete('item_tags');
      await txn.delete('memory_items');
    });
  }

  Future<MemoryItem?> getById(String id) async {
    final db = await open();
    final rows = await db.query(
      'memory_items',
      where: 'id = ?',
      whereArgs: [id],
      limit: 1,
    );
    if (rows.isEmpty) return null;
    final tagRows = await db.query(
      'item_tags',
      columns: ['tag'],
      where: 'item_id = ?',
      whereArgs: [id],
    );
    final tags = tagRows.map((r) => r['tag'] as String).toList();
    return MemoryItem.fromDbRow(rows.first, tags);
  }

  Future<void> close() async {
    final db = _db;
    _db = null;
    if (db != null && db.isOpen) {
      await db.close();
    }
  }

  Future<List<MemoryItem>> queryItems({
    String searchQuery = '',
    MemoryItemType? typeFilter,
    String? tagFilter,
    bool onlyPinned = false,
    int limit = 60,
    int offset = 0,
  }) async {
    final db = await open();
    final whereClauses = <String>[];
    final whereArgs = <Object?>[];

    if (onlyPinned) {
      whereClauses.add('m.is_pinned = 1');
    }
    if (typeFilter != null) {
      whereClauses.add('m.type = ?');
      whereArgs.add(typeFilter.name);
    }
    if (tagFilter != null && tagFilter.trim().isNotEmpty) {
      final cleanTag = tagFilter.trim().toLowerCase();
      whereClauses.add(
        'EXISTS (SELECT 1 FROM item_tags t WHERE t.item_id = m.id AND t.tag = ?)',
      );
      whereArgs.add(cleanTag);
    }

    final q = searchQuery.trim().toLowerCase();
    if (q.isNotEmpty) {
      final cleanQ = q.startsWith('#') ? q.substring(1) : q;
      if (cleanQ.isNotEmpty) {
        final pattern = '%$cleanQ%';
        whereClauses.add('''
          (
            LOWER(m.title) LIKE ?
            OR LOWER(m.content) LIKE ?
            OR LOWER(COALESCE(m.domain, '')) LIKE ?
            OR LOWER(COALESCE(m.file_name, '')) LIKE ?
            OR EXISTS (
              SELECT 1 FROM item_tags t2
              WHERE t2.item_id = m.id AND LOWER(t2.tag) LIKE ?
            )
          )
        ''');
        whereArgs.addAll([pattern, pattern, pattern, pattern, pattern]);
      }
    }

    final whereSql =
        whereClauses.isEmpty ? '' : 'WHERE ${whereClauses.join(' AND ')}';

    final rows = await db.rawQuery(
      '''
      SELECT m.* FROM memory_items m
      $whereSql
      ORDER BY m.is_pinned DESC, m.created_at DESC
      LIMIT ? OFFSET ?
      ''',
      [...whereArgs, limit, offset],
    );

    return _attachTagsToRows(db, rows);
  }

  Future<List<MemoryItem>> getAllItems() async {
    final db = await open();
    final rows = await db.rawQuery('''
      SELECT * FROM memory_items
      ORDER BY is_pinned DESC, created_at DESC
    ''');
    return _attachTagsToRows(db, rows);
  }

  Future<List<MemoryItem>> getWidgetItems({
    int limit = 3,
    bool prioritizePinned = true,
    MemoryItemType? filterType,
    String? filterTag,
  }) async {
    final db = await open();
    final whereClauses = <String>[];
    final whereArgs = <Object?>[];

    if (filterTag != null && filterTag.trim().isNotEmpty) {
      whereClauses.add(
        'EXISTS (SELECT 1 FROM item_tags t WHERE t.item_id = m.id AND t.tag = ?)',
      );
      whereArgs.add(filterTag.trim().toLowerCase());
    } else if (filterType != null) {
      whereClauses.add('m.type = ?');
      whereArgs.add(filterType.name);
    }

    final whereSql =
        whereClauses.isEmpty ? '' : 'WHERE ${whereClauses.join(' AND ')}';
    final orderBy = prioritizePinned
        ? 'm.is_pinned DESC, m.created_at DESC'
        : 'm.created_at DESC';

    final rows = await db.rawQuery(
      '''
      SELECT m.* FROM memory_items m
      $whereSql
      ORDER BY $orderBy
      LIMIT ?
      ''',
      [...whereArgs, limit.clamp(1, 5)],
    );

    return _attachTagsToRows(db, rows);
  }

  Future<MemoryStats> getStats() async {
    final db = await open();
    final rows = await db.rawQuery('''
      SELECT
        COUNT(*) AS total_count,
        COALESCE(SUM(CASE WHEN is_pinned = 1 THEN 1 ELSE 0 END), 0) AS pinned_count
      FROM memory_items
    ''');
    if (rows.isEmpty) {
      return const MemoryStats(totalCount: 0, pinnedCount: 0);
    }
    final row = rows.first;
    return MemoryStats(
      totalCount: (row['total_count'] as num?)?.toInt() ?? 0,
      pinnedCount: (row['pinned_count'] as num?)?.toInt() ?? 0,
    );
  }

  Future<Set<String>> getAllTags() async {
    final db = await open();
    final rows = await db.rawQuery('''
      SELECT tag FROM custom_tags
      UNION
      SELECT DISTINCT tag FROM item_tags
    ''');
    return rows
        .map((r) => (r['tag'] as String?)?.trim().toLowerCase() ?? '')
        .where((t) => t.isNotEmpty)
        .toSet();
  }

  Future<void> addCustomTags(Iterable<String> tags) async {
    if (tags.isEmpty) return;
    final db = await open();
    await db.transaction((txn) async {
      final batch = txn.batch();
      for (final tag in tags) {
        final clean = tag.trim().toLowerCase();
        if (clean.isNotEmpty) {
          batch.insert(
            'custom_tags',
            {'tag': clean},
            conflictAlgorithm: ConflictAlgorithm.ignore,
          );
        }
      }
      await batch.commit(noResult: true);
    });
  }

  Future<DeduplicationIndex> loadDeduplicationIndex() async {
    final db = await open();
    final rows = await db.query(
      'memory_items',
      columns: ['id', 'type', 'url', 'title', 'content'],
    );
    final ids = <String>{};
    final urlToId = <String, String>{};
    final titleContentToId = <String, String>{};

    for (final row in rows) {
      final id = row['id'] as String? ?? '';
      if (id.isEmpty) continue;
      final type = MemoryItemType.fromString(row['type'] as String?);
      final url = row['url'] as String?;
      final title = row['title'] as String? ?? '';
      final content = row['content'] as String? ?? '';

      ids.add(id);
      if (url != null && url.trim().isNotEmpty) {
        urlToId.putIfAbsent(DeduplicationIndex.urlKey(type, url), () => id);
      }
      titleContentToId.putIfAbsent(
        DeduplicationIndex.titleContentKey(type, title, content),
        () => id,
      );
    }

    return DeduplicationIndex(
      ids: ids,
      urlToId: urlToId,
      titleContentToId: titleContentToId,
    );
  }

  Future<int> mergeTagsForItem(String itemId, List<String> newTags) async {
    if (newTags.isEmpty) return 0;
    final db = await open();
    final existingRows = await db.query(
      'item_tags',
      columns: ['tag'],
      where: 'item_id = ?',
      whereArgs: [itemId],
    );
    final existing =
        existingRows.map((r) => (r['tag'] as String).toLowerCase()).toSet();
    final toAdd = newTags
        .map((t) => t.trim().toLowerCase())
        .where((t) => t.isNotEmpty && !existing.contains(t))
        .toSet();
    if (toAdd.isEmpty) return 0;

    await db.transaction((txn) async {
      final batch = txn.batch();
      for (final t in toAdd) {
        batch.insert(
          'item_tags',
          {'item_id': itemId, 'tag': t},
          conflictAlgorithm: ConflictAlgorithm.ignore,
        );
      }
      await batch.commit(noResult: true);
    });
    return toAdd.length;
  }

  Future<List<MemoryItem>> _attachTagsToRows(
    Database db,
    List<Map<String, Object?>> rows,
  ) async {
    if (rows.isEmpty) return const [];

    final ids = rows.map((r) => r['id'] as String).toList();
    final tagsByItemId = <String, List<String>>{};

    const chunkSize = 500;
    for (var i = 0; i < ids.length; i += chunkSize) {
      final chunk = ids.sublist(
        i,
        i + chunkSize > ids.length ? ids.length : i + chunkSize,
      );
      final placeholders = List.filled(chunk.length, '?').join(',');
      final tagRows = await db.rawQuery(
        'SELECT item_id, tag FROM item_tags WHERE item_id IN ($placeholders)',
        chunk,
      );
      for (final tr in tagRows) {
        final itemId = tr['item_id'] as String;
        final tag = tr['tag'] as String;
        (tagsByItemId[itemId] ??= []).add(tag);
      }
    }

    return rows.map((row) {
      final id = row['id'] as String;
      return MemoryItem.fromDbRow(row, tagsByItemId[id] ?? const []);
    }).toList();
  }

  @visibleForTesting
  Future<void> rawInsertForTest(MemoryItem item) => insertItem(item);
}
