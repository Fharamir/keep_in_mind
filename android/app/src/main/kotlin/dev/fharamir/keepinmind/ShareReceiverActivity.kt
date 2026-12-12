package dev.fharamir.keepinmind

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.util.UUID
import java.util.zip.ZipInputStream

class ShareReceiverActivity : Activity() {

    companion object {
        private const val DEDUP_WINDOW_MS = 15_000L
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Never re-process if Activity is recreated or launched from history
        if (savedInstanceState != null ||
            (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        ) {
            finishSilently()
            return
        }

        if (isShareIntent(intent)) {
            handleShareIntentDirectly(intent)
        }

        finishSilently()
    }

    private fun finishSilently() {
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun isShareIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        val action = intent.action
        return action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE
    }

    private fun handleShareIntentDirectly(intent: Intent) {
        val prefs = getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        val lang = getAppLanguage(prefs)
        val payload = extractPayloadFromIntent(intent) ?: return

        val itemsList = payload["items"] as? List<*>
        val isBackupBlocked = (payload["isBackupFile"] as? Boolean == true) ||
            (itemsList?.any { (it as? Map<*, *>)?.get("isBackupFile") == true } == true)

        if (isBackupBlocked) {
            Toast.makeText(
                applicationContext,
                getLocalizedToastBackupRejected(lang),
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val anyTooLarge = (payload["fileTooLarge"] as? Boolean == true) ||
            (itemsList?.any { (it as? Map<*, *>)?.get("fileTooLarge") == true } == true)

        if (anyTooLarge) {
            val maxMb = (payload["maxFileSizeMb"] as? Int)
                ?: (itemsList?.firstNotNullOfOrNull { (it as? Map<*, *>)?.get("maxFileSizeMb") as? Int })
                ?: getMaxFileSizeMb(prefs)
            Toast.makeText(
                applicationContext,
                getLocalizedToastFileTooLarge(lang, maxMb),
                Toast.LENGTH_LONG
            ).show()
            return
        }

        try {
            val savedCount = savePayloadDirectly(payload, prefs, lang)
            if (savedCount > 0) {
                Toast.makeText(
                    applicationContext,
                    getLocalizedToastSaved(lang),
                    Toast.LENGTH_SHORT
                ).show()
            }
        } catch (_: Exception) {
            Toast.makeText(
                applicationContext,
                getLocalizedToastError(lang),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun extractPayloadFromIntent(intent: Intent?): Map<String, Any?>? {
        if (intent == null) return null
        val action = intent.action ?: return null

        if (action == Intent.ACTION_SEND) {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            val sharedSubject = intent.getStringExtra(Intent.EXTRA_SUBJECT)
            val mimeType = intent.type
            val streamUri = getParcelableExtraCompat(intent, Intent.EXTRA_STREAM)

            if (streamUri != null) {
                val prefs = getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
                val maxFileSizeMb = getMaxFileSizeMb(prefs)
                val fileMeta = copyUriToLocalStorage(streamUri, mimeType, maxFileSizeMb)
                if (fileMeta["isBackupFile"] == true || fileMeta["fileTooLarge"] == true) {
                    return fileMeta
                }
                return mapOf(
                    "text" to sharedText,
                    "subject" to sharedSubject,
                    "filePath" to fileMeta["filePath"],
                    "fileName" to fileMeta["fileName"],
                    "mimeType" to (fileMeta["mimeType"] ?: mimeType),
                    "fileSizeBytes" to fileMeta["fileSizeBytes"],
                    "source" to "Share to Self"
                )
            }

            if (!sharedText.isNullOrBlank() || !sharedSubject.isNullOrBlank()) {
                return mapOf(
                    "text" to (sharedText ?: sharedSubject),
                    "subject" to sharedSubject,
                    "mimeType" to mimeType,
                    "source" to "Share to Self"
                )
            }
        }

        if (action == Intent.ACTION_SEND_MULTIPLE) {
            val uris = getParcelableArrayListExtraCompat(intent, Intent.EXTRA_STREAM)
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            val sharedSubject = intent.getStringExtra(Intent.EXTRA_SUBJECT)
            val mimeType = intent.type
            if (!uris.isNullOrEmpty()) {
                val prefs = getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
                val maxFileSizeMb = getMaxFileSizeMb(prefs)
                val createdFiles = mutableListOf<File>()
                val items = mutableListOf<Map<String, Any?>>()
                for (uri in uris) {
                    val fileMeta = copyUriToLocalStorage(uri, mimeType, maxFileSizeMb)
                    if (fileMeta["isBackupFile"] == true || fileMeta["fileTooLarge"] == true) {
                        for (f in createdFiles) {
                            try {
                                if (f.exists()) f.delete()
                            } catch (_: Exception) {
                            }
                        }
                        return fileMeta
                    }
                    val path = fileMeta["filePath"] as? String
                    if (path != null) {
                        createdFiles.add(File(path))
                    }
                    items.add(
                        mapOf(
                            "text" to sharedText,
                            "subject" to sharedSubject,
                            "filePath" to path,
                            "fileName" to fileMeta["fileName"],
                            "mimeType" to (fileMeta["mimeType"] ?: mimeType),
                            "fileSizeBytes" to fileMeta["fileSizeBytes"],
                            "source" to "Share to Self"
                        )
                    )
                }
                return mapOf("items" to items)
            }
        }

        return null
    }

    private fun getParcelableExtraCompat(intent: Intent, key: String): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(key, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(key)
        }
    }

    private fun getParcelableArrayListExtraCompat(intent: Intent, key: String): ArrayList<Uri>? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(key, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra(key)
        }
    }

    private fun copyUriToLocalStorage(
        uri: Uri,
        fallbackMime: String?,
        maxFileSizeMb: Int = 0
    ): Map<String, Any?> {
        var displayName = "allegato_${System.currentTimeMillis()}"
        var sizeBytes: Long? = null
        val resolvedMime = contentResolver.getType(uri) ?: fallbackMime

        try {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (cursor.moveToFirst()) {
                    if (nameIndex != -1) {
                        displayName = cursor.getString(nameIndex) ?: displayName
                    }
                    if (sizeIndex != -1 && !cursor.isNull(sizeIndex)) {
                        sizeBytes = cursor.getLong(sizeIndex)
                    }
                }
            }

            if (isKeepInMindBackupUri(uri, displayName, resolvedMime)) {
                return mapOf("isBackupFile" to true)
            }

            if (maxFileSizeMb > 0 && sizeBytes != null && sizeBytes!! > maxFileSizeMb * 1024L * 1024L) {
                return mapOf("fileTooLarge" to true, "maxFileSizeMb" to maxFileSizeMb)
            }

            val sanitized = displayName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val attachmentsDir = File(filesDir, "keep_in_mind_attachments")
            if (!attachmentsDir.exists()) {
                attachmentsDir.mkdirs()
            }
            val destFile = File(attachmentsDir, "${System.currentTimeMillis()}_$sanitized")

            val maxBytes = if (maxFileSizeMb > 0) maxFileSizeMb * 1024L * 1024L else Long.MAX_VALUE
            var bytesRead = 0L
            val buffer = ByteArray(8192)
            var read: Int
            var exceeded = false

            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(destFile).use { output ->
                    while (input.read(buffer).also { read = it } >= 0) {
                        bytesRead += read
                        if (bytesRead > maxBytes) {
                            exceeded = true
                            break
                        }
                        output.write(buffer, 0, read)
                    }
                }
            }

            if (exceeded) {
                if (destFile.exists()) destFile.delete()
                return mapOf("fileTooLarge" to true, "maxFileSizeMb" to maxFileSizeMb)
            }

            val finalSize = sizeBytes ?: destFile.length()
            return mapOf(
                "filePath" to destFile.absolutePath,
                "fileName" to displayName,
                "mimeType" to resolvedMime,
                "fileSizeBytes" to finalSize
            )
        } catch (_: Exception) {
            return mapOf(
                "filePath" to uri.toString(),
                "fileName" to displayName,
                "mimeType" to resolvedMime,
                "fileSizeBytes" to sizeBytes
            )
        }
    }

    private fun isKeepInMindBackupUri(
        uri: Uri,
        displayName: String,
        mimeType: String?
    ): Boolean {
        val lowerName = displayName.lowercase()
        val lowerMime = (mimeType ?: "").lowercase()
        val authority = uri.authority ?: ""
        val path = uri.path ?: ""

        if (authority == "${packageName}.fileprovider" && path.contains("/backups/")) {
            return true
        }
        if (lowerName.startsWith("keep_in_mind_backup_") &&
            (lowerName.endsWith(".zip") || lowerName.endsWith(".json"))
        ) {
            return true
        }

        if (lowerName.endsWith(".zip") || lowerMime == "application/zip") {
            try {
                contentResolver.openInputStream(uri)?.use { rawIn ->
                    ZipInputStream(rawIn).use { zis ->
                        var entry = zis.nextEntry
                        var checked = 0
                        while (entry != null && checked < 10) {
                            checked++
                            if (entry.name == "backup.json") {
                                val buf = ByteArray(512)
                                val read = zis.read(buf)
                                if (read > 0) {
                                    val head = String(buf, 0, read, Charsets.UTF_8)
                                    if (head.contains("\"Keep in Mind\"")) {
                                        return true
                                    }
                                }
                                break
                            }
                            entry = zis.nextEntry
                        }
                    }
                }
            } catch (_: Exception) {
            }
        } else if (lowerName.endsWith(".json") || lowerMime == "application/json") {
            try {
                contentResolver.openInputStream(uri)?.use { rawIn ->
                    val buf = ByteArray(512)
                    val read = rawIn.read(buf)
                    if (read > 0) {
                        val head = String(buf, 0, read, Charsets.UTF_8)
                        if (head.contains("\"Keep in Mind\"") && head.contains("\"items\"")) {
                            return true
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        return false
    }

    private fun openOrCreateMemoryDatabase(): SQLiteDatabase {
        val dbFile = getDatabasePath("keep_in_mind.db")
        dbFile.parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        db.execSQL("PRAGMA foreign_keys = ON")
        try {
            db.enableWriteAheadLogging()
        } catch (_: Exception) {
        }
        db.execSQL(
            """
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
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_items_pinned_created ON memory_items (is_pinned DESC, created_at DESC)"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_items_type ON memory_items (type)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_items_url ON memory_items (url)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS item_tags (
                item_id TEXT NOT NULL,
                tag TEXT NOT NULL,
                PRIMARY KEY (item_id, tag),
                FOREIGN KEY (item_id) REFERENCES memory_items(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_item_tags_tag ON item_tags (tag)")
        db.execSQL("CREATE TABLE IF NOT EXISTS custom_tags (tag TEXT PRIMARY KEY)")
        return db
    }

    private fun savePayloadDirectly(
        payload: Map<String, Any?>,
        prefs: SharedPreferences,
        lang: String
    ): Int {
        val candidates = mutableListOf<JSONObject>()
        val itemsList = payload["items"]
        if (itemsList is List<*>) {
            for (itemMap in itemsList) {
                if (itemMap is Map<*, *>) {
                    @Suppress("UNCHECKED_CAST")
                    candidates.add(convertMapToJsonObject(itemMap as Map<String, Any?>, lang))
                }
            }
        } else {
            candidates.add(convertMapToJsonObject(payload, lang))
        }

        val nowMs = System.currentTimeMillis()
        val cutoffIso = Instant.ofEpochMilli(nowMs - DEDUP_WINDOW_MS).toString()

        val db = openOrCreateMemoryDatabase()
        try {
            val recentItems = mutableListOf<JSONObject>()
            db.rawQuery(
                "SELECT id, type, url, title, content, file_name, file_size_bytes, created_at FROM memory_items WHERE created_at >= ?",
                arrayOf(cutoffIso)
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val obj = JSONObject().apply {
                        put("id", cursor.getString(0) ?: "")
                        put("type", cursor.getString(1) ?: "text")
                        put("url", cursor.getString(2) ?: "")
                        put("title", cursor.getString(3) ?: "")
                        put("content", cursor.getString(4) ?: "")
                        put("fileName", cursor.getString(5) ?: "")
                        if (!cursor.isNull(6)) put("fileSizeBytes", cursor.getLong(6))
                        put("createdAt", cursor.getString(7) ?: "")
                    }
                    recentItems.add(obj)
                }
            }

            val acceptedNewItems = mutableListOf<JSONObject>()
            for (candidate in candidates) {
                val isDuplicate = recentItems.any { existing ->
                    isRecentDuplicate(existing, candidate, nowMs)
                } || acceptedNewItems.any { accepted ->
                    isSamePayload(accepted, candidate)
                }

                if (isDuplicate) {
                    deleteTempFileIfAny(candidate)
                } else {
                    acceptedNewItems.add(candidate)
                }
            }

            if (acceptedNewItems.isEmpty()) {
                return 0
            }

            db.beginTransaction()
            try {
                for (item in acceptedNewItems) {
                    val id = item.optString("id", UUID.randomUUID().toString())
                    val cv = ContentValues().apply {
                        put("id", id)
                        put("type", item.optString("type", "text"))
                        put("title", item.optString("title", ""))
                        put("content", item.optString("content", ""))
                        val u = item.optString("url", "")
                        if (u.isNotEmpty()) put("url", u) else putNull("url")
                        val d = item.optString("domain", "")
                        if (d.isNotEmpty()) put("domain", d) else putNull("domain")
                        val fp = item.optString("filePath", "")
                        if (fp.isNotEmpty()) put("file_path", fp) else putNull("file_path")
                        val fn = item.optString("fileName", "")
                        if (fn.isNotEmpty()) put("file_name", fn) else putNull("file_name")
                        val mt = item.optString("mimeType", "")
                        if (mt.isNotEmpty()) put("mime_type", mt) else putNull("mime_type")
                        if (item.has("fileSizeBytes")) {
                            put("file_size_bytes", item.optLong("fileSizeBytes"))
                        } else {
                            putNull("file_size_bytes")
                        }
                        put("is_pinned", if (item.optBoolean("isPinned", false)) 1 else 0)
                        put("created_at", item.optString("createdAt", Instant.now().toString()))
                        put("source", item.optString("source", "Share to Self"))
                    }
                    db.insertWithOnConflict("memory_items", null, cv, SQLiteDatabase.CONFLICT_REPLACE)

                    val tagsArr = item.optJSONArray("tags")
                    if (tagsArr != null) {
                        for (t in 0 until tagsArr.length()) {
                            val tag = tagsArr.optString(t, "").trim().lowercase()
                            if (tag.isNotEmpty()) {
                                val tagCv = ContentValues().apply {
                                    put("item_id", id)
                                    put("tag", tag)
                                }
                                db.insertWithOnConflict("item_tags", null, tagCv, SQLiteDatabase.CONFLICT_IGNORE)
                            }
                        }
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }

            syncWidgetFromDb(db, prefs, lang)
            return acceptedNewItems.size
        } finally {
            db.close()
        }
    }

    private fun isRecentDuplicate(
        existing: JSONObject,
        candidate: JSONObject,
        nowMs: Long
    ): Boolean {
        val createdAtStr = existing.optString("createdAt", "")
        if (createdAtStr.isEmpty()) return false
        val createdMs = try {
            Instant.parse(createdAtStr).toEpochMilli()
        } catch (_: Exception) {
            return false
        }
        if (kotlin.math.abs(nowMs - createdMs) > DEDUP_WINDOW_MS) {
            return false
        }
        return isSamePayload(existing, candidate)
    }

    private fun isSamePayload(a: JSONObject, b: JSONObject): Boolean {
        val typeA = a.optString("type", "")
        val typeB = b.optString("type", "")
        if (typeA != typeB) return false

        return when (typeA) {
            "link" -> {
                val urlA = a.optString("url", "").trim()
                val urlB = b.optString("url", "").trim()
                val contentA = a.optString("content", "").trim()
                val contentB = b.optString("content", "").trim()
                (urlA.isNotEmpty() && urlA == urlB) ||
                    (contentA.isNotEmpty() && contentA == contentB)
            }
            "image", "file" -> {
                val nameA = a.optString("fileName", "").trim()
                val nameB = b.optString("fileName", "").trim()
                val sizeA = a.optLong("fileSizeBytes", -1L)
                val sizeB = b.optLong("fileSizeBytes", -1L)
                val contentA = a.optString("content", "").trim()
                val contentB = b.optString("content", "").trim()
                nameA.isNotEmpty() && nameA == nameB && sizeA == sizeB && contentA == contentB
            }
            else -> {
                val contentA = a.optString("content", "").trim()
                val contentB = b.optString("content", "").trim()
                val titleA = a.optString("title", "").trim()
                val titleB = b.optString("title", "").trim()
                contentA == contentB && titleA == titleB
            }
        }
    }

    private fun deleteTempFileIfAny(item: JSONObject) {
        val filePath = item.optString("filePath", "")
        if (filePath.isNotEmpty() && filePath.startsWith(filesDir.absolutePath)) {
            try {
                val f = File(filePath)
                if (f.exists()) f.delete()
            } catch (_: Exception) {
            }
        }
    }

    private fun syncWidgetFromDb(
        db: SQLiteDatabase,
        prefs: SharedPreferences,
        lang: String
    ) {
        try {
            val configStr = prefs.getString("flutter.kim_widget_config_v1", null)
            val cfg = if (configStr != null) {
                try {
                    JSONObject(configStr)
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
            val maxItems = cfg?.optInt("maxItems", 3)?.coerceIn(1, 5) ?: 3
            val prioritizePinned = cfg?.optBoolean("prioritizePinned", true) ?: true
            val filterType = cfg?.optString("filterType", null)
            val filterTag = cfg?.optString("filterTag", null)?.lowercase()?.trim()
            val showTags = cfg?.optBoolean("showTags", true) ?: true

            val widgetPrefs = getSharedPreferences(
                KeepInMindWidgetProvider.PREFS_NAME,
                Context.MODE_PRIVATE
            )
            val oldStr = widgetPrefs.getString(KeepInMindWidgetProvider.KEY_PAYLOAD, null)
            val oldObj = if (oldStr != null) {
                try {
                    JSONObject(oldStr)
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
            val addBtnLabel = oldObj?.optString("addBtnLabel", null) ?: getLocalizedAddBtn(lang)
            val viewAllBtnLabel = oldObj?.optString("viewAllBtnLabel", null)
                ?: getLocalizedViewAllBtn(lang)
            val emptyLabel = oldObj?.optString("emptyLabel", null) ?: getLocalizedEmptyLabel(lang)

            var totalCount = 0
            db.rawQuery("SELECT COUNT(*) FROM memory_items", null).use { c ->
                if (c.moveToFirst()) totalCount = c.getInt(0)
            }

            val whereClauses = mutableListOf<String>()
            val whereArgs = mutableListOf<String>()
            if (!filterTag.isNullOrBlank()) {
                whereClauses.add("EXISTS (SELECT 1 FROM item_tags t WHERE t.item_id = m.id AND t.tag = ?)")
                whereArgs.add(filterTag)
            } else if (!filterType.isNullOrBlank()) {
                whereClauses.add("m.type = ?")
                whereArgs.add(filterType)
            }
            val whereSql = if (whereClauses.isEmpty()) "" else "WHERE ${whereClauses.joinToString(" AND ")}"
            val orderSql = if (prioritizePinned) "m.is_pinned DESC, m.created_at DESC" else "m.created_at DESC"

            val widgetItemsArray = JSONArray()
            db.rawQuery(
                "SELECT m.id, m.type, m.title, m.domain, m.file_name, m.content, m.file_path, m.mime_type, m.is_pinned, m.created_at FROM memory_items m $whereSql ORDER BY $orderSql LIMIT ?",
                (whereArgs + maxItems.toString()).toTypedArray()
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0) ?: ""
                    val type = cursor.getString(1) ?: "text"
                    val title = cursor.getString(2) ?: ""
                    val d = cursor.getString(3) ?: ""
                    val fn = cursor.getString(4) ?: ""
                    val c = cursor.getString(5) ?: ""
                    val fp = cursor.getString(6) ?: ""
                    val mt = cursor.getString(7) ?: ""
                    val isPinned = cursor.getInt(8) == 1
                    val createdAt = cursor.getString(9) ?: ""

                    val tagLabels = mutableListOf<String>()
                    db.rawQuery(
                        "SELECT tag FROM item_tags WHERE item_id = ? LIMIT 3",
                        arrayOf(id)
                    ).use { tc ->
                        while (tc.moveToNext()) {
                            tagLabels.add(getLocalizedTagLabel(lang, tc.getString(0) ?: ""))
                        }
                    }

                    val row = JSONObject().apply {
                        put("id", id)
                        put("type", type)
                        put("title", title)
                        put(
                            "subtitle",
                            if (d.isNotEmpty()) d
                            else if (fn.isNotEmpty()) fn
                            else if (c.length > 70) "${c.substring(0, 70)}…" else c
                        )
                        if (fp.isNotEmpty()) put("filePath", fp)
                        if (mt.isNotEmpty()) put("mimeType", mt)
                        put("isPinned", isPinned)
                        put("createdAt", createdAt)
                        if (tagLabels.isNotEmpty()) {
                            put("tags", tagLabels.joinToString(" · "))
                        }
                    }
                    widgetItemsArray.put(row)
                }
            }

            val limit = widgetItemsArray.length()
            val payloadObj = JSONObject().apply {
                put("maxItems", maxItems)
                put("prioritizePinned", prioritizePinned)
                put("showTags", showTags)
                put("totalCount", totalCount)
                put("items", widgetItemsArray)
                put("countLabel", getLocalizedCountLabel(lang, limit, maxItems))
                put("subtitleLabel", getLocalizedSubtitleLabel(lang, totalCount))
                put("addBtnLabel", addBtnLabel)
                put("viewAllBtnLabel", viewAllBtnLabel)
                put("emptyLabel", emptyLabel)
            }

            widgetPrefs.edit().putString(KeepInMindWidgetProvider.KEY_PAYLOAD, payloadObj.toString()).commit()
            KeepInMindWidgetProvider.updateAllWidgets(applicationContext)
        } catch (_: Exception) {
        }
    }

    private fun convertMapToJsonObject(map: Map<String, Any?>, lang: String): JSONObject {
        val json = JSONObject()
        val id = UUID.randomUUID().toString()
        val createdAt = Instant.now().toString()

        json.put("id", id)
        json.put("createdAt", createdAt)
        json.put("isPinned", false)

        val text = (map["text"] as? String ?: "").trim()
        val subject = (map["subject"] as? String ?: "").trim()
        val filePath = map["filePath"] as? String
        val fileName = map["fileName"] as? String
        val mimeType = map["mimeType"] as? String
        val fileSizeBytes = map["fileSizeBytes"] as? Number
        val source = map["source"] as? String ?: "Share to Self"

        json.put("source", source)

        if (filePath != null && filePath.isNotEmpty()) {
            val lowerMime = (mimeType ?: "").lowercase()
            val lowerName = (fileName ?: "").lowercase()
            val isImg = lowerMime.startsWith("image/") ||
                lowerName.let {
                    it.endsWith(".jpg") || it.endsWith(".png") ||
                        it.endsWith(".jpeg") || it.endsWith(".webp")
                }
            val isAudio = lowerMime.startsWith("audio/") ||
                lowerName.let {
                    it.endsWith(".m4a") || it.endsWith(".mp3") ||
                        it.endsWith(".wav") || it.endsWith(".aac") || it.endsWith(".ogg")
                }
            json.put("type", if (isImg) "image" else "file")
            json.put("filePath", filePath)
            json.put("fileName", fileName)
            json.put("mimeType", mimeType)
            if (fileSizeBytes != null) json.put("fileSizeBytes", fileSizeBytes.toLong())

            val defaultTitle = getLocalizedDefaultTitle(lang, if (isImg) "image" else "file")
            val resolvedTitle = if (subject.isNotEmpty()) {
                subject
            } else if (text.isNotEmpty()) {
                text
            } else {
                fileName ?: defaultTitle
            }
            json.put("title", resolvedTitle)
            json.put("content", text)

            val tagsArray = JSONArray()
            tagsArray.put(if (isImg) "immagine" else if (isAudio) "audio" else "file")
            json.put("tags", tagsArray)
        } else {
            val urlRegex = Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE)
            val match = urlRegex.find(text)
            if (match != null) {
                var url = match.value
                while (url.isNotEmpty() && ".,;:!?)]".contains(url[url.length - 1])) {
                    url = url.substring(0, url.length - 1)
                }
                val domain = try {
                    java.net.URI(url).host?.removePrefix("www.")
                } catch (_: Exception) {
                    null
                }
                val remainingText = text.replace(url, "").trim()
                val title = when {
                    subject.isNotEmpty() -> subject
                    remainingText.isNotEmpty() -> {
                        val firstLine = remainingText.split("\n").first().trim()
                        if (firstLine.length > 60) "${firstLine.substring(0, 59)}…" else firstLine
                    }
                    !domain.isNullOrEmpty() -> domain
                    else -> url
                }
                json.put("type", "link")
                json.put("url", url)
                if (!domain.isNullOrEmpty()) json.put("domain", domain)
                json.put("title", title)
                json.put("content", text)
                val tagsArray = JSONArray().apply { put("link") }
                json.put("tags", tagsArray)
            } else {
                json.put("type", "text")
                val title = if (subject.isNotEmpty()) {
                    subject
                } else {
                    val firstLine = text.split("\n").first().trim()
                    if (firstLine.length > 60) "${firstLine.substring(0, 59)}…" else firstLine
                }
                val defaultTitle = getLocalizedDefaultTitle(lang, "text")
                json.put("title", if (title.isEmpty()) defaultTitle else title)
                json.put("content", text)
                val tagsArray = JSONArray().apply { put("nota") }
                json.put("tags", tagsArray)
            }
        }
        return json
    }

    private fun getMaxFileSizeMb(prefs: SharedPreferences): Int {
        return try {
            prefs.getLong("flutter.kim_max_file_size_mb_v1", 0L).toInt()
        } catch (_: Exception) {
            try {
                prefs.getInt("flutter.kim_max_file_size_mb_v1", 0)
            } catch (_: Exception) {
                0
            }
        }
    }

    private fun getAppLanguage(prefs: SharedPreferences): String {
        val override = prefs.getString("flutter.kim_language_override_v1", null)?.trim()?.lowercase()
        if (!override.isNullOrEmpty()) {
            return override
        }
        val sysLang = java.util.Locale.getDefault().language.lowercase()
        return when (sysLang) {
            "it", "es", "fr", "de", "pt", "zh" -> sysLang
            else -> "en"
        }
    }

    private fun getLocalizedToastSaved(lang: String): String {
        return when (lang) {
            "it" -> "Salvato in Keep in Mind"
            "es" -> "Guardado en Keep in Mind"
            "fr" -> "Enregistré dans Keep in Mind"
            "de" -> "In Keep in Mind gespeichert"
            "pt" -> "Salvo no Keep in Mind"
            "zh" -> "已保存到 Keep in Mind"
            else -> "Saved in Keep in Mind"
        }
    }

    private fun getLocalizedToastFileTooLarge(lang: String, maxMb: Int): String {
        return when (lang) {
            "it" -> "File troppo grande (limite: $maxMb MB)"
            "es" -> "Archivo demasiado grande (límite: $maxMb MB)"
            "fr" -> "Fichier trop volumineux (limite : $maxMb Mo)"
            "de" -> "Datei zu groß (Limit: $maxMb MB)"
            "pt" -> "Arquivo muito grande (limite: $maxMb MB)"
            "zh" -> "文件过大（限制：$maxMb MB）"
            else -> "File too large (limit: $maxMb MB)"
        }
    }

    private fun getLocalizedToastBackupRejected(lang: String): String {
        return when (lang) {
            "it" -> "File di backup Keep in Mind: usa Impostazioni → Importa Backup"
            "es" -> "Archivo de respaldo de Keep in Mind: usa Ajustes → Importar respaldo"
            "fr" -> "Sauvegarde Keep in Mind : utilisez Paramètres → Importer"
            "de" -> "Keep in Mind-Backup: Nutzen Sie Einstellungen → Backup importieren"
            "pt" -> "Backup do Keep in Mind: use Configurações → Importar backup"
            "zh" -> "Keep in Mind 备份文件：请使用 设置 → 导入备份"
            else -> "Keep in Mind backup file: use Settings → Import Backup"
        }
    }

    private fun getLocalizedToastError(lang: String): String {
        return when (lang) {
            "it" -> "Errore durante il salvataggio"
            "es" -> "Error al guardar"
            "fr" -> "Erreur lors de l'enregistrement"
            "de" -> "Fehler beim Speichern"
            "pt" -> "Erro ao salvar"
            "zh" -> "保存时出错"
            else -> "Error while saving"
        }
    }

    private fun getLocalizedDefaultTitle(lang: String, type: String): String {
        return when (type) {
            "image" -> when (lang) {
                "it" -> "Immagine condivisa"
                "es" -> "Imagen compartida"
                "fr" -> "Image partagée"
                "de" -> "Geteiltes Bild"
                "pt" -> "Imagem compartilhada"
                "zh" -> "分享的图片"
                else -> "Shared image"
            }
            "file" -> when (lang) {
                "it" -> "Allegato"
                "es" -> "Adjunto"
                "fr" -> "Pièce jointe"
                "de" -> "Anhang"
                "pt" -> "Anexo"
                "zh" -> "附件"
                else -> "Attachment"
            }
            else -> when (lang) {
                "it" -> "Nota"
                "es" -> "Nota"
                "fr" -> "Note"
                "de" -> "Notiz"
                "pt" -> "Nota"
                "zh" -> "便签"
                else -> "Note"
            }
        }
    }

    private fun getLocalizedCountLabel(lang: String, count: Int, max: Int): String {
        return when (lang) {
            "it" -> "Ultimi $count/$max"
            "es" -> "Recientes $count/$max"
            "fr" -> "Récents $count/$max"
            "de" -> "Neueste $count/$max"
            "pt" -> "Recentes $count/$max"
            "zh" -> "最近 $count/$max"
            else -> "Recent $count/$max"
        }
    }

    private fun getLocalizedSubtitleLabel(lang: String, total: Int): String {
        return when (lang) {
            "it" -> "Memoria locale · $total salvati"
            "es" -> "Memoria local · $total guardados"
            "fr" -> "Mémoire locale · $total enregistrés"
            "de" -> "Lokaler Speicher · $total gespeichert"
            "pt" -> "Memória local · $total salvos"
            "zh" -> "本地存储 · $total 已保存"
            else -> "Local memory · $total saved"
        }
    }

    private fun getLocalizedAddBtn(lang: String): String {
        return when (lang) {
            "it" -> "+ Salva"
            "es" -> "+ Guardar"
            "fr" -> "+ Sauvegarder"
            "de" -> "+ Speichern"
            "pt" -> "+ Salvar"
            "zh" -> "+ 保存"
            else -> "+ Save"
        }
    }

    private fun getLocalizedViewAllBtn(lang: String): String {
        return when (lang) {
            "it" -> "Visualizza tutto →"
            "es" -> "Ver todo →"
            "fr" -> "Tout voir →"
            "de" -> "Alle anzeigen →"
            "pt" -> "Ver tudo →"
            "zh" -> "查看全部 →"
            else -> "View all →"
        }
    }

    private fun getLocalizedTagLabel(lang: String, tag: String): String {
        val lower = tag.lowercase().trim()
        return when (lower) {
            "immagine", "image" -> when (lang) {
                "it" -> "Immagine"
                "es" -> "Imagen"
                "fr" -> "Image"
                "de" -> "Bild"
                "pt" -> "Imagem"
                "zh" -> "图片"
                else -> "Image"
            }
            "audio" -> when (lang) {
                "zh" -> "音频"
                else -> "Audio"
            }
            "link" -> when (lang) {
                "zh" -> "链接"
                else -> "Link"
            }
            "file" -> when (lang) {
                "es" -> "Archivo"
                "fr" -> "Fichier"
                "de" -> "Datei"
                "zh" -> "文件"
                else -> "File"
            }
            "nota", "note" -> when (lang) {
                "it", "es", "pt" -> "Nota"
                "fr" -> "Note"
                "de" -> "Notiz"
                "zh" -> "便签"
                else -> "Note"
            }
            else -> lower.replaceFirstChar { ch -> ch.uppercase() }
        }
    }

    private fun getLocalizedEmptyLabel(lang: String): String {
        return when (lang) {
            "it" -> "Nessun elemento nel widget.\nCondividi un link, testo o file con Keep in Mind!"
            "es" -> "No hay elementos en el widget.\n¡Comparte un enlace, texto o archivo con Keep in Mind!"
            "fr" -> "Aucun élément dans le widget.\nPartagez un lien, du texte ou un fichier avec Keep in Mind !"
            "de" -> "Keine Elemente im Widget.\nTeilen Sie einen Link, Text oder eine Datei mit Keep in Mind!"
            "pt" -> "Nenhum item no widget.\nCompartilhe um link, texto ou arquivo com o Keep in Mind!"
            "zh" -> "微件中没有项目。\n与 Keep in Mind 分享链接、文本或文件！"
            else -> "No items in widget.\nShare a link, text, or file with Keep in Mind!"
        }
    }
}
