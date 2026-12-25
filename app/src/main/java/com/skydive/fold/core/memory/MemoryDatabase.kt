package com.skydive.fold.core.memory

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Lightweight SQLite storage for Tier-3 Long-Term Memory:
 * personal facts, learned App Playbooks, and task telemetry history.
 */
class MemoryDatabase(context: Context) :
    SQLiteOpenHelper(context, "skydive_fold_memory.db", null, 4) {

    companion object {
        private const val MAX_HISTORY_ROWS = 300
        private const val MAX_SESSION_SUMMARIES = 20
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        runCatching { db.enableWriteAheadLogging() }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE user_facts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                fact_key TEXT UNIQUE NOT NULL,
                fact_value TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE app_playbooks (
                package_name TEXT PRIMARY KEY,
                app_label TEXT NOT NULL,
                notes TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE task_history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                goal TEXT NOT NULL,
                status TEXT NOT NULL,
                dominant_tier TEXT NOT NULL,
                steps_count INTEGER NOT NULL,
                total_latency_ms INTEGER NOT NULL,
                estimated_cost_usd REAL NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_task_history_created_at ON task_history(created_at DESC)")
        createSessionSummariesTable(db)
        createLearnedSkillsTable(db)
        seedDefaultPlaybooks(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_task_history_created_at ON task_history(created_at DESC)")
            pruneHistoryTable(db)
        }
        if (oldVersion < 3) {
            createSessionSummariesTable(db)
        }
        if (oldVersion < 4) {
            createLearnedSkillsTable(db)
        }
    }

    private fun createLearnedSkillsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS learned_skills (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT UNIQUE NOT NULL,
                app_package TEXT NOT NULL,
                trigger_keywords TEXT NOT NULL,
                steps TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_learned_skills_app ON learned_skills(app_package, updated_at DESC)")
    }

    private fun createSessionSummariesTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS session_summaries (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                summary TEXT NOT NULL,
                apps_used TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_session_summaries_created_at ON session_summaries(created_at DESC)")
    }

    private fun pruneSessionSummariesTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            DELETE FROM session_summaries
            WHERE id NOT IN (
                SELECT id FROM session_summaries ORDER BY created_at DESC LIMIT $MAX_SESSION_SUMMARIES
            )
            """.trimIndent()
        )
    }

    private fun pruneHistoryTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            DELETE FROM task_history
            WHERE id NOT IN (
                SELECT id FROM task_history ORDER BY created_at DESC LIMIT $MAX_HISTORY_ROWS
            )
            """.trimIndent()
        )
    }

    private fun seedDefaultPlaybooks(db: SQLiteDatabase) {
        val defaults = listOf(
            Triple(
                "com.whatsapp",
                "WhatsApp",
                "แท็บแชตอยู่ด้านล่าง ปุ่มค้นหาอยู่มุมขวาบน ตรวจสอบชื่อผู้ติดต่อให้ตรงก่อนส่งข้อความ"
            ),
            Triple(
                "com.google.android.apps.maps",
                "Google Maps",
                "ช่องค้นหาอยู่ด้านบน เลื่อนแผงด้านล่างขึ้นเพื่อดูรูปภาพ เมนู และรีวิว"
            ),
            Triple(
                "com.android.settings",
                "การตั้งค่า Samsung One UI",
                "ใช้ไอคอนค้นหาที่มุมขวาบนของการตั้งค่าเพื่อไปยังตัวเลือกที่ต้องการได้ทันที"
            ),
            Triple(
                "com.tokopedia.tkpd",
                "Tokopedia",
                "ปิดแบนเนอร์โปรโมชันป๊อปอัปหากปรากฏ ใช้ปุ่มตัวกรอง (Filter) สำหรับคะแนน สถานที่ และราคา"
            ),
            Triple(
                "com.shopee.id",
                "Shopee",
                "มักมีป๊อปอัปโปรโมชันเด้งขึ้นเมื่อเปิดแอป—ปิดด้วยปุ่ม X ก่อนพิมพ์ในช่องค้นหา"
            )
        )
        val now = System.currentTimeMillis()
        for ((pkg, label, notes) in defaults) {
            val cv = ContentValues().apply {
                put("package_name", pkg)
                put("app_label", label)
                put("notes", notes)
                put("updated_at", now)
            }
            db.insertWithOnConflict("app_playbooks", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    fun upsertFact(key: String, value: String) {
        val cv = ContentValues().apply {
            put("fact_key", key.trim())
            put("fact_value", value.trim())
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("user_facts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deleteFact(id: Long) {
        writableDatabase.delete("user_facts", "id = ?", arrayOf(id.toString()))
    }

    fun getAllFacts(): List<UserFact> {
        val result = mutableListOf<UserFact>()
        readableDatabase.rawQuery(
            "SELECT id, fact_key, fact_value, updated_at FROM user_facts ORDER BY updated_at DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                result.add(
                    UserFact(
                        id = c.getLong(0),
                        key = c.getString(1),
                        value = c.getString(2),
                        updatedAtMs = c.getLong(3)
                    )
                )
            }
        }
        return result
    }

    fun upsertPlaybook(packageName: String, appLabel: String, notes: String) {
        val cv = ContentValues().apply {
            put("package_name", packageName.trim())
            put("app_label", appLabel.trim())
            put("notes", notes.trim())
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("app_playbooks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getPlaybook(packageName: String): AppPlaybook? {
        readableDatabase.rawQuery(
            "SELECT package_name, app_label, notes, updated_at FROM app_playbooks WHERE package_name = ?",
            arrayOf(packageName)
        ).use { c ->
            if (c.moveToFirst()) {
                return AppPlaybook(
                    packageName = c.getString(0),
                    appLabel = c.getString(1),
                    notes = c.getString(2),
                    updatedAtMs = c.getLong(3)
                )
            }
        }
        return null
    }

    fun deletePlaybook(packageName: String) {
        writableDatabase.delete("app_playbooks", "package_name = ?", arrayOf(packageName.trim()))
    }

    fun getAllPlaybooks(): List<AppPlaybook> {
        val result = mutableListOf<AppPlaybook>()
        readableDatabase.rawQuery(
            "SELECT package_name, app_label, notes, updated_at FROM app_playbooks ORDER BY updated_at DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                result.add(
                    AppPlaybook(
                        packageName = c.getString(0),
                        appLabel = c.getString(1),
                        notes = c.getString(2),
                        updatedAtMs = c.getLong(3)
                    )
                )
            }
        }
        return result
    }

    fun insertTaskRecord(record: TaskRecord) {
        val cv = ContentValues().apply {
            put("goal", record.goal)
            put("status", record.status)
            put("dominant_tier", record.dominantTier.name)
            put("steps_count", record.stepsCount)
            put("total_latency_ms", record.totalLatencyMs)
            put("estimated_cost_usd", record.estimatedCostUsd)
            put("created_at", record.createdAtMs)
        }
        val db = writableDatabase
        db.insert("task_history", null, cv)
        pruneHistoryTable(db)
    }

    fun getRecentTasks(limit: Int = 30): List<TaskRecord> {
        val result = mutableListOf<TaskRecord>()
        readableDatabase.rawQuery(
            "SELECT id, goal, status, dominant_tier, steps_count, total_latency_ms, estimated_cost_usd, created_at " +
                "FROM task_history ORDER BY created_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val tier = runCatching { ExecutionTier.valueOf(c.getString(3)) }
                    .getOrDefault(ExecutionTier.CLOUD_FRONTIER)
                result.add(
                    TaskRecord(
                        id = c.getLong(0),
                        goal = c.getString(1),
                        status = c.getString(2),
                        dominantTier = tier,
                        stepsCount = c.getInt(4),
                        totalLatencyMs = c.getLong(5),
                        estimatedCostUsd = c.getDouble(6),
                        createdAtMs = c.getLong(7)
                    )
                )
            }
        }
        return result
    }

    fun clearHistory() {
        writableDatabase.delete("task_history", null, null)
    }

    fun insertSessionSummary(summary: String, appsUsed: String, createdAtMs: Long = System.currentTimeMillis()) {
        val cv = ContentValues().apply {
            put("summary", summary.trim())
            put("apps_used", appsUsed.trim())
            put("created_at", createdAtMs)
        }
        val db = writableDatabase
        db.insert("session_summaries", null, cv)
        pruneSessionSummariesTable(db)
    }

    fun getRecentSessionSummaries(limit: Int = 5): List<SessionSummary> {
        val result = mutableListOf<SessionSummary>()
        readableDatabase.rawQuery(
            "SELECT id, summary, apps_used, created_at FROM session_summaries ORDER BY created_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                result.add(
                    SessionSummary(
                        id = c.getLong(0),
                        summary = c.getString(1),
                        appsUsed = c.getString(2),
                        createdAtMs = c.getLong(3)
                    )
                )
            }
        }
        return result
    }

    fun clearSessionSummaries() {
        writableDatabase.delete("session_summaries", null, null)
    }

    fun upsertSkill(
        name: String,
        appPackage: String,
        triggerKeywords: String,
        steps: String,
        updatedAtMs: Long = System.currentTimeMillis()
    ) {
        val cv = ContentValues().apply {
            put("name", name.trim())
            put("app_package", appPackage.trim())
            put("trigger_keywords", triggerKeywords.trim())
            put("steps", steps.trim())
            put("updated_at", updatedAtMs)
        }
        writableDatabase.insertWithOnConflict("learned_skills", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deleteSkill(id: Long) {
        writableDatabase.delete("learned_skills", "id = ?", arrayOf(id.toString()))
    }

    fun getAllSkills(limit: Int = 200): List<LearnedSkill> {
        val result = mutableListOf<LearnedSkill>()
        readableDatabase.rawQuery(
            "SELECT id, name, app_package, trigger_keywords, steps, updated_at " +
                "FROM learned_skills ORDER BY updated_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                result.add(
                    LearnedSkill(
                        id = c.getLong(0),
                        name = c.getString(1),
                        appPackage = c.getString(2),
                        triggerKeywords = c.getString(3),
                        steps = c.getString(4),
                        updatedAtMs = c.getLong(5)
                    )
                )
            }
        }
        return result
    }
}
