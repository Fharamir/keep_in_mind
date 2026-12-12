import 'dart:async';
import 'dart:convert';
import 'dart:isolate';
import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'package:uuid/uuid.dart';
import '../l10n/app_localizations.dart';
import '../models/memory_item.dart';
import '../utils/local_file_helper.dart';
import '../utils/tag_helper.dart';
import 'backup_service.dart';
import 'memory_database.dart';
import 'widget_sync_service.dart';

class StorageService extends ChangeNotifier {
  static const String _itemsStorageKey = 'kim_memory_items_v1';
  static const String _widgetConfigKey = 'kim_widget_config_v1';
  static const String _seededKey = 'kim_initial_seed_v1';
  static const String _confirmDeleteKey = 'kim_confirm_delete_v1';
  static const String _customTagsKey = 'kim_custom_tags_v1';
  static const String _maxAudioDurationKey = 'kim_max_audio_seconds_v1';
  static const String _maxFileSizeKey = 'kim_max_file_size_mb_v1';
  static const String _languageOverrideKey = 'kim_language_override_v1';

  static const int pageSize = 60;

  /// Available options for max audio recording duration in seconds (0 = no limit).
  static const List<int> audioDurationOptionsSeconds = [
    60,
    120,
    300,
    600,
    1800,
    3600,
    0,
  ];

  /// Available options for max file attachment size in MB (0 = no limit).
  static const List<int> fileSizeOptionsMb = [
    5,
    20,
    50,
    200,
    0,
  ];

  static String formatAudioDurationOption(int seconds, [AppLocalizations? l10n]) {
    switch (seconds) {
      case 60:
        return '1m';
      case 120:
        return '2m';
      case 300:
        return '5m';
      case 600:
        return '10m';
      case 1800:
        return '30m';
      case 3600:
        return '1h';
      case 0:
      default:
        return l10n?.optionNoLimit ?? 'No limit';
    }
  }

  static String formatFileSizeOption(int megabytes, [AppLocalizations? l10n]) {
    switch (megabytes) {
      case 5:
        return '5M';
      case 20:
        return '20M';
      case 50:
        return '50M';
      case 200:
        return '200M';
      case 0:
      default:
        return l10n?.optionNoLimit ?? 'No limit';
    }
  }

  final Uuid _uuid = const Uuid();
  final MemoryDatabase _db;
  final bool _useDatabase;
  SharedPreferences? _prefs;

  StorageService({
    MemoryDatabase? database,
    bool? useDatabase,
  })  : _db = database ?? MemoryDatabase(),
        _useDatabase = useDatabase ?? !kIsWeb;

  List<MemoryItem> _items = [];
  List<MemoryItem> _widgetItems = [];
  int _totalItemsCount = 0;
  int _pinnedCount = 0;
  bool _hasMoreItems = false;
  bool _isLoadingMore = false;
  Timer? _searchDebounce;

  final Set<String> _customTags = {};
  WidgetConfig _widgetConfig = const WidgetConfig(
    maxItems: 3,
    prioritizePinned: true,
    showTags: true,
  );

  String _searchQuery = '';
  MemoryItemType? _selectedTypeFilter;
  String? _selectedTagFilter;
  bool _onlyPinnedFilter = false;
  bool _confirmBeforeDelete = true;
  int _maxAudioDurationSeconds = 300; // Default: 5min
  int _maxFileSizeMb = 0; // Default: no limit (0)
  String? _languageOverride;
  bool _isLoaded = false;

  List<MemoryItem> get allItems => List.unmodifiable(_items);
  int get totalItemsCount => _useDatabase ? _totalItemsCount : _items.length;
  int get pinnedCount => _useDatabase
      ? _pinnedCount
      : _items.where((item) => item.isPinned).length;
  bool get hasMoreItems => _useDatabase ? _hasMoreItems : false;
  bool get isLoadingMore => _isLoadingMore;
  WidgetConfig get widgetConfig => _widgetConfig;
  String get searchQuery => _searchQuery;
  MemoryItemType? get selectedTypeFilter => _selectedTypeFilter;
  String? get selectedTagFilter => _selectedTagFilter;
  bool get onlyPinnedFilter => _onlyPinnedFilter;
  bool get confirmBeforeDelete => _confirmBeforeDelete;
  int get maxAudioDurationSeconds => _maxAudioDurationSeconds;
  int get maxFileSizeMb => _maxFileSizeMb;
  int? get maxFileSizeBytes =>
      _maxFileSizeMb > 0 ? _maxFileSizeMb * 1024 * 1024 : null;
  String? get languageOverride => _languageOverride;
  AppLanguage get effectiveLanguage =>
      AppLanguage.resolve(overrideCode: _languageOverride);
  Locale get effectiveLocale => Locale(effectiveLanguage.code);
  AppLocalizations get l10n => AppLocalizations(effectiveLanguage);
  bool get isLoaded => _isLoaded;

  /// Sets or clears user language override (null = auto system / fallback).
  Future<void> setLanguageOverride(String? languageCode) async {
    _languageOverride = (languageCode != null && languageCode.isNotEmpty)
        ? languageCode.toLowerCase()
        : null;
    final prefs = _prefs ?? await SharedPreferences.getInstance();
    _prefs = prefs;
    if (_languageOverride != null) {
      await prefs.setString(_languageOverrideKey, _languageOverride!);
    } else {
      await prefs.remove(_languageOverrideKey);
    }
    notifyListeners();
    await _syncWidget();
  }

  /// Items selected for the home screen widget.
  List<MemoryItem> get widgetItems => _useDatabase
      ? List.unmodifiable(_widgetItems)
      : WidgetSyncService.selectWidgetItems(_items, _widgetConfig);

  static const List<String> defaultTags = [
    'immagine',
    'nota',
    'link',
    'audio',
    'file',
  ];
  static const Set<String> _deprecatedSeedTags = {'privacy', 'locale', 'guida'};

  /// All unique tags in the local library, including defaults.
  List<String> get availableTags {
    final tagSet = <String>{...defaultTags, ..._customTags};
    if (!_useDatabase) {
      for (final item in _items) {
        for (final tag in item.tags) {
          if (!_deprecatedSeedTags.contains(tag)) {
            tagSet.add(tag);
          }
        }
      }
    }
    return tagSet.toList();
  }

  /// Filtered and sorted items for the main feed.
  List<MemoryItem> get filteredItems {
    if (_useDatabase) {
      return List.unmodifiable(_items);
    }
    final q = _searchQuery.trim().toLowerCase();
    final filtered = _items.where((item) {
      if (_onlyPinnedFilter && !item.isPinned) return false;
      if (_selectedTypeFilter != null && item.type != _selectedTypeFilter) {
        return false;
      }
      if (_selectedTagFilter != null &&
          !TagVisuals.itemHasTag(item, _selectedTagFilter!)) {
        return false;
      }
      if (q.isNotEmpty) {
        final cleanQ = q.startsWith('#') ? q.substring(1) : q;
        final inTitle = item.title.toLowerCase().contains(cleanQ);
        final inContent = item.content.toLowerCase().contains(cleanQ);
        final inDomain = (item.domain ?? '').toLowerCase().contains(cleanQ);
        final inFile = (item.fileName ?? '').toLowerCase().contains(cleanQ);
        final inTags = TagVisuals.effectiveTagsForItem(item)
            .any((t) => t.toLowerCase().contains(cleanQ));
        return inTitle || inContent || inDomain || inFile || inTags;
      }
      return true;
    }).toList();

    filtered.sort((a, b) {
      if (a.isPinned != b.isPinned) {
        return a.isPinned ? -1 : 1;
      }
      return b.createdAt.compareTo(a.createdAt);
    });

    return filtered;
  }

  Future<void> _syncWidget() async {
    if (_useDatabase) {
      if (!_db.isOpen) return;
      try {
        _widgetItems = await _db.getWidgetItems(
          limit: _widgetConfig.maxItems,
          prioritizePinned: _widgetConfig.prioritizePinned,
          filterType: _widgetConfig.filterType,
          filterTag: _widgetConfig.filterTag,
        );
        await WidgetSyncService.syncWidgetPayload(
          widgetItems: _widgetItems,
          totalCount: _totalItemsCount,
          config: _widgetConfig,
          l10n: l10n,
        );
      } catch (_) {}
    } else {
      await WidgetSyncService.syncWidget(
        allItems: _items,
        config: _widgetConfig,
        l10n: l10n,
      );
    }
  }

  Future<void> init({bool seedIfFirstRun = true}) async {
    _prefs = await SharedPreferences.getInstance();
    _loadPrefsSettings();
    if (_useDatabase) {
      await _db.open();
      await _migrateFromPrefsIfNeeded(seedIfFirstRun: seedIfFirstRun);
      await _refreshFromDatabase(resetPagination: true);
    } else {
      _loadLegacyItemsFromPrefs(seedIfFirstRun: seedIfFirstRun);
    }
    _isLoaded = true;
    notifyListeners();
    unawaited(_syncWidget());
  }

  /// Reloads items from disk to sync background changes.
  Future<void> reloadFromDisk() async {
    final prefs = _prefs ?? await SharedPreferences.getInstance();
    _prefs = prefs;
    await prefs.reload();
    _loadPrefsSettings();
    if (_useDatabase) {
      await _refreshFromDatabase(resetPagination: true);
    } else {
      _loadLegacyItemsFromPrefs(seedIfFirstRun: false);
    }
    notifyListeners();
    unawaited(_syncWidget());
  }

  Future<void> loadMore() async {
    if (!_useDatabase || !_hasMoreItems || _isLoadingMore) return;
    _isLoadingMore = true;
    notifyListeners();
    try {
      final nextPage = await _db.queryItems(
        searchQuery: _searchQuery,
        typeFilter: _selectedTypeFilter,
        tagFilter: _selectedTagFilter,
        onlyPinned: _onlyPinnedFilter,
        limit: pageSize,
        offset: _items.length,
      );
      _items = [..._items, ...nextPage];
      _hasMoreItems = nextPage.length == pageSize;
    } finally {
      _isLoadingMore = false;
      notifyListeners();
    }
  }

  Future<void> _refreshFromDatabase({required bool resetPagination}) async {
    final limit = resetPagination
        ? pageSize
        : (_items.length > pageSize ? _items.length : pageSize);
    final results = await Future.wait([
      _db.queryItems(
        searchQuery: _searchQuery,
        typeFilter: _selectedTypeFilter,
        tagFilter: _selectedTagFilter,
        onlyPinned: _onlyPinnedFilter,
        limit: limit,
        offset: 0,
      ),
      _db.getStats(),
      _db.getAllTags(),
      _db.getWidgetItems(
        limit: _widgetConfig.maxItems,
        prioritizePinned: _widgetConfig.prioritizePinned,
        filterType: _widgetConfig.filterType,
        filterTag: _widgetConfig.filterTag,
      ),
    ]);

    _items = results[0] as List<MemoryItem>;
    _hasMoreItems = _items.length >= limit &&
        (_items.length % pageSize == 0 || !resetPagination);
    if (resetPagination) {
      _hasMoreItems = _items.length == pageSize;
    }
    final stats = results[1] as MemoryStats;
    _totalItemsCount = stats.totalCount;
    _pinnedCount = stats.pinnedCount;

    final dbTags = results[2] as Set<String>;
    _customTags.clear();
    for (final t in dbTags) {
      if (!_deprecatedSeedTags.contains(t) && !defaultTags.contains(t)) {
        _customTags.add(t);
      }
    }
    _widgetItems = results[3] as List<MemoryItem>;
  }

  void _loadPrefsSettings() {
    final prefs = _prefs;
    if (prefs == null) return;

    _languageOverride = prefs.getString(_languageOverrideKey);
    _confirmBeforeDelete = prefs.getBool(_confirmDeleteKey) ?? true;

    final savedAudio = prefs.getInt(_maxAudioDurationKey);
    if (savedAudio != null && audioDurationOptionsSeconds.contains(savedAudio)) {
      _maxAudioDurationSeconds = savedAudio;
    } else {
      _maxAudioDurationSeconds = 300;
    }

    final savedFile = prefs.getInt(_maxFileSizeKey);
    if (savedFile != null && fileSizeOptionsMb.contains(savedFile)) {
      _maxFileSizeMb = savedFile;
    } else {
      _maxFileSizeMb = 0;
    }

    final rawCustomTags = prefs.getStringList(_customTagsKey);
    if (rawCustomTags != null) {
      _customTags.clear();
      for (final t in rawCustomTags) {
        final clean = t.trim().toLowerCase();
        if (clean.isNotEmpty && !_deprecatedSeedTags.contains(clean)) {
          _customTags.add(clean);
        }
      }
    }

    final rawConfig = prefs.getString(_widgetConfigKey);
    if (rawConfig != null && rawConfig.isNotEmpty) {
      try {
        _widgetConfig = WidgetConfig.fromJson(
          jsonDecode(rawConfig) as Map<String, dynamic>,
        );
      } catch (_) {}
    }
  }

  Future<void> _migrateFromPrefsIfNeeded({required bool seedIfFirstRun}) async {
    final prefs = _prefs;
    if (prefs == null) return;

    final rawItems = prefs.getString(_itemsStorageKey);
    if (rawItems != null && rawItems.isNotEmpty) {
      try {
        final decoded = jsonDecode(rawItems) as List<dynamic>;
        final migratedItems = <MemoryItem>[];
        for (final entry in decoded) {
          if (entry is! Map) continue;
          var item = MemoryItem.fromJson(Map<String, dynamic>.from(entry));
          if (item.tags.any(_deprecatedSeedTags.contains)) {
            item = item.copyWith(
              tags: item.tags
                  .where((t) => !_deprecatedSeedTags.contains(t))
                  .toList(),
            );
          }

          // Convert legacy base64Data to real file on disk if filePath is missing
          String? safePath = item.filePath;
          if ((safePath == null || safePath.isEmpty) &&
              item.base64Data != null &&
              item.base64Data!.isNotEmpty) {
            try {
              final bytes = base64Decode(item.base64Data!);
              safePath = await LocalFileHelper.persistFileLocally(
                bytes: bytes,
                fileName: item.fileName ?? 'restored_attachment',
              );
            } catch (_) {}
          }

          migratedItems.add(
            item.copyWith(
              filePath: safePath,
              base64Data: null,
            ),
          );
        }
        await _db.insertItemsBatch(migratedItems, customTags: _customTags);
        await prefs.remove(_itemsStorageKey);
        await prefs.setBool(_seededKey, true);
      } catch (_) {}
      return;
    }

    final stats = await _db.getStats();
    if (stats.totalCount == 0 &&
        seedIfFirstRun &&
        !(prefs.getBool(_seededKey) ?? false)) {
      final welcome = _createWelcomeItems();
      await _db.insertItemsBatch(welcome, customTags: _customTags);
      await prefs.setBool(_seededKey, true);
    }
  }

  void _loadLegacyItemsFromPrefs({required bool seedIfFirstRun}) {
    final prefs = _prefs;
    if (prefs == null) return;

    final rawItems = prefs.getString(_itemsStorageKey);
    if (rawItems != null && rawItems.isNotEmpty) {
      try {
        final decoded = jsonDecode(rawItems) as List<dynamic>;
        bool hadDeprecatedTags = false;
        _items = decoded.map((e) {
          final item = MemoryItem.fromJson(e as Map<String, dynamic>);
          if (item.tags.any(_deprecatedSeedTags.contains)) {
            hadDeprecatedTags = true;
            return item.copyWith(
              tags: item.tags
                  .where((t) => !_deprecatedSeedTags.contains(t))
                  .toList(),
            );
          }
          return item;
        }).toList();
        if (hadDeprecatedTags) {
          _saveItemsToPrefs();
        }
      } catch (_) {
        _items = [];
      }
    } else if (seedIfFirstRun && !(prefs.getBool(_seededKey) ?? false)) {
      _items = _createWelcomeItems();
      prefs.setBool(_seededKey, true);
      _saveItemsToPrefs();
    }
  }

  Future<void> _saveItemsToPrefs() async {
    final prefs = _prefs;
    if (prefs == null) return;
    if (!_useDatabase) {
      final encoded = jsonEncode(_items.map((e) => e.toJson()).toList());
      await prefs.setString(_itemsStorageKey, encoded);
    }
    await prefs.setStringList(_customTagsKey, _customTags.toList());
    unawaited(_syncWidget());
  }

  Future<MemoryItem> addSharedOrManualItem({
    String? rawText,
    String? rawSubject,
    String? filePath,
    String? fileName,
    String? mimeType,
    int? fileSizeBytes,
    Uint8List? fileBytes,
    String? base64Data,
    List<String>? customTags,
    bool isPinned = false,
    String source = 'Share to Self',
  }) async {
    String? persistedPath = filePath;
    int? resolvedSize = fileSizeBytes;

    final effectiveName = fileName ??
        (filePath != null ? filePath.split(RegExp(r'[/\\]')).last : 'allegato');

    if ((filePath != null && filePath.isNotEmpty) ||
        (fileBytes != null && fileBytes.isNotEmpty)) {
      persistedPath = await LocalFileHelper.persistFileLocally(
        sourcePath: filePath,
        bytes: fileBytes,
        fileName: effectiveName,
      );
      resolvedSize ??=
          fileBytes?.length ?? await LocalFileHelper.getFileSize(persistedPath);
    } else if (base64Data != null && base64Data.isNotEmpty) {
      try {
        final decodedBytes = base64Decode(base64Data);
        persistedPath = await LocalFileHelper.persistFileLocally(
          bytes: decodedBytes,
          fileName: effectiveName,
        );
        resolvedSize ??= decodedBytes.length;
      } catch (_) {}
    }

    final item = MemoryItem.fromSharedPayload(
      id: _uuid.v4(),
      rawText: rawText,
      rawSubject: rawSubject,
      filePath: persistedPath,
      fileName: fileName,
      mimeType: mimeType,
      fileSizeBytes: resolvedSize,
      customTags: customTags,
      isPinned: isPinned,
      source: source,
    );

    if (_useDatabase) {
      final newCustomTags = item.tags
          .where((t) => !defaultTags.contains(t) && !_deprecatedSeedTags.contains(t))
          .toList();
      await _db.insertItem(item);
      if (newCustomTags.isNotEmpty) {
        await _db.addCustomTags(newCustomTags);
      }
      await _refreshFromDatabase(resetPagination: false);
      notifyListeners();
      unawaited(_syncWidget());
    } else {
      _items.insert(0, item);
      notifyListeners();
      await _saveItemsToPrefs();
    }
    return item;
  }

  Future<void> updateItem(MemoryItem updated) async {
    if (_useDatabase) {
      final previous = await _db.getById(updated.id);
      if (previous == null) return;
      if (previous.filePath != null &&
          previous.filePath!.isNotEmpty &&
          updated.filePath == null) {
        await LocalFileHelper.deleteLocalFile(previous.filePath);
      }
      await _db.updateItem(updated);
      final newCustomTags = updated.tags
          .where((t) => !defaultTags.contains(t) && !_deprecatedSeedTags.contains(t))
          .toList();
      if (newCustomTags.isNotEmpty) {
        await _db.addCustomTags(newCustomTags);
      }
      await _refreshFromDatabase(resetPagination: false);
      notifyListeners();
      unawaited(_syncWidget());
      return;
    }

    final index = _items.indexWhere((e) => e.id == updated.id);
    if (index == -1) return;
    final previous = _items[index];
    if (previous.filePath != null &&
        previous.filePath!.isNotEmpty &&
        updated.filePath == null) {
      await LocalFileHelper.deleteLocalFile(previous.filePath);
    }
    _items[index] = updated;
    notifyListeners();
    await _saveItemsToPrefs();
  }

  Future<void> setConfirmBeforeDelete(bool value) async {
    if (_confirmBeforeDelete == value) return;
    _confirmBeforeDelete = value;
    notifyListeners();
    final prefs = _prefs;
    if (prefs != null) {
      await prefs.setBool(_confirmDeleteKey, value);
    }
  }

  Future<void> setMaxAudioDurationSeconds(int seconds) async {
    if (_maxAudioDurationSeconds == seconds) return;
    _maxAudioDurationSeconds = seconds;
    notifyListeners();
    final prefs = _prefs;
    if (prefs != null) {
      await prefs.setInt(_maxAudioDurationKey, seconds);
    }
  }

  Future<void> setMaxFileSizeMb(int megabytes) async {
    if (_maxFileSizeMb == megabytes) return;
    _maxFileSizeMb = megabytes;
    notifyListeners();
    final prefs = _prefs;
    if (prefs != null) {
      await prefs.setInt(_maxFileSizeKey, megabytes);
    }
  }

  Future<void> togglePin(String id) async {
    if (_useDatabase) {
      final current = await _db.getById(id);
      if (current == null) return;
      await _db.updatePin(id, !current.isPinned);
      await _refreshFromDatabase(resetPagination: false);
      notifyListeners();
      unawaited(_syncWidget());
      return;
    }

    final index = _items.indexWhere((e) => e.id == id);
    if (index == -1) return;
    final current = _items[index];
    _items[index] = current.copyWith(isPinned: !current.isPinned);
    notifyListeners();
    await _saveItemsToPrefs();
  }

  Future<void> deleteItem(String id) async {
    if (_useDatabase) {
      final existing = await _db.getById(id);
      if (existing == null) return;
      await _db.deleteItem(id);
      if (existing.filePath != null) {
        await LocalFileHelper.deleteLocalFile(existing.filePath);
      }
      await _refreshFromDatabase(resetPagination: false);
      notifyListeners();
      unawaited(_syncWidget());
      return;
    }

    final index = _items.indexWhere((e) => e.id == id);
    if (index == -1) return;
    final removed = _items.removeAt(index);
    notifyListeners();
    if (removed.filePath != null) {
      await LocalFileHelper.deleteLocalFile(removed.filePath);
    }
    await _saveItemsToPrefs();
  }

  Future<void> clearAllItems() async {
    if (_useDatabase) {
      final paths = await _db.getAllAttachmentPaths();
      for (final path in paths) {
        await LocalFileHelper.deleteLocalFile(path);
      }
      await _db.clearAllItems();
      _items = [];
      _totalItemsCount = 0;
      _pinnedCount = 0;
      _hasMoreItems = false;
      _widgetItems = [];
      notifyListeners();
      unawaited(_syncWidget());
      return;
    }

    for (final item in _items) {
      if (item.filePath != null) {
        await LocalFileHelper.deleteLocalFile(item.filePath);
      }
    }
    _items.clear();
    notifyListeners();
    await _saveItemsToPrefs();
  }

  MemoryItem? getById(String id) {
    for (final item in _items) {
      if (item.id == id) return item;
    }
    return null;
  }

  Future<MemoryItem?> fetchById(String id) async {
    final inMem = getById(id);
    if (inMem != null) return inMem;
    if (_useDatabase) {
      return _db.getById(id);
    }
    return null;
  }

  Future<void> updateWidgetConfig(WidgetConfig newConfig) async {
    _widgetConfig = newConfig;
    notifyListeners();
    final prefs = _prefs;
    if (prefs != null) {
      await prefs.setString(_widgetConfigKey, newConfig.toJsonString());
    }
    unawaited(_syncWidget());
  }

  void setSearchQuery(String query) {
    if (_searchQuery == query) return;
    _searchQuery = query;
    notifyListeners();
    if (_useDatabase) {
      _searchDebounce?.cancel();
      _searchDebounce = Timer(const Duration(milliseconds: 220), () async {
        await _refreshFromDatabase(resetPagination: true);
        notifyListeners();
      });
    }
  }

  void setTypeFilter(MemoryItemType? type) {
    _selectedTypeFilter = type;
    if (_useDatabase) {
      _refreshFromDatabase(resetPagination: true).then((_) => notifyListeners());
    } else {
      notifyListeners();
    }
  }

  void setTagFilter(String? tag) {
    _selectedTagFilter = tag;
    if (_useDatabase) {
      _refreshFromDatabase(resetPagination: true).then((_) => notifyListeners());
    } else {
      notifyListeners();
    }
  }

  void setOnlyPinnedFilter(bool value) {
    _onlyPinnedFilter = value;
    if (_useDatabase) {
      _refreshFromDatabase(resetPagination: true).then((_) => notifyListeners());
    } else {
      notifyListeners();
    }
  }

  void resetFilters() {
    _searchQuery = '';
    _selectedTypeFilter = null;
    _selectedTagFilter = null;
    _onlyPinnedFilter = false;
    _searchDebounce?.cancel();
    if (_useDatabase) {
      _refreshFromDatabase(resetPagination: true).then((_) => notifyListeners());
    } else {
      notifyListeners();
    }
  }

  @override
  void dispose() {
    _searchDebounce?.cancel();
    super.dispose();
  }

  Future<void> closeDatabase() => _db.close();

  /// Exports the entire library + attachments into a `.zip` file.
  Future<String> exportBackupZipFile() async {
    final itemsToExport = _useDatabase ? await _db.getAllItems() : _items;
    return BackupService.exportBackupZip(
      items: itemsToExport,
      widgetConfig: _widgetConfig,
      customTags: _customTags.toList(),
    );
  }

  /// Imports a `.zip` or `.json` backup file using background Isolate parsing
  /// and O(1) deduplication + SQLite batch insert.
  Future<Map<String, int>> importBackupFromFile(String filePath) async {
    final parsed = await BackupService.parseBackupFile(filePath);
    return _applyParsedBackupPayload(parsed);
  }

  Future<Map<String, int>> importBackupJson(String jsonString) async {
    if (jsonString.length > BackupService.maxJsonBytes) {
      throw const FormatException('File o contenuto JSON troppo grande');
    }

    final dynamic decodedRaw = await Isolate.run(() => jsonDecode(jsonString));
    final List<dynamic> rawList;
    final List<dynamic> rawCustomTags;

    if (decodedRaw is Map) {
      final decoded = Map<String, dynamic>.from(decodedRaw);
      rawList = (decoded['items'] as List<dynamic>?) ?? const [];
      rawCustomTags = (decoded['customTags'] as List<dynamic>?) ?? const [];
    } else if (decodedRaw is List) {
      rawList = decodedRaw;
      rawCustomTags = const [];
    } else {
      throw const FormatException(
        'Formato JSON non valido (previsto oggetto o lista)',
      );
    }

    return _applyParsedBackupPayload(
      ParsedBackupPayload(
        rawItems: rawList,
        rawCustomTags: rawCustomTags,
      ),
    );
  }

  Future<Map<String, int>> _applyParsedBackupPayload(
    ParsedBackupPayload payload,
  ) async {
    int addedCount = 0;
    int mergedTagsCount = 0;
    int skippedDuplicates = 0;

    final newCustomTags = <String>{};
    for (final t in payload.rawCustomTags) {
      final clean = t?.toString().trim().toLowerCase() ?? '';
      if (clean.isNotEmpty &&
          clean.length <= 40 &&
          !defaultTags.contains(clean) &&
          !_deprecatedSeedTags.contains(clean)) {
        if (_customTags.add(clean)) {
          newCustomTags.add(clean);
          mergedTagsCount++;
        }
      }
    }

    final DeduplicationIndex dedupIndex = _useDatabase
        ? await _db.loadDeduplicationIndex()
        : _buildInMemoryDedupIndex();

    final toInsert = <MemoryItem>[];

    for (final raw in payload.rawItems) {
      if (raw is! Map) continue;
      try {
        final rawMap = Map<String, dynamic>.from(raw);
        final importedItem = MemoryItem.fromJson(rawMap);
        if (importedItem.id.isEmpty && importedItem.title.isEmpty) continue;

        String? safeFilePath;
        final relPath = rawMap['attachmentRelPath']?.toString();
        if (relPath != null &&
            payload.extractedAttachmentPaths.containsKey(relPath)) {
          safeFilePath = payload.extractedAttachmentPaths[relPath];
        } else if (importedItem.filePath != null &&
            importedItem.filePath!.isNotEmpty) {
          final isSafe =
              await LocalFileHelper.isSafeAttachmentPath(importedItem.filePath);
          if (isSafe) {
            safeFilePath = importedItem.filePath;
          }
        }
        if (safeFilePath == null &&
            importedItem.base64Data != null &&
            importedItem.base64Data!.isNotEmpty) {
          try {
            final bytes = base64Decode(importedItem.base64Data!);
            final name = importedItem.fileName ?? 'restored_attachment';
            safeFilePath = await LocalFileHelper.persistFileLocally(
              bytes: bytes,
              fileName: name,
            );
          } catch (_) {}
        }

        final cleanTags = importedItem.tags
            .map((e) => e.trim().toLowerCase())
            .where((e) =>
                e.isNotEmpty &&
                e.length <= 40 &&
                !_deprecatedSeedTags.contains(e))
            .take(20)
            .toList();

        for (final tag in cleanTags) {
          if (!defaultTags.contains(tag) && _customTags.add(tag)) {
            newCustomTags.add(tag);
            mergedTagsCount++;
          }
        }

        final fixedItem = importedItem.copyWith(
          id: importedItem.id.isEmpty ? _uuid.v4() : importedItem.id,
          tags: cleanTags,
          filePath: safeFilePath,
          base64Data: null,
          clearAttachment: safeFilePath == null &&
              importedItem.filePath != null &&
              (importedItem.base64Data == null ||
                  importedItem.base64Data!.isEmpty),
        );

        final duplicateId = _findDuplicateId(dedupIndex, fixedItem);
        if (duplicateId != null) {
          if (_useDatabase) {
            mergedTagsCount +=
                await _db.mergeTagsForItem(duplicateId, fixedItem.tags);
          } else {
            final idx = _items.indexWhere((e) => e.id == duplicateId);
            if (idx != -1) {
              final current = _items[idx];
              final mergedTags = {...current.tags, ...fixedItem.tags}.toList();
              if (mergedTags.length > current.tags.length) {
                _items[idx] = current.copyWith(tags: mergedTags);
                mergedTagsCount++;
              }
            }
          }
          skippedDuplicates++;
        } else {
          _registerInDedupIndex(dedupIndex, fixedItem);
          toInsert.add(fixedItem);
          addedCount++;
        }
      } catch (_) {
        continue;
      }
    }

    if (toInsert.isNotEmpty || mergedTagsCount > 0) {
      if (_useDatabase) {
        await _db.insertItemsBatch(toInsert, customTags: newCustomTags);
        await _refreshFromDatabase(resetPagination: true);
        notifyListeners();
        unawaited(_syncWidget());
      } else {
        _items.addAll(toInsert);
        _items.sort((a, b) {
          if (a.isPinned != b.isPinned) {
            return a.isPinned ? -1 : 1;
          }
          return b.createdAt.compareTo(a.createdAt);
        });
        notifyListeners();
        await _saveItemsToPrefs();
      }
    }

    return {
      'addedCount': addedCount,
      'mergedTagsCount': mergedTagsCount,
      'skippedDuplicates': skippedDuplicates,
    };
  }

  String? _findDuplicateId(DeduplicationIndex index, MemoryItem item) {
    if (index.ids.contains(item.id)) return item.id;
    if (item.url != null && item.url!.trim().isNotEmpty) {
      final byUrl =
          index.urlToId[DeduplicationIndex.urlKey(item.type, item.url!)];
      if (byUrl != null) return byUrl;
    }
    return index.titleContentToId[DeduplicationIndex.titleContentKey(
      item.type,
      item.title,
      item.content,
    )];
  }

  void _registerInDedupIndex(DeduplicationIndex index, MemoryItem item) {
    index.ids.add(item.id);
    if (item.url != null && item.url!.trim().isNotEmpty) {
      index.urlToId[DeduplicationIndex.urlKey(item.type, item.url!)] = item.id;
    }
    index.titleContentToId[DeduplicationIndex.titleContentKey(
      item.type,
      item.title,
      item.content,
    )] = item.id;
  }

  DeduplicationIndex _buildInMemoryDedupIndex() {
    final ids = <String>{};
    final urlToId = <String, String>{};
    final titleContentToId = <String, String>{};
    for (final item in _items) {
      ids.add(item.id);
      if (item.url != null && item.url!.trim().isNotEmpty) {
        urlToId.putIfAbsent(
          DeduplicationIndex.urlKey(item.type, item.url!),
          () => item.id,
        );
      }
      titleContentToId.putIfAbsent(
        DeduplicationIndex.titleContentKey(
          item.type,
          item.title,
          item.content,
        ),
        () => item.id,
      );
    }
    return DeduplicationIndex(
      ids: ids,
      urlToId: urlToId,
      titleContentToId: titleContentToId,
    );
  }

  List<MemoryItem> _createWelcomeItems() {
    final now = DateTime.now();
    final strings = l10n;
    return [
      MemoryItem(
        id: _uuid.v4(),
        type: MemoryItemType.text,
        title: strings.welcomeLinkTitle,
        content: strings.welcomeLinkContent,
        tags: const ['nota'],
        isPinned: true,
        createdAt: now.subtract(const Duration(minutes: 5)),
        source: strings.badgeLocal,
      ),
      MemoryItem(
        id: _uuid.v4(),
        type: MemoryItemType.text,
        title: strings.welcomeTextTitle,
        content: strings.welcomeTextContent,
        tags: const ['nota'],
        isPinned: false,
        createdAt: now.subtract(const Duration(minutes: 15)),
        source: strings.badgeLocal,
      ),
    ];
  }
}
