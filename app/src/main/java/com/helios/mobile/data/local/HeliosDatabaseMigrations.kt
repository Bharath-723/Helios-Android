package com.helios.mobile.data.local

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Explicit non-destructive Room schema migrations for [HeliosDatabase].
 */
object HeliosDatabaseMigrations {

    val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `task_executions` (
                    `request_id` TEXT NOT NULL,
                    `user_message_id` TEXT,
                    `route` TEXT,
                    `status` TEXT NOT NULL,
                    `side_effect_class` TEXT NOT NULL,
                    `tool_ids_csv` TEXT NOT NULL,
                    `step_count` INTEGER NOT NULL DEFAULT 0,
                    `completed_step_count` INTEGER NOT NULL DEFAULT 0,
                    `error_code` TEXT,
                    `error_summary` TEXT,
                    `recovery_dismissed` INTEGER NOT NULL DEFAULT 0,
                    `created_at` INTEGER NOT NULL,
                    `updated_at` INTEGER NOT NULL,
                    PRIMARY KEY(`request_id`)
                )
                """.trimIndent()
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_task_executions_status` ON `task_executions` (`status`)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_task_executions_updated_at` ON `task_executions` (`updated_at`)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_task_executions_created_at` ON `task_executions` (`created_at`)"
            )

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `step_executions` (
                    `step_id` TEXT NOT NULL,
                    `request_id` TEXT NOT NULL,
                    `step_index` INTEGER NOT NULL DEFAULT 0,
                    `tool_id` TEXT NOT NULL,
                    `side_effect_class` TEXT NOT NULL,
                    `status` TEXT NOT NULL,
                    `sanitized_summary` TEXT,
                    `error_code` TEXT,
                    `updated_at` INTEGER NOT NULL,
                    PRIMARY KEY(`request_id`, `step_id`),
                    FOREIGN KEY(`request_id`) REFERENCES `task_executions`(`request_id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_step_executions_request_id` ON `step_executions` (`request_id`)"
            )
        }
    }

    val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `pending_assistant_responses` (
                    `request_id` TEXT NOT NULL,
                    `message_id` TEXT NOT NULL,
                    `user_message_id` TEXT,
                    `response_text` TEXT NOT NULL,
                    `role` TEXT NOT NULL,
                    `route` TEXT,
                    `tool_ids_csv` TEXT NOT NULL,
                    `attempt_count` INTEGER NOT NULL DEFAULT 0,
                    `last_error_code` TEXT,
                    `last_error_summary` TEXT,
                    `created_at` INTEGER NOT NULL,
                    `updated_at` INTEGER NOT NULL,
                    PRIMARY KEY(`request_id`),
                    FOREIGN KEY(`request_id`) REFERENCES `task_executions`(`request_id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_pending_assistant_responses_message_id` ON `pending_assistant_responses` (`message_id`)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_pending_assistant_responses_created_at` ON `pending_assistant_responses` (`created_at`)"
            )
        }
    }
}
