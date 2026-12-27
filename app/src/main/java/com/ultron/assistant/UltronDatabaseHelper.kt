package com.ultron.assistant

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

data class VoiceFeatureVector(
    val pitchHzMean: Double,
    val pitchHzStd: Double,
    val rmsMean: Double,
    val rmsPeak: Double,
    val zcrMean: Double,
    val spectralCentroidHz: Double,
    val spectralRolloffHz: Double,
    val spectralFlatness: Double,
    val bandEnergies: DoubleArray
) {
    fun toJson(): JSONObject {
        val bands = JSONArray()
        bandEnergies.forEach { bands.put(it) }
        return JSONObject()
            .put("pitchHzMean", pitchHzMean)
            .put("pitchHzStd", pitchHzStd)
            .put("rmsMean", rmsMean)
            .put("rmsPeak", rmsPeak)
            .put("zcrMean", zcrMean)
            .put("spectralCentroidHz", spectralCentroidHz)
            .put("spectralRolloffHz", spectralRolloffHz)
            .put("spectralFlatness", spectralFlatness)
            .put("bandEnergies", bands)
    }

    companion object {
        fun fromJson(obj: JSONObject): VoiceFeatureVector {
            val arr = obj.optJSONArray("bandEnergies") ?: JSONArray()
            val bands = DoubleArray(if (arr.length() > 0) arr.length() else 8)
            for (i in 0 until bands.size) {
                bands[i] = if (i < arr.length()) arr.optDouble(i, 0.0) else 0.0
            }
            return VoiceFeatureVector(
                pitchHzMean = obj.optDouble("pitchHzMean", 0.0),
                pitchHzStd = obj.optDouble("pitchHzStd", 0.0),
                rmsMean = obj.optDouble("rmsMean", 0.0),
                rmsPeak = obj.optDouble("rmsPeak", 0.0),
                zcrMean = obj.optDouble("zcrMean", 0.0),
                spectralCentroidHz = obj.optDouble("spectralCentroidHz", 0.0),
                spectralRolloffHz = obj.optDouble("spectralRolloffHz", 0.0),
                spectralFlatness = obj.optDouble("spectralFlatness", 0.0),
                bandEnergies = bands
            )
        }
    }
}

data class StoredVoiceProfile(
    val ownerName: String,
    val sampleCount: Int,
    val centroid: VoiceFeatureVector,
    val spreads: VoiceFeatureVector,
    val updatedAtMs: Long
)

data class ChatEntry(
    val id: Long,
    val role: String,
    val text: String,
    val mode: String,
    val timestampMs: Long
)

class UltronDatabaseHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS voice_profile (
                id INTEGER PRIMARY KEY,
                owner_name TEXT NOT NULL,
                sample_count INTEGER NOT NULL,
                centroid_json TEXT NOT NULL,
                spreads_json TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS custom_dictionary (
                word TEXT PRIMARY KEY,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS chat_history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                role TEXT NOT NULL,
                text TEXT NOT NULL,
                mode TEXT NOT NULL,
                timestamp INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    fun saveOwnerVoiceProfile(profile: StoredVoiceProfile) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            // Keep ONLY the owner's single profile row (id = 1)
            db.delete("voice_profile", null, null)
            val cv = ContentValues().apply {
                put("id", 1)
                put("owner_name", profile.ownerName)
                put("sample_count", profile.sampleCount)
                put("centroid_json", profile.centroid.toJson().toString())
                put("spreads_json", profile.spreads.toJson().toString())
                put("updated_at", profile.updatedAtMs)
            }
            db.insert("voice_profile", null, cv)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getOwnerVoiceProfile(): StoredVoiceProfile? {
        val db = readableDatabase
        db.rawQuery(
            "SELECT owner_name, sample_count, centroid_json, spreads_json, updated_at FROM voice_profile WHERE id = 1",
            null
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return try {
                StoredVoiceProfile(
                    ownerName = cursor.getString(0),
                    sampleCount = cursor.getInt(1),
                    centroid = VoiceFeatureVector.fromJson(JSONObject(cursor.getString(2))),
                    spreads = VoiceFeatureVector.fromJson(JSONObject(cursor.getString(3))),
                    updatedAtMs = cursor.getLong(4)
                )
            } catch (_: Exception) {
                null
            }
        }
    }

    fun clearOwnerVoiceProfile() {
        writableDatabase.delete("voice_profile", null, null)
    }

    fun addDictionaryWord(rawWord: String): Boolean {
        val word = rawWord.trim()
        if (word.isEmpty()) return false
        val cv = ContentValues().apply {
            put("word", word)
            put("created_at", System.currentTimeMillis())
        }
        val res = writableDatabase.insertWithOnConflict(
            "custom_dictionary",
            null,
            cv,
            SQLiteDatabase.CONFLICT_REPLACE
        )
        return res != -1L
    }

    fun removeDictionaryWord(rawWord: String): Boolean {
        val word = rawWord.trim()
        if (word.isEmpty()) return false
        val rows = writableDatabase.delete(
            "custom_dictionary",
            "LOWER(word) = LOWER(?)",
            arrayOf(word)
        )
        return rows > 0
    }

    fun clearDictionary() {
        writableDatabase.delete("custom_dictionary", null, null)
    }

    fun listDictionaryWords(): List<String> {
        val list = mutableListOf<String>()
        readableDatabase.rawQuery(
            "SELECT word FROM custom_dictionary ORDER BY LOWER(word) ASC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(cursor.getString(0))
            }
        }
        return list
    }

    fun insertChat(role: String, text: String, mode: UltronMode): Long {
        val cv = ContentValues().apply {
            put("role", role)
            put("text", text)
            put("mode", mode.id)
            put("timestamp", System.currentTimeMillis())
        }
        val id = writableDatabase.insert("chat_history", null, cv)
        // Trim old rows to keep DB fast and compact
        writableDatabase.execSQL(
            "DELETE FROM chat_history WHERE id NOT IN (SELECT id FROM chat_history ORDER BY id DESC LIMIT 200)"
        )
        return id
    }

    fun getRecentChat(limit: Int = 100): List<ChatEntry> {
        val entries = mutableListOf<ChatEntry>()
        readableDatabase.rawQuery(
            "SELECT id, role, text, mode, timestamp FROM chat_history ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                entries.add(
                    ChatEntry(
                        id = cursor.getLong(0),
                        role = cursor.getString(1),
                        text = cursor.getString(2),
                        mode = cursor.getString(3),
                        timestampMs = cursor.getLong(4)
                    )
                )
            }
        }
        return entries.reversed()
    }

    fun clearChat() {
        writableDatabase.delete("chat_history", null, null)
    }

    companion object {
        private const val DB_NAME = "ultron.db"
        private const val DB_VERSION = 1

        @Volatile
        private var instance: UltronDatabaseHelper? = null

        fun getInstance(context: Context): UltronDatabaseHelper {
            return instance ?: synchronized(this) {
                instance ?: UltronDatabaseHelper(context).also { instance = it }
            }
        }
    }
}
