package io.github.mangi.eta.data.db

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration

@Database(
    entities = [
        AgentTextChunkEntity::class,
        ConversationEntity::class,
        ConversationContextCheckpointEntity::class,
        ConversationMessageEntity::class,
        ConversationStateEntity::class,
        ProviderEntity::class,
        ProviderModelEntity::class,
        RuntimeResultEntity::class,
        RuntimeArchiveRunEntity::class,
        RuntimeArchiveEventEntity::class,
        RuntimeInFlightRunEntity::class,
        RuntimeInFlightEventEntity::class,
        SkillRegistryEntity::class,
        McpServerEntity::class,
        CharacterEntity::class,
        UserPersonaEntity::class,
        ScheduledTaskEntity::class,
        ScheduledTaskRunEntity::class,
        ProjectEntity::class,
        SubagentSessionEntity::class,
    ],
    version = EtaDatabase.SCHEMA_VERSION,
    exportSchema = true,
)
internal abstract class EtaDatabase : RoomDatabase() {
    abstract fun conversationDao(): ConversationDao
    abstract fun providerDao(): ProviderDao
    abstract fun runtimeRunDao(): RuntimeRunDao
    abstract fun skillDao(): SkillDao
    abstract fun mcpServerDao(): McpServerDao
    abstract fun characterDao(): CharacterDao
    abstract fun scheduledTaskDao(): ScheduledTaskDao
    abstract fun projectDao(): ProjectDao
    abstract fun subagentSessionDao(): SubagentSessionDao

    companion object {
        /**
         * 当前 schema 版本。
         *
         * 必须高于所有已发布血统：旧 fork ≤29、4.2.0=31、4.3.x=32、5.0.x=33、5.1.x=34、上游 3.4.4=27。
         * 同一号码在不同血统含义不同，且上游会抢占号码（3.4.2 占了 24/25、3.4.3 占了 26、3.4.4 占了 27）。
         */
        internal const val SCHEMA_VERSION = 39

        /**
         * 允许走破坏性重建（清库）的起始版本。
         *
         * 只有 1–5 这几个上游极早期版本没有迁移入口（[MIGRATIONS] 从 6→7 开始），
         * 它们的结构已无法还原，保留清库兜底是唯一可行选择。
         *
         * 除此之外一律不兜底。原先用的是无条件的
         * `fallbackToDestructiveMigration(dropAllTables = true)`，后果是任何
         * 迁移缺口、任何降级安装都会**静默清空用户全部数据**——不崩溃、不报错，
         * 用户只会发现「聊天记录没了」。改成白名单后，这些情况会让 Room 抛出
         * 明确的 `IllegalStateException`：崩溃可见、可上报、可回滚版本。
         */
        private val DESTRUCTIVE_FALLBACK_VERSIONS = intArrayOf(1, 2, 3, 4, 5)

        @Volatile
        private var instance: EtaDatabase? = null

        fun get(context: Context): EtaDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    EtaDatabase::class.java,
                    "eta.db",
                )
                    .addMigrations(*MIGRATIONS)
                    .addCallback(object : Callback() {
                        override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                            createTextChunkCleanup(db)
                            createSubagentCleanup(db)
                        }
                        override fun onOpen(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                            createTextChunkCleanup(db)
                            createSubagentCleanup(db)
                        }
                    })
                    .fallbackToDestructiveMigrationFrom(
                        dropAllTables = true,
                        *DESTRUCTIVE_FALLBACK_VERSIONS,
                    )
                    .build()
                    .also { instance = it }
            }

        @VisibleForTesting
        internal fun closeForTests() {
            synchronized(this) {
                instance?.close()
                instance = null
            }
        }

        internal val MIGRATION_19_20 = Migration(19, 20) { database ->
            database.execSQL("ALTER TABLE conversation_context_checkpoints ADD COLUMN journal_json TEXT NOT NULL DEFAULT ''")
            database.execSQL("ALTER TABLE runtime_inflight_runs ADD COLUMN transcript_json TEXT NOT NULL DEFAULT '[]'")
            database.execSQL("CREATE TABLE IF NOT EXISTS agent_text_chunks (" +
                "owner_table TEXT NOT NULL, owner_id TEXT NOT NULL, field TEXT NOT NULL, " +
                "chunk_index INTEGER NOT NULL, content TEXT NOT NULL, " +
                "PRIMARY KEY(owner_table, owner_id, field, chunk_index))")
            database.execSQL("UPDATE conversation_context_checkpoints SET journal_json = history_json")
            HistoryPayloadMigration.migrate(database)
            createTextChunkCleanup(database)
        }

        internal val MIGRATION_20_21 = Migration(20, 21) { database ->
            database.execSQL("ALTER TABLE conversations ADD COLUMN roleplay_json TEXT NOT NULL DEFAULT ''")
            database.execSQL("ALTER TABLE conversations ADD COLUMN revisions_json TEXT NOT NULL DEFAULT ''")
            listOf("runtime_results", "runtime_archive_runs", "runtime_inflight_runs").forEach { table ->
                database.execSQL("ALTER TABLE $table ADD COLUMN rewrite_target_message_id TEXT")
            }
            database.execSQL("CREATE TABLE IF NOT EXISTS roleplay_characters (" +
                "id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, card_json TEXT NOT NULL, " +
                "avatar_path TEXT, archived INTEGER NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)")
            database.execSQL("CREATE TABLE IF NOT EXISTS roleplay_user_persona (" +
                "id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, description TEXT NOT NULL)")
            createTextChunkCleanup(database)
        }

        internal val MIGRATION_21_22 = Migration(21, 22) { database ->
            database.execSQL("ALTER TABLE conversations ADD COLUMN model_id TEXT")
        }

        internal val MIGRATION_22_23 = Migration(22, 23) { database ->
            database.execSQL("ALTER TABLE model_providers ADD COLUMN auth_mode TEXT NOT NULL DEFAULT 'api_key'")
        }

        internal val MIGRATION_23_24 = Migration(23, 24) { database ->
            database.execSQL("ALTER TABLE conversations ADD COLUMN is_pinned INTEGER NOT NULL DEFAULT 0")
        }

        internal val MIGRATION_24_25 = Migration(24, 25) { database ->
            database.execSQL("ALTER TABLE conversation_messages ADD COLUMN step_count INTEGER")
            database.execSQL("ALTER TABLE conversation_messages ADD COLUMN llm_ms INTEGER")
            database.execSQL("ALTER TABLE conversation_messages ADD COLUMN tool_ms INTEGER")
            database.execSQL("ALTER TABLE conversation_messages ADD COLUMN ttft_ms INTEGER")
            database.execSQL("ALTER TABLE conversation_messages ADD COLUMN ttft_steps INTEGER")
            database.execSQL("ALTER TABLE conversation_messages ADD COLUMN decode_ms INTEGER")
            database.execSQL("ALTER TABLE conversation_messages ADD COLUMN decode_tokens INTEGER")
        }

        internal val MIGRATION_25_26 = Migration(25, 26) { database ->
            database.execSQL("ALTER TABLE conversation_messages ADD COLUMN cache_write_tokens INTEGER")
            database.execSQL("ALTER TABLE conversation_messages ADD COLUMN compaction_archive_id TEXT")
        }

        internal val MIGRATION_26_27 = Migration(26, 27) { database ->
            database.execSQL("ALTER TABLE mcp_servers ADD COLUMN tools_truncation_reason TEXT")
        }

        /**
         * 列是否存在（PRAGMA table_info）；用于幂等地补列。
         *
         * 表不存在时直接返回 false，交由 [addColumnIfMissing] 跳过——不要在这里
         * 建表，建表是调用方显式声明的责任。
         */
        private fun androidx.sqlite.db.SupportSQLiteDatabase.hasColumn(table: String, column: String): Boolean {
            if (!hasTable(this, table)) return false
            return query("PRAGMA table_info($table)").use { cursor ->
                var found = false
                while (cursor.moveToNext()) {
                    if (cursor.getString(1) == column) {
                        found = true
                        break
                    }
                }
                found
            }
        }

        private fun androidx.sqlite.db.SupportSQLiteDatabase.addColumnIfMissing(
            table: String,
            column: String,
            definition: String,
        ) {
            // 表不存在时补列没有意义，也不该让整条迁移失败；缺表由收敛器里显式的
            // CREATE TABLE IF NOT EXISTS 负责，这里的静默跳过不会掩盖问题。
            if (!hasTable(this, table)) return
            if (!hasColumn(table, column)) execSQL("ALTER TABLE $table ADD COLUMN $column $definition")
        }

        /**
         * 幂等 schema 收敛器：把任意历史血统的库对齐到当前结构。
         *
         * 四处差异全部用存在性检查处理，重复执行安全：
         * - fork 自建的三张表（旧线有、我们和上游都没有）
         * - auth_mode（上游 23 才加，fork 早期版本缺）
         * - is_pinned 与 7 个性能统计列（上游 24 / 25）
         * - cache_write_tokens 与 compaction_archive_id（上游 26）
         *
         * 不做这一步的后果不是报错而是静默清库：Room 找不到迁移路径时会走
         * fallbackToDestructiveMigration，用户升级后数据凭空消失。
         */
        private fun androidx.sqlite.db.SupportSQLiteDatabase.convergeToCurrentSchema() {
            execSQL("DROP TABLE IF EXISTS conversation_todos")
            execSQL("DROP TABLE IF EXISTS agent_tasks")
            execSQL("DROP TABLE IF EXISTS conversation_plans")
            addColumnIfMissing("model_providers", "auth_mode", "TEXT NOT NULL DEFAULT 'api_key'")
            addColumnIfMissing("conversations", "is_pinned", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing("conversation_messages", "step_count", "INTEGER")
            addColumnIfMissing("conversation_messages", "llm_ms", "INTEGER")
            addColumnIfMissing("conversation_messages", "tool_ms", "INTEGER")
            addColumnIfMissing("conversation_messages", "ttft_ms", "INTEGER")
            addColumnIfMissing("conversation_messages", "ttft_steps", "INTEGER")
            addColumnIfMissing("conversation_messages", "decode_ms", "INTEGER")
            addColumnIfMissing("conversation_messages", "decode_tokens", "INTEGER")
            // 上游 3.4.4（27）：工具发现被截断时的原因，仅用于提示分页。
            addColumnIfMissing("mcp_servers", "tools_truncation_reason", "TEXT")
            addColumnIfMissing("conversation_messages", "cache_write_tokens", "INTEGER")
            addColumnIfMissing("conversation_messages", "compaction_archive_id", "TEXT")
            // 上游 3.4.4+（27）：Vertex AI 端点配置列。
            addColumnIfMissing("model_providers", "vertex_project", "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing("model_providers", "vertex_location", "TEXT NOT NULL DEFAULT 'global'")
            // 上游 3.4.4+（28-30）：定时任务表。收敛器只补列不建表，从旧版本直达 35 时
            // scheduled_tasks / scheduled_task_runs 缺失会让 Room 校验失败，故显式补建。
            execSQL(
                "CREATE TABLE IF NOT EXISTS scheduled_tasks (" +
                    "id TEXT NOT NULL PRIMARY KEY, " +
                    "name TEXT NOT NULL, " +
                    "prompt TEXT NOT NULL, " +
                    "enabled INTEGER NOT NULL, " +
                    "trigger_kind TEXT NOT NULL, " +
                    "schedule_json TEXT NOT NULL, " +
                    "misfire_policy TEXT NOT NULL, " +
                    "misfire_window_minutes INTEGER NOT NULL, " +
                    "quiet_hours_json TEXT NOT NULL, " +
                    "delivery_mode TEXT NOT NULL, " +
                    "session_mode TEXT NOT NULL, " +
                    "dedicated_conversation_key TEXT, " +
                    "model_id TEXT, " +
                    "reasoning_effort TEXT, " +
                    "capabilities_json TEXT NOT NULL, " +
                    "timeout_seconds INTEGER NOT NULL, " +
                    "memo TEXT NOT NULL, " +
                    "memo_updated_at INTEGER NOT NULL, " +
                    "next_run_at INTEGER, " +
                    "last_run_at INTEGER, " +
                    "last_status TEXT, " +
                    "last_summary TEXT NOT NULL, " +
                    "consecutive_failures INTEGER NOT NULL, " +
                    "auto_disabled_reason TEXT, " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL)"
            )
            execSQL(
                "CREATE INDEX IF NOT EXISTS index_scheduled_tasks_enabled_next_run_at " +
                    "ON scheduled_tasks (enabled, next_run_at)"
            )
            execSQL(
                "CREATE TABLE IF NOT EXISTS scheduled_task_runs (" +
                    "id TEXT NOT NULL PRIMARY KEY, " +
                    "task_id TEXT NOT NULL, " +
                    "trigger_source TEXT NOT NULL, " +
                    "scheduled_for_at INTEGER, " +
                    "started_at INTEGER NOT NULL, " +
                    "finished_at INTEGER, " +
                    "status TEXT NOT NULL, " +
                    "summary TEXT NOT NULL, " +
                    "notified INTEGER NOT NULL, " +
                    "archive_conversation_key TEXT, " +
                    "model_label TEXT NOT NULL, " +
                    "FOREIGN KEY(task_id) REFERENCES scheduled_tasks(id) ON DELETE CASCADE)"
            )
            execSQL(
                "CREATE INDEX IF NOT EXISTS index_scheduled_task_runs_task_id_started_at " +
                    "ON scheduled_task_runs (task_id, started_at)"
            )
            execSQL(
                "CREATE INDEX IF NOT EXISTS index_scheduled_task_runs_status " +
                    "ON scheduled_task_runs (status)"
            )
            addColumnIfMissing("scheduled_tasks", "show_running_notification", "INTEGER NOT NULL DEFAULT 0")
            // 上游 31 新增：模型回复的结构化参考来源列表。
            addColumnIfMissing("conversation_messages", "sources_json", "TEXT NOT NULL DEFAULT '[]'")
            // 上游 1f9164bf（31→35）新增：项目表、会话归属列、模型覆盖列。
            // 收敛器只补列不建表，从旧版本直达当前版本时缺 projects 表会让 Room 校验失败，故显式补建。
            execSQL(
                "CREATE TABLE IF NOT EXISTS projects (" +
                    "id TEXT NOT NULL PRIMARY KEY, " +
                    "name TEXT NOT NULL, " +
                    "instructions TEXT NOT NULL, " +
                    "working_dir_kind TEXT NOT NULL DEFAULT 'none', " +
                    "working_dir_path TEXT, " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL)"
            )
            addColumnIfMissing("conversations", "project_id", "TEXT")
            execSQL(
                "CREATE INDEX IF NOT EXISTS index_conversations_project_id ON conversations (project_id)"
            )
            addColumnIfMissing("provider_models", "api_protocol_override", "TEXT")
            addColumnIfMissing("provider_models", "base_url_override", "TEXT")
            addColumnIfMissing("provider_models", "max_output_tokens", "INTEGER")
            addColumnIfMissing("provider_models", "reasoning_field", "TEXT")
            // 上游 3dc41f20（35→36）新增：同构子智能体会话表。
            // 收敛器只补列不建表，从旧版本直达当前版本时缺该表会让 Room 校验失败，故显式补建。
            execSQL(
                "CREATE TABLE IF NOT EXISTS subagent_sessions (" +
                    "id TEXT NOT NULL, " +
                    "session_scope_key TEXT NOT NULL, " +
                    "subagent_id TEXT NOT NULL, " +
                    "conversation_id TEXT, " +
                    "parent_tool_call_id TEXT NOT NULL, " +
                    "description TEXT NOT NULL, " +
                    "prompt TEXT NOT NULL, " +
                    "readonly_mode INTEGER NOT NULL, " +
                    "forked_context INTEGER NOT NULL, " +
                    "model_id TEXT NOT NULL, " +
                    "model_display_name TEXT NOT NULL, " +
                    "status TEXT NOT NULL, " +
                    "stop_reason TEXT NOT NULL, " +
                    "transcript_json TEXT NOT NULL, " +
                    "steps_json TEXT NOT NULL, " +
                    "output_text TEXT NOT NULL, " +
                    "error_text TEXT, " +
                    "usage_json TEXT NOT NULL, " +
                    "total_tool_steps INTEGER NOT NULL, " +
                    "has_sensitive_reads INTEGER NOT NULL, " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL, " +
                    "PRIMARY KEY(id))"
            )
            execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS index_subagent_sessions_session_scope_key_subagent_id " +
                    "ON subagent_sessions(session_scope_key, subagent_id)"
            )
            execSQL(
                "CREATE INDEX IF NOT EXISTS index_subagent_sessions_conversation_id " +
                    "ON subagent_sessions(conversation_id)"
            )
            // Entity 声明了三个索引，缺一个 Room 校验就会失败（迁移测试实测报
            // IllegalStateException at RoomConnectionManager）。前两个补完时漏了这个。
            execSQL(
                "CREATE INDEX IF NOT EXISTS index_subagent_sessions_updated_at " +
                    "ON subagent_sessions(updated_at)"
            )
            // 上游 MIGRATION_35_36 末尾会建这两个触发器；收敛器替代了那条逐级迁移，
            // 只建表和索引会漏掉触发器——迁移测试实测「删除会话后子智能体会话未被清理」。
            // createSubagentCleanup 内部有 hasTable 判断，重复调用安全。
            createTextChunkCleanup(this)
            createSubagentCleanup(this)
        }

        internal fun upgradeSchemaToLatest(from: Int): Migration =
            Migration(from, SCHEMA_VERSION) { database -> database.convergeToCurrentSchema() }

        internal val MIGRATION_23_39 = upgradeSchemaToLatest(23)
        internal val MIGRATION_24_39 = upgradeSchemaToLatest(24)
        internal val MIGRATION_25_39 = upgradeSchemaToLatest(25)
        internal val MIGRATION_26_39 = upgradeSchemaToLatest(26)
        internal val MIGRATION_27_39 = upgradeSchemaToLatest(27)
        internal val MIGRATION_28_39 = upgradeSchemaToLatest(28)
        internal val MIGRATION_29_39 = upgradeSchemaToLatest(29)
        internal val MIGRATION_30_39 = upgradeSchemaToLatest(30)
        internal val MIGRATION_31_39 = upgradeSchemaToLatest(31)
        internal val MIGRATION_32_39 = upgradeSchemaToLatest(32)
        internal val MIGRATION_33_39 = upgradeSchemaToLatest(33)
        internal val MIGRATION_34_39 = upgradeSchemaToLatest(34)
        internal val MIGRATION_36_39 = upgradeSchemaToLatest(36)
        internal val MIGRATION_37_39 = upgradeSchemaToLatest(37)
        internal val MIGRATION_38_39 = upgradeSchemaToLatest(38)

        /**
         * 全部迁移（单一来源）。
         *
         * 收在这里而不是内联在 addMigrations(...) 里，是为了让守卫测试能对它断言：
         * 少了任一版本号的迁移，Room 会走 fallbackToDestructiveMigration 静默清库，
         * 而这种问题在开发期完全看不出来（新装用户的库版本永远是最新的）。
         *
         * 上游 6..26 的链保留（上游老设备的常规升级路径）；
         * 23..36 各有一条直达当前版本的收敛器（三条血统都在此收敛）。
         */
        internal val MIGRATIONS: Array<Migration> by lazy {
            arrayOf(
                MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10,
                MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14,
                MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17, MIGRATION_17_18,
                MIGRATION_18_19, MIGRATION_19_20, MIGRATION_20_21, MIGRATION_21_22,
                MIGRATION_22_23, MIGRATION_23_24, MIGRATION_24_25, MIGRATION_25_26,
                MIGRATION_23_39, MIGRATION_24_39, MIGRATION_25_39, MIGRATION_26_39,
                MIGRATION_27_39, MIGRATION_28_39, MIGRATION_29_39, MIGRATION_30_39,
                MIGRATION_31_39, MIGRATION_32_39, MIGRATION_33_39, MIGRATION_34_39,
                MIGRATION_35_36, MIGRATION_36_39, MIGRATION_37_39, MIGRATION_38_39,
            )
        }

        internal val MIGRATION_27_28 = Migration(27, 28) { database ->
            database.execSQL("ALTER TABLE model_providers ADD COLUMN vertex_project TEXT NOT NULL DEFAULT ''")
            database.execSQL("ALTER TABLE model_providers ADD COLUMN vertex_location TEXT NOT NULL DEFAULT 'global'")
        }

        internal val MIGRATION_28_29 = Migration(28, 29) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS scheduled_tasks (" +
                    "id TEXT NOT NULL PRIMARY KEY, " +
                    "name TEXT NOT NULL, " +
                    "prompt TEXT NOT NULL, " +
                    "enabled INTEGER NOT NULL, " +
                    "trigger_kind TEXT NOT NULL, " +
                    "schedule_json TEXT NOT NULL, " +
                    "misfire_policy TEXT NOT NULL, " +
                    "misfire_window_minutes INTEGER NOT NULL, " +
                    "quiet_hours_json TEXT NOT NULL, " +
                    "delivery_mode TEXT NOT NULL, " +
                    "session_mode TEXT NOT NULL, " +
                    "dedicated_conversation_key TEXT, " +
                    "model_id TEXT, " +
                    "reasoning_effort TEXT, " +
                    "capabilities_json TEXT NOT NULL, " +
                    "timeout_seconds INTEGER NOT NULL, " +
                    "memo TEXT NOT NULL, " +
                    "memo_updated_at INTEGER NOT NULL, " +
                    "next_run_at INTEGER, " +
                    "last_run_at INTEGER, " +
                    "last_status TEXT, " +
                    "last_summary TEXT NOT NULL, " +
                    "consecutive_failures INTEGER NOT NULL, " +
                    "auto_disabled_reason TEXT, " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_scheduled_tasks_enabled_next_run_at " +
                    "ON scheduled_tasks (enabled, next_run_at)"
            )
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS scheduled_task_runs (" +
                    "id TEXT NOT NULL PRIMARY KEY, " +
                    "task_id TEXT NOT NULL, " +
                    "trigger_source TEXT NOT NULL, " +
                    "scheduled_for_at INTEGER, " +
                    "started_at INTEGER NOT NULL, " +
                    "finished_at INTEGER, " +
                    "status TEXT NOT NULL, " +
                    "summary TEXT NOT NULL, " +
                    "notified INTEGER NOT NULL, " +
                    "archive_conversation_key TEXT, " +
                    "model_label TEXT NOT NULL, " +
                    "FOREIGN KEY(task_id) REFERENCES scheduled_tasks(id) ON DELETE CASCADE)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_scheduled_task_runs_task_id_started_at " +
                    "ON scheduled_task_runs (task_id, started_at)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_scheduled_task_runs_status " +
                    "ON scheduled_task_runs (status)"
            )
        }

        internal val MIGRATION_29_30 = Migration(29, 30) { database ->
            database.execSQL(
                "ALTER TABLE scheduled_tasks ADD COLUMN show_running_notification INTEGER NOT NULL DEFAULT 0"
            )
        }

        internal val MIGRATION_30_31 = Migration(30, 31) { database ->
            database.execSQL(
                "ALTER TABLE conversation_messages ADD COLUMN sources_json TEXT NOT NULL DEFAULT '[]'"
            )
        }

        internal val MIGRATION_31_32 = Migration(31, 32) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS projects (" +
                    "id TEXT NOT NULL PRIMARY KEY, " +
                    "name TEXT NOT NULL, " +
                    "instructions TEXT NOT NULL, " +
                    "working_dir_kind TEXT NOT NULL DEFAULT 'none', " +
                    "working_dir_path TEXT, " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL)"
            )
            database.execSQL("ALTER TABLE conversations ADD COLUMN project_id TEXT")
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_conversations_project_id ON conversations (project_id)"
            )
        }

        internal val MIGRATION_32_33 = Migration(32, 33) { database ->
            database.execSQL("ALTER TABLE provider_models ADD COLUMN api_protocol_override TEXT")
            database.execSQL("ALTER TABLE provider_models ADD COLUMN base_url_override TEXT")
        }

        internal val MIGRATION_33_34 = Migration(33, 34) { database ->
            database.execSQL("ALTER TABLE provider_models ADD COLUMN max_output_tokens INTEGER")
        }

        internal val MIGRATION_34_35 = Migration(34, 35) { database ->
            database.execSQL("ALTER TABLE provider_models ADD COLUMN reasoning_field TEXT")
        }

        internal val MIGRATION_35_36 = Migration(35, 36) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS subagent_sessions (" +
                    "id TEXT NOT NULL, " +
                    "session_scope_key TEXT NOT NULL, " +
                    "subagent_id TEXT NOT NULL, " +
                    "conversation_id TEXT, " +
                    "parent_tool_call_id TEXT NOT NULL, " +
                    "description TEXT NOT NULL, " +
                    "prompt TEXT NOT NULL, " +
                    "readonly_mode INTEGER NOT NULL, " +
                    "forked_context INTEGER NOT NULL, " +
                    "model_id TEXT NOT NULL, " +
                    "model_display_name TEXT NOT NULL, " +
                    "status TEXT NOT NULL, " +
                    "stop_reason TEXT NOT NULL, " +
                    "transcript_json TEXT NOT NULL, " +
                    "steps_json TEXT NOT NULL, " +
                    "output_text TEXT NOT NULL, " +
                    "error_text TEXT, " +
                    "usage_json TEXT NOT NULL, " +
                    "total_tool_steps INTEGER NOT NULL, " +
                    "has_sensitive_reads INTEGER NOT NULL, " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL, " +
                    "PRIMARY KEY(id))"
            )
            database.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS index_subagent_sessions_session_scope_key_subagent_id " +
                    "ON subagent_sessions(session_scope_key, subagent_id)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_subagent_sessions_conversation_id " +
                    "ON subagent_sessions(conversation_id)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_subagent_sessions_updated_at " +
                    "ON subagent_sessions(updated_at)"
            )
            createTextChunkCleanup(database)
            createSubagentCleanup(database)
        }

        private fun createSubagentCleanup(database: androidx.sqlite.db.SupportSQLiteDatabase) {
            if (!hasTable(database, "subagent_sessions")) return
            database.execSQL(
                "CREATE TRIGGER IF NOT EXISTS conversations_subagent_cleanup AFTER DELETE ON conversations " +
                    "BEGIN DELETE FROM subagent_sessions WHERE conversation_id = OLD.id OR session_scope_key = OLD.id; END"
            )
        }

        private fun hasTable(database: androidx.sqlite.db.SupportSQLiteDatabase, name: String): Boolean =
            database.query(
                "SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?",
                arrayOf(name),
            ).use { it.moveToFirst() }

        private fun createTextChunkCleanup(database: androidx.sqlite.db.SupportSQLiteDatabase) {
            mapOf("runtime_results" to "run_id", "runtime_archive_runs" to "archive_run_id",
                "runtime_inflight_runs" to "run_id", "conversation_context_checkpoints" to "conversation_id",
                "conversation_messages" to "id", "conversations" to "id",
                "mcp_servers" to "id")
                .plus(if (database.version >= 21 || hasTable(database, "roleplay_characters")) {
                    mapOf("roleplay_characters" to "id", "roleplay_user_persona" to "id")
                } else emptyMap())
                .plus(if (database.version >= 36 || hasTable(database, "subagent_sessions")) {
                    mapOf("subagent_sessions" to "id")
                } else emptyMap())
                .forEach { (table, key) ->
                    database.execSQL("CREATE TRIGGER IF NOT EXISTS ${table}_text_cleanup AFTER DELETE ON $table " +
                        "BEGIN DELETE FROM agent_text_chunks WHERE owner_table = '$table' AND owner_id = OLD.$key; END")
                }
        }

        internal val MIGRATION_18_19 = Migration(18, 19) { database ->
            listOf("runtime_results", "runtime_archive_runs", "runtime_inflight_runs").forEach { table ->
                database.execSQL("ALTER TABLE $table ADD COLUMN context_snapshot_json TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE $table ADD COLUMN operation TEXT NOT NULL DEFAULT 'chat'")
            }
        }

        internal val MIGRATION_6_7 = Migration(6, 7) { database ->
            database.execSQL(
                "ALTER TABLE runtime_results ADD COLUMN transcript_json TEXT NOT NULL DEFAULT '[]'"
            )
            database.execSQL(
                "ALTER TABLE runtime_archive_runs ADD COLUMN transcript_json TEXT NOT NULL DEFAULT '[]'"
            )
        }

        internal val MIGRATION_16_17 = Migration(16, 17) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS mcp_servers (" +
                    "id TEXT NOT NULL, " +
                    "name TEXT NOT NULL, " +
                    "url TEXT NOT NULL, " +
                    "enabled INTEGER NOT NULL, " +
                    "protocol_mode TEXT NOT NULL, " +
                    "authorization_type TEXT NOT NULL, " +
                    "tools_json TEXT NOT NULL, " +
                    "enabled_tool_names_json TEXT NOT NULL, " +
                    "created_at INTEGER NOT NULL, " +
                    "sort_order INTEGER NOT NULL, " +
                    "last_refreshed_at INTEGER, " +
                    "last_protocol_version TEXT, " +
                    "PRIMARY KEY(id))"
            )
        }

        internal val MIGRATION_17_18 = Migration(17, 18) { database ->
            database.execSQL("ALTER TABLE mcp_servers ADD COLUMN tools_expire_at INTEGER")
        }

        internal val MIGRATION_7_8 = Migration(7, 8) { database ->
            database.execSQL(
                "ALTER TABLE conversations ADD COLUMN " +
                    "applied_runtime_run_ids_json TEXT NOT NULL DEFAULT '[]'"
            )
        }

        internal val MIGRATION_8_9 = Migration(8, 9) { database ->
            database.execSQL(
                "ALTER TABLE provider_models ADD COLUMN source TEXT NOT NULL DEFAULT 'manual'"
            )
            database.execSQL(
                "UPDATE provider_models SET source = 'catalog' WHERE is_built_in = 1"
            )
            // 旧版“添加自定义模型”会在打开编辑框时提前落下一条空记录。
            database.execSQL("DELETE FROM provider_models WHERE TRIM(model_id) = ''")
            // 只清理由旧版“新建对话”产生、且用户从未真正使用或命名过的占位记录。
            database.execSQL(
                "DELETE FROM conversations " +
                    "WHERE title = '新对话' " +
                    "AND TRIM(history_json) = '[]' " +
                    "AND TRIM(applied_runtime_run_ids_json) = '[]' " +
                    "AND NOT EXISTS (" +
                    "SELECT 1 FROM conversation_messages " +
                    "WHERE conversation_messages.conversation_id = conversations.id)"
            )
            database.execSQL(
                "DELETE FROM conversation_state WHERE selected_conversation_id NOT IN " +
                    "(SELECT id FROM conversations)"
            )
        }

        internal val MIGRATION_9_10 = Migration(9, 10) { database ->
            database.execSQL(
                "ALTER TABLE conversations ADD COLUMN " +
                    "reasoning_effort TEXT NOT NULL DEFAULT 'default'"
            )
            database.execSQL(
                "UPDATE conversations SET reasoning_effort = " +
                    "CASE WHEN thinking_enabled = 1 THEN 'default' ELSE 'off' END"
            )
            database.execSQL(
                "ALTER TABLE provider_models ADD COLUMN " +
                    "reasoning_capabilities_json TEXT NOT NULL DEFAULT 'null'"
            )
        }

        internal val MIGRATION_10_11 = Migration(10, 11) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS conversation_context_checkpoints (" +
                    "conversation_id TEXT NOT NULL, " +
                    "history_json TEXT NOT NULL, " +
                    "PRIMARY KEY(conversation_id), " +
                    "FOREIGN KEY(conversation_id) REFERENCES conversations(id) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)"
            )
            database.execSQL(
                "INSERT INTO conversation_context_checkpoints (conversation_id, history_json) " +
                    "SELECT id, history_json FROM conversations"
            )
            // SQL 内搬移完整正文；后续分块迁移负责行大小，不能因旧字段过大丢弃历史。
            database.execSQL("UPDATE conversations SET history_json = '[]'")
        }

        internal val MIGRATION_11_12 = Migration(11, 12) { database ->
            database.execSQL(
                "ALTER TABLE conversation_messages ADD COLUMN " +
                    "is_edited INTEGER NOT NULL DEFAULT 0"
            )
        }

        internal val MIGRATION_12_13 = Migration(12, 13) { database ->
            database.execSQL(
                "ALTER TABLE model_providers ADD COLUMN " +
                    "hosted_web_search_enabled INTEGER NOT NULL DEFAULT 0"
            )
        }

        internal val MIGRATION_13_14 = Migration(13, 14) { database ->
            database.execSQL(
                "ALTER TABLE runtime_archive_runs ADD COLUMN " +
                    "user_image_previews_json TEXT NOT NULL DEFAULT '[]'"
            )
        }

        internal val MIGRATION_14_15 = Migration(14, 15) { database ->
            database.execSQL(
                "ALTER TABLE provider_models ADD COLUMN context_window_override INTEGER"
            )
            database.execSQL(
                "ALTER TABLE provider_models ADD COLUMN reasoning_override INTEGER"
            )
            database.execSQL(
                "ALTER TABLE provider_models ADD COLUMN " +
                    "reasoning_capabilities_override_json TEXT NOT NULL DEFAULT 'null'"
            )
        }

        internal val MIGRATION_15_16 = Migration(15, 16) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS runtime_inflight_runs (" +
                    "run_id TEXT NOT NULL, " +
                    "owner_instance_id TEXT NOT NULL, " +
                    "handoff_id TEXT NOT NULL, " +
                    "handoff_source TEXT NOT NULL, " +
                    "handoff_payload TEXT NOT NULL, " +
                    "dismiss_entry_surface INTEGER NOT NULL, " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL, " +
                    "PRIMARY KEY(run_id))"
            )
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS runtime_inflight_events (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "run_id TEXT NOT NULL, " +
                    "sort_index INTEGER NOT NULL, " +
                    "event_json TEXT NOT NULL, " +
                    "FOREIGN KEY(run_id) REFERENCES runtime_inflight_runs(run_id) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_runtime_inflight_events_run_id " +
                    "ON runtime_inflight_events(run_id)"
            )
            database.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS " +
                    "index_runtime_inflight_events_run_id_sort_index " +
                    "ON runtime_inflight_events(run_id, sort_index)"
            )
        }
    }
}
