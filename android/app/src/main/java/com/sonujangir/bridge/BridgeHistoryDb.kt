package com.sonujangir.bridge

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class LocalHistoryRecord(
    val id: Long,
    val rid: String,
    val tsMs: Long,
    val tool: String,
    val command: String,
    val riskLevel: String,
    val outcome: String,
    val digestShort: String
)

/**
 * Local SQLite history store for phone-side searchable approval & security audit persistence.
 */
class BridgeHistoryDb(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS approval_history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                rid TEXT NOT NULL,
                ts_ms INTEGER NOT NULL,
                tool TEXT NOT NULL,
                command TEXT NOT NULL,
                risk_level TEXT NOT NULL,
                outcome TEXT NOT NULL,
                digest_short TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_history_ts ON approval_history(ts_ms DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS approval_history")
        onCreate(db)
    }

    fun recordDecision(
        rid: String,
        tool: String,
        command: String,
        riskLevel: String,
        outcome: String,
        digest: String
    ) {
        try {
            val db = writableDatabase
            val cv = ContentValues().apply {
                put("rid", rid)
                put("ts_ms", System.currentTimeMillis())
                put("tool", tool)
                put("command", command.take(500))
                put("risk_level", riskLevel.ifEmpty { "low" })
                put("outcome", outcome)
                put("digest_short", digest.take(16))
            }
            db.insert("approval_history", null, cv)
            // Keep most recent 250 entries cleanly bounded
            db.execSQL("DELETE FROM approval_history WHERE id NOT IN (SELECT id FROM approval_history ORDER BY ts_ms DESC LIMIT 250)")
        } catch (_: Throwable) {
        }
    }

    fun updateOutcomeByRid(rid: String, outcome: String) {
        if (rid.isBlank()) return
        try {
            val db = writableDatabase
            val cv = ContentValues().apply { put("outcome", outcome) }
            db.update("approval_history", cv, "rid = ?", arrayOf(rid))
        } catch (_: Throwable) {
        }
    }

    fun queryRecent(filter: String = "", limit: Int = 50): List<LocalHistoryRecord> {
        val out = mutableListOf<LocalHistoryRecord>()
        try {
            val db = readableDatabase
            val needle = filter.trim()
            val cursor = if (needle.isEmpty()) {
                db.rawQuery(
                    "SELECT id, rid, ts_ms, tool, command, risk_level, outcome, digest_short FROM approval_history ORDER BY ts_ms DESC LIMIT ?",
                    arrayOf(limit.toString())
                )
            } else {
                val pat = "%$needle%"
                db.rawQuery(
                    "SELECT id, rid, ts_ms, tool, command, risk_level, outcome, digest_short FROM approval_history WHERE command LIKE ? OR outcome LIKE ? OR risk_level LIKE ? ORDER BY ts_ms DESC LIMIT ?",
                    arrayOf(pat, pat, pat, limit.toString())
                )
            }
            cursor.use { c ->
                while (c.moveToNext()) {
                    out.add(
                        LocalHistoryRecord(
                            id = c.getLong(0),
                            rid = c.getString(1),
                            tsMs = c.getLong(2),
                            tool = c.getString(3),
                            command = c.getString(4),
                            riskLevel = c.getString(5),
                            outcome = c.getString(6),
                            digestShort = c.getString(7)
                        )
                    )
                }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    companion object {
        private const val DB_NAME = "bridge_local_history.db"
        private const val DB_VERSION = 1
    }
}
