package com.ultron.assistant.core

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class MemoryEntry(
    val id: Long,
    val role: String,
    val text: String,
    val timestamp: Long,
    val dateLabel: String
)

data class DataSentEntry(
    val id: Long,
    val timestamp: Long,
    val timeLabel: String,
    val model: String,
    val whatSent: String,
    val status: String
)

data class StoredNotification(
    val id: Long,
    val appPackage: String,
    val appName: String,
    val sender: String,
    val body: String,
    val timestamp: Long,
    val notificationKey: String
)

data class StoredPhoto(
    val id: Long,
    val filePath: String,
    val createdAt: Long,
    val note: String
)

data class VoiceSampleRecord(
    val id: Long,
    val sampleIndex: Int,
    val vectorJson: String,
    val pitchMean: Double,
    val pitchStd: Double,
    val energyMean: Double,
    val energyStd: Double,
    val voicedRatio: Double,
    val createdAt: Long
)

/**
 * Fully local SQLite database. Nothing syncs to any cloud service (rule 1).
 */
class UltronDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    companion object {
        private const val DB_NAME = "ultron_local.db"
        private const val DB_VERSION = 1

        const val KEY_ALLOW_MEDIA_TO_GEMINI = "allow_media_to_gemini"
        const val KEY_GEMINI_API_KEY_ENC = "gemini_api_key_enc"
        const val KEY_UNLOCK_PATTERN_ENC = "unlock_pattern_enc"
        const val KEY_UNLOCK_BOUNDS = "unlock_bounds_json"
        const val KEY_ADB_PHONE_1 = "adb_phone_1"
        const val KEY_ADB_PHONE_2 = "adb_phone_2"
        const val KEY_ADB_PHONE_3 = "adb_phone_3"
        const val KEY_VOICE_THRESHOLD = "voice_threshold"
        const val KEY_LISTENING_ENABLED = "listening_enabled"
        const val KEY_OWNER_NAME = "owner_name"
        const val KEY_DEFAULT_MUSIC_PKG = "default_music_pkg"
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE settings (
                k TEXT PRIMARY KEY,
                v TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE memory_entries (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                role TEXT NOT NULL,
                text TEXT NOT NULL,
                timestamp INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE data_sent_log (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                timestamp INTEGER NOT NULL,
                model TEXT NOT NULL,
                what_sent TEXT NOT NULL,
                status TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE voice_profile (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                sample_index INTEGER NOT NULL,
                vector_json TEXT NOT NULL,
                pitch_mean REAL NOT NULL,
                pitch_std REAL NOT NULL,
                energy_mean REAL NOT NULL,
                energy_std REAL NOT NULL,
                voiced_ratio REAL NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE notifications_cache (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                app_package TEXT NOT NULL,
                app_name TEXT NOT NULL,
                sender TEXT NOT NULL,
                body TEXT NOT NULL,
                timestamp INTEGER NOT NULL,
                notification_key TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE photos_cache (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                file_path TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                note TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE screen_snapshots (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                app_package TEXT NOT NULL,
                text_content TEXT NOT NULL,
                timestamp INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE contacts_cache (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                phone TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )

        // Default privacy-safe settings (rule 5: allow photos/screen text OFF by default)
        insertDefault(db, KEY_ALLOW_MEDIA_TO_GEMINI, "false")
        insertDefault(db, KEY_LISTENING_ENABLED, "true")
        insertDefault(db, KEY_OWNER_NAME, "Surya")
        insertDefault(db, KEY_VOICE_THRESHOLD, "0.78")
        insertDefault(db, KEY_ADB_PHONE_1, "local")
        insertDefault(db, KEY_ADB_PHONE_2, "")
        insertDefault(db, KEY_ADB_PHONE_3, "")
        insertDefault(
            db,
            KEY_UNLOCK_BOUNDS,
            JSONObject().apply {
                put("leftPct", 0.19)
                put("rightPct", 0.81)
                put("topPct", 0.56)
                put("bottomPct", 0.86)
                put("swipeStartYPct", 0.82)
                put("swipeEndYPct", 0.25)
            }.toString()
        )
    }

    private fun insertDefault(db: SQLiteDatabase, k: String, v: String) {
        val cv = ContentValues().apply {
            put("k", k)
            put("v", v)
        }
        db.insertWithOnConflict("settings", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Reserved for future local schema migrations
    }

    // ---- Settings ----
    fun getSetting(key: String, defaultValue: String = ""): String {
        readableDatabase.rawQuery("SELECT v FROM settings WHERE k = ?", arrayOf(key)).use { c ->
            return if (c.moveToFirst()) c.getString(0) else defaultValue
        }
    }

    fun setSetting(key: String, value: String) {
        val cv = ContentValues().apply {
            put("k", key)
            put("v", value)
        }
        writableDatabase.insertWithOnConflict("settings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun isMediaToGeminiAllowed(): Boolean = getSetting(KEY_ALLOW_MEDIA_TO_GEMINI, "false") == "true"

    fun setMediaToGeminiAllowed(allowed: Boolean) {
        setSetting(KEY_ALLOW_MEDIA_TO_GEMINI, if (allowed) "true" else "false")
    }

    fun getGeminiApiKey(): String {
        val enc = getSetting(KEY_GEMINI_API_KEY_ENC, "")
        return if (enc.isEmpty()) "" else UltronKeystore.decrypt(enc)
    }

    fun setGeminiApiKey(apiKey: String) {
        val trimmed = apiKey.trim()
        setSetting(KEY_GEMINI_API_KEY_ENC, if (trimmed.isEmpty()) "" else UltronKeystore.encrypt(trimmed))
    }

    // Encrypted 9-dot pattern (dots 1..9 stored as comma-separated ints encrypted via Keystore)
    fun saveUnlockPattern(dots: List<Int>) {
        if (dots.size < 4) return
        val csv = dots.joinToString(",")
        setSetting(KEY_UNLOCK_PATTERN_ENC, UltronKeystore.encrypt(csv))
    }

    fun hasUnlockPattern(): Boolean = getSetting(KEY_UNLOCK_PATTERN_ENC, "").isNotEmpty()

    fun getUnlockPattern(): List<Int> {
        val enc = getSetting(KEY_UNLOCK_PATTERN_ENC, "")
        if (enc.isEmpty()) return emptyList()
        val csv = UltronKeystore.decrypt(enc)
        if (csv.isEmpty()) return emptyList()
        return csv.split(",").mapNotNull { it.trim().toIntOrNull() }.filter { it in 1..9 }
    }

    fun clearUnlockPattern() {
        setSetting(KEY_UNLOCK_PATTERN_ENC, "")
    }

    fun getAdbSlot(slot: Int): String = when (slot) {
        1 -> getSetting(KEY_ADB_PHONE_1, "local")
        2 -> getSetting(KEY_ADB_PHONE_2, "")
        3 -> getSetting(KEY_ADB_PHONE_3, "")
        else -> ""
    }.trim()

    fun setAdbSlot(slot: Int, deviceId: String) {
        val key = when (slot) {
            1 -> KEY_ADB_PHONE_1
            2 -> KEY_ADB_PHONE_2
            3 -> KEY_ADB_PHONE_3
            else -> return
        }
        setSetting(key, deviceId.trim())
    }

    // ---- Memory (rules 1, 2, 31, 32) ----
    fun addMemory(role: String, text: String, timestamp: Long = System.currentTimeMillis()): Long {
        val clean = text.trim()
        if (clean.isEmpty()) return -1L
        val cv = ContentValues().apply {
            put("role", role)
            put("text", clean)
            put("timestamp", timestamp)
        }
        return writableDatabase.insert("memory_entries", null, cv)
    }

    fun getMemories(query: String = "", limit: Int = 200): List<MemoryEntry> {
        val out = mutableListOf<MemoryEntry>()
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val trimmed = query.trim()
        val cursor = if (trimmed.isEmpty()) {
            readableDatabase.rawQuery(
                "SELECT id, role, text, timestamp FROM memory_entries ORDER BY timestamp DESC LIMIT ?",
                arrayOf(limit.toString())
            )
        } else {
            readableDatabase.rawQuery(
                "SELECT id, role, text, timestamp FROM memory_entries WHERE LOWER(text) LIKE ? ORDER BY timestamp DESC LIMIT ?",
                arrayOf("%${trimmed.lowercase(Locale.US)}%", limit.toString())
            )
        }
        cursor.use { c ->
            while (c.moveToNext()) {
                val ts = c.getLong(3)
                out.add(
                    MemoryEntry(
                        id = c.getLong(0),
                        role = c.getString(1),
                        text = c.getString(2),
                        timestamp = ts,
                        dateLabel = fmt.format(Date(ts))
                    )
                )
            }
        }
        return out
    }

    /**
     * Finds the 1 or 2 most relevant local memory lines for a query (rule 2 & rule 32).
     */
    fun searchRelevantMemories(question: String, maxResults: Int = 2): List<MemoryEntry> {
        val stopWords = setOf(
            "what", "did", "tell", "you", "about", "my", "the", "is", "are", "was", "were",
            "a", "an", "in", "on", "of", "to", "for", "and", "or", "with", "me", "i", "it",
            "that", "this", "when", "date", "ultron", "please", "remember", "say", "said"
        )
        val tokens = question.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length >= 2 && it !in stopWords }
            .distinct()

        if (tokens.isEmpty()) return emptyList()

        val candidates = getMemories("", limit = 300)
            .filter { !it.text.startsWith("Sending this ") }
        return candidates
            .map { entry ->
                val lower = entry.text.lowercase(Locale.US)
                val hits = tokens.count { tok -> lower.contains(tok) }
                // Slight preference for owner statements over assistant replies
                val ownerBoost = if (entry.role == "owner") 0.3 else 0.0
                Pair(entry, hits + ownerBoost)
            }
            .filter { it.second >= 1.0 }
            .sortedWith(compareByDescending<Pair<MemoryEntry, Double>> { it.second }
                .thenByDescending { it.first.timestamp })
            .take(maxResults)
            .map { it.first }
    }

    fun clearMemories() {
        writableDatabase.delete("memory_entries", null, null)
    }

    // ---- Data Sent Log (rule 4) ----
    fun logDataSent(model: String, whatSent: String, status: String) {
        val cv = ContentValues().apply {
            put("timestamp", System.currentTimeMillis())
            put("model", model)
            put("what_sent", whatSent)
            put("status", status)
        }
        writableDatabase.insert("data_sent_log", null, cv)
    }

    fun getDataSentLog(limit: Int = 200): List<DataSentEntry> {
        val out = mutableListOf<DataSentEntry>()
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        readableDatabase.rawQuery(
            "SELECT id, timestamp, model, what_sent, status FROM data_sent_log ORDER BY timestamp DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val ts = c.getLong(1)
                out.add(
                    DataSentEntry(
                        id = c.getLong(0),
                        timestamp = ts,
                        timeLabel = fmt.format(Date(ts)),
                        model = c.getString(2),
                        whatSent = c.getString(3),
                        status = c.getString(4)
                    )
                )
            }
        }
        return out
    }

    fun clearDataSentLog() {
        writableDatabase.delete("data_sent_log", null, null)
    }

    // ---- Voice Profile (rules 7-11) ----
    fun saveVoiceSample(
        sampleIndex: Int,
        vector: DoubleArray,
        pitchMean: Double,
        pitchStd: Double,
        energyMean: Double,
        energyStd: Double,
        voicedRatio: Double
    ) {
        val arr = JSONArray()
        for (v in vector) arr.put(v)
        val cv = ContentValues().apply {
            put("sample_index", sampleIndex)
            put("vector_json", arr.toString())
            put("pitch_mean", pitchMean)
            put("pitch_std", pitchStd)
            put("energy_mean", energyMean)
            put("energy_std", energyStd)
            put("voiced_ratio", voicedRatio)
            put("created_at", System.currentTimeMillis())
        }
        writableDatabase.delete("voice_profile", "sample_index = ?", arrayOf(sampleIndex.toString()))
        writableDatabase.insert("voice_profile", null, cv)
    }

    fun getVoiceSamples(): List<VoiceSampleRecord> {
        val out = mutableListOf<VoiceSampleRecord>()
        readableDatabase.rawQuery(
            "SELECT id, sample_index, vector_json, pitch_mean, pitch_std, energy_mean, energy_std, voiced_ratio, created_at FROM voice_profile ORDER BY sample_index ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    VoiceSampleRecord(
                        id = c.getLong(0),
                        sampleIndex = c.getInt(1),
                        vectorJson = c.getString(2),
                        pitchMean = c.getDouble(3),
                        pitchStd = c.getDouble(4),
                        energyMean = c.getDouble(5),
                        energyStd = c.getDouble(6),
                        voicedRatio = c.getDouble(7),
                        createdAt = c.getLong(8)
                    )
                )
            }
        }
        return out
    }

    fun clearVoiceProfile() {
        writableDatabase.delete("voice_profile", null, null)
    }

    fun isVoiceEnrolled(): Boolean = getVoiceSamples().size >= 5

    // ---- Notifications cache (rule 22 - local only) ----
    fun saveNotification(
        appPackage: String,
        appName: String,
        sender: String,
        body: String,
        key: String
    ) {
        val cv = ContentValues().apply {
            put("app_package", appPackage)
            put("app_name", appName)
            put("sender", sender)
            put("body", body)
            put("timestamp", System.currentTimeMillis())
            put("notification_key", key)
        }
        writableDatabase.insert("notifications_cache", null, cv)
        // Keep last 50 locally
        writableDatabase.execSQL(
            "DELETE FROM notifications_cache WHERE id NOT IN (SELECT id FROM notifications_cache ORDER BY timestamp DESC LIMIT 50)"
        )
    }

    fun getLatestNotification(): StoredNotification? {
        readableDatabase.rawQuery(
            "SELECT id, app_package, app_name, sender, body, timestamp, notification_key FROM notifications_cache ORDER BY timestamp DESC LIMIT 1",
            null
        ).use { c ->
            if (!c.moveToFirst()) return null
            return StoredNotification(
                id = c.getLong(0),
                appPackage = c.getString(1),
                appName = c.getString(2),
                sender = c.getString(3),
                body = c.getString(4),
                timestamp = c.getLong(5),
                notificationKey = c.getString(6)
            )
        }
    }

    // ---- Photos cache (rules 29-30 - local only) ----
    fun savePhotoRecord(filePath: String, note: String = ""): Long {
        val cv = ContentValues().apply {
            put("file_path", filePath)
            put("created_at", System.currentTimeMillis())
            put("note", note)
        }
        return writableDatabase.insert("photos_cache", null, cv)
    }

    fun getLatestPhoto(): StoredPhoto? {
        readableDatabase.rawQuery(
            "SELECT id, file_path, created_at, note FROM photos_cache ORDER BY created_at DESC LIMIT 1",
            null
        ).use { c ->
            if (!c.moveToFirst()) return null
            return StoredPhoto(c.getLong(0), c.getString(1), c.getLong(2), c.getString(3))
        }
    }

    // ---- Screen text snapshot (rule 27 - local only) ----
    fun saveScreenSnapshot(appPackage: String, textContent: String) {
        val cv = ContentValues().apply {
            put("app_package", appPackage)
            put("text_content", textContent.take(6000))
            put("timestamp", System.currentTimeMillis())
        }
        writableDatabase.insert("screen_snapshots", null, cv)
        writableDatabase.execSQL(
            "DELETE FROM screen_snapshots WHERE id NOT IN (SELECT id FROM screen_snapshots ORDER BY timestamp DESC LIMIT 10)"
        )
    }

    fun getLatestScreenText(): String {
        readableDatabase.rawQuery(
            "SELECT text_content FROM screen_snapshots ORDER BY timestamp DESC LIMIT 1",
            null
        ).use { c ->
            return if (c.moveToFirst()) c.getString(0) else ""
        }
    }
}
