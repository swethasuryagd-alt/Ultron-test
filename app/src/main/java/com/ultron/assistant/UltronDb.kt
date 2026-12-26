package com.ultron.assistant

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/**
 * Local SQLite database storing:
 *  - owner_voice_profile: single row (id = 1) with pitch, energy, and spectral features
 *  - dictionary: custom words and names to improve transcription recognition
 */
class UltronDb private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS owner_voice_profile (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                pitch_mean REAL NOT NULL,
                pitch_std REAL NOT NULL,
                energy_mean REAL NOT NULL,
                energy_std REAL NOT NULL,
                zcr_mean REAL NOT NULL,
                zcr_std REAL NOT NULL,
                centroid_mean REAL NOT NULL,
                centroid_std REAL NOT NULL,
                rolloff_mean REAL NOT NULL,
                rolloff_std REAL NOT NULL,
                bands_mean TEXT NOT NULL,
                bands_std TEXT NOT NULL,
                sample_count INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS dictionary (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                word TEXT NOT NULL UNIQUE COLLATE NOCASE,
                added_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    // ----- Owner voice profile (single profile only) -----

    fun saveOwnerProfile(profile: VoiceProfile.Profile) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("id", 1)
            put("pitch_mean", profile.pitchMean)
            put("pitch_std", profile.pitchStd)
            put("energy_mean", profile.energyMean)
            put("energy_std", profile.energyStd)
            put("zcr_mean", profile.zcrMean)
            put("zcr_std", profile.zcrStd)
            put("centroid_mean", profile.centroidMean)
            put("centroid_std", profile.centroidStd)
            put("rolloff_mean", profile.rolloffMean)
            put("rolloff_std", profile.rolloffStd)
            put("bands_mean", JSONArray(profile.bandsMean.toList()).toString())
            put("bands_std", JSONArray(profile.bandsStd.toList()).toString())
            put("sample_count", profile.sampleCount)
            put("updated_at", System.currentTimeMillis())
        }
        // Keep only the owner's single profile
        db.delete("owner_voice_profile", null, null)
        db.insertWithOnConflict("owner_voice_profile", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getOwnerProfile(): VoiceProfile.Profile? {
        val db = readableDatabase
        db.rawQuery("SELECT * FROM owner_voice_profile WHERE id = 1 LIMIT 1", null).use { c ->
            if (!c.moveToFirst()) return null
            val bandsMeanArr = JSONArray(c.getString(c.getColumnIndexOrThrow("bands_mean")))
            val bandsStdArr = JSONArray(c.getString(c.getColumnIndexOrThrow("bands_std")))
            val bandsMean = DoubleArray(bandsMeanArr.length()) { bandsMeanArr.getDouble(it) }
            val bandsStd = DoubleArray(bandsStdArr.length()) { bandsStdArr.getDouble(it) }
            return VoiceProfile.Profile(
                pitchMean = c.getDouble(c.getColumnIndexOrThrow("pitch_mean")),
                pitchStd = c.getDouble(c.getColumnIndexOrThrow("pitch_std")),
                energyMean = c.getDouble(c.getColumnIndexOrThrow("energy_mean")),
                energyStd = c.getDouble(c.getColumnIndexOrThrow("energy_std")),
                zcrMean = c.getDouble(c.getColumnIndexOrThrow("zcr_mean")),
                zcrStd = c.getDouble(c.getColumnIndexOrThrow("zcr_std")),
                centroidMean = c.getDouble(c.getColumnIndexOrThrow("centroid_mean")),
                centroidStd = c.getDouble(c.getColumnIndexOrThrow("centroid_std")),
                rolloffMean = c.getDouble(c.getColumnIndexOrThrow("rolloff_mean")),
                rolloffStd = c.getDouble(c.getColumnIndexOrThrow("rolloff_std")),
                bandsMean = bandsMean,
                bandsStd = bandsStd,
                sampleCount = c.getInt(c.getColumnIndexOrThrow("sample_count")),
                updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at"))
            )
        }
    }

    fun hasOwnerProfile(): Boolean = getOwnerProfile() != null

    fun clearOwnerProfile() {
        writableDatabase.delete("owner_voice_profile", null, null)
    }

    // ----- Custom dictionary -----

    fun addWord(rawWord: String): Boolean {
        val word = rawWord.trim()
        if (word.isEmpty()) return false
        val values = ContentValues().apply {
            put("word", word)
            put("added_at", System.currentTimeMillis())
        }
        val id = writableDatabase.insertWithOnConflict(
            "dictionary", null, values, SQLiteDatabase.CONFLICT_IGNORE
        )
        return id != -1L
    }

    fun removeWord(rawWord: String): Boolean {
        val word = rawWord.trim()
        if (word.isEmpty()) return false
        val rows = writableDatabase.delete("dictionary", "LOWER(word) = LOWER(?)", arrayOf(word))
        return rows > 0
    }

    fun listWords(): List<String> {
        val out = mutableListOf<String>()
        readableDatabase.rawQuery("SELECT word FROM dictionary ORDER BY word COLLATE NOCASE ASC", null)
            .use { c ->
                while (c.moveToNext()) {
                    out.add(c.getString(0))
                }
            }
        return out
    }

    fun dictionaryJson(): String {
        val arr = JSONArray()
        listWords().forEach { arr.put(it) }
        return arr.toString()
    }

    companion object {
        private const val DB_NAME = "ultron.db"
        private const val DB_VERSION = 1

        @Volatile
        private var instance: UltronDb? = null

        fun get(context: Context): UltronDb =
            instance ?: synchronized(this) {
                instance ?: UltronDb(context).also { instance = it }
            }
    }
}
