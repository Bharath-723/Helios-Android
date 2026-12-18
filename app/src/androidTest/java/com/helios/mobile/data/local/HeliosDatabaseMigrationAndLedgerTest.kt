package com.helios.mobile.data.local

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.helios.mobile.data.local.entity.ChatMessageEntity
import com.helios.mobile.data.local.entity.StepExecutionEntity
import com.helios.mobile.data.local.entity.TaskExecutionEntity
import com.helios.mobile.data.repository.TaskExecutionRepositoryImpl
import com.helios.mobile.domain.agent.memory.ExecutionSideEffectClass
import com.helios.mobile.domain.agent.memory.ExecutionTaskStatus
import com.helios.mobile.domain.agent.memory.StartupRecoveryCoordinator
import com.helios.mobile.domain.agent.memory.StepExecutionRecord
import com.helios.mobile.domain.agent.memory.StepExecutionStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HeliosDatabaseMigrationAndLedgerTest {

    @get:Rule
    val migrationHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        HeliosDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun migrate1To2_preservesExistingChatMessages_andValidatesLedgerSchema() = runBlocking {
        val dbName = "helios-migration-test.db"
        InstrumentationRegistry.getInstrumentation().targetContext.deleteDatabase(dbName)

        migrationHelper.createDatabase(dbName, 1).apply {
            execSQL(
                "INSERT INTO `chat_messages` (`id`, `text`, `role`, `created_at`) " +
                    "VALUES ('v1-user-1', 'Hello from v1', 'USER', 1000)"
            )
            execSQL(
                "INSERT INTO `chat_messages` (`id`, `text`, `role`, `created_at`) " +
                    "VALUES ('v1-assistant-1', 'Persisted reply', 'ASSISTANT', 2000)"
            )
            close()
        }

        val migratedDb = migrationHelper.runMigrationsAndValidate(
            dbName,
            2,
            true,
            HeliosDatabaseMigrations.MIGRATION_1_2,
        )
        migratedDb.close()

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val roomDb = Room.databaseBuilder(context, HeliosDatabase::class.java, dbName)
            .addMigrations(
                HeliosDatabaseMigrations.MIGRATION_1_2,
                HeliosDatabaseMigrations.MIGRATION_2_3,
            )
            .allowMainThreadQueries()
            .build()

        try {
            val messages = roomDb.chatMessageDao().observeMessages().first()
            assertEquals(2, messages.size)
            assertEquals("v1-user-1", messages[0].id)
            assertEquals("Hello from v1", messages[0].text)
            assertEquals("USER", messages[0].role)
            assertEquals(1000L, messages[0].createdAt)
            assertEquals("v1-assistant-1", messages[1].id)
            assertEquals("Persisted reply", messages[1].text)

            val taskDao = roomDb.taskExecutionDao()
            taskDao.insertTask(
                TaskExecutionEntity(
                    requestId = "migrated-req-1",
                    userMessageId = "v1-user-1",
                    route = "TOOL_EXECUTION",
                    status = ExecutionTaskStatus.COMPLETED.name,
                    sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT.name,
                    toolIdsCsv = "device_info",
                    stepCount = 1,
                    completedStepCount = 1,
                    errorCode = null,
                    errorSummary = null,
                    recoveryDismissed = false,
                    createdAt = 3000L,
                    updatedAt = 3000L,
                )
            )
            taskDao.upsertStep(
                StepExecutionEntity(
                    stepId = "step-1",
                    requestId = "migrated-req-1",
                    stepIndex = 0,
                    toolId = "device_info",
                    sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT.name,
                    status = StepExecutionStatus.COMPLETED.name,
                    sanitizedSummary = "device_info completed",
                    errorCode = null,
                    updatedAt = 3000L,
                )
            )
            assertEquals(1, taskDao.getStepsForTask("migrated-req-1").size)
            taskDao.pruneEligibleTerminalTasks(0)
            assertEquals(0, taskDao.getStepsForTask("migrated-req-1").size)
            assertEquals(2, roomDb.chatMessageDao().observeMessages().first().size)
        } finally {
            roomDb.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun realRoomLedger_startupReconciliationCompositeKeysAndRetentionPruning() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, HeliosDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val chatDao = db.chatMessageDao()
            val taskDao = db.taskExecutionDao()

            chatDao.insertMessage(
                ChatMessageEntity(
                    id = "chat-keep-1",
                    text = "Important conversation",
                    role = "USER",
                    createdAt = 100L,
                )
            )

            // Verify composite key (request_id, step_id) supports identical step_id across requests.
            val writerRepo = TaskExecutionRepositoryImpl(db)
            writerRepo.beginWriteAheadExecution(
                requestId = "task-a",
                userMessageId = "chat-keep-1",
                route = "TOOL_EXECUTION",
                sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT,
                steps = listOf(
                    StepExecutionRecord(
                        stepId = "step-1",
                        requestId = "task-a",
                        stepIndex = 0,
                        toolId = "battery_status",
                        sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT,
                        status = StepExecutionStatus.EXECUTING,
                        updatedAt = 500L,
                    )
                ),
                updatedAt = 500L,
            )
            writerRepo.beginWriteAheadExecution(
                requestId = "task-b",
                userMessageId = "chat-keep-1",
                route = "TOOL_EXECUTION",
                sideEffectClass = ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT,
                steps = listOf(
                    StepExecutionRecord(
                        stepId = "step-1",
                        requestId = "task-b",
                        stepIndex = 0,
                        toolId = "launch_app",
                        sideEffectClass = ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT,
                        status = StepExecutionStatus.EXECUTING,
                        updatedAt = 600L,
                    )
                ),
                updatedAt = 600L,
            )
            assertEquals(1, writerRepo.getStepsForTask("task-a").size)
            assertEquals(1, writerRepo.getStepsForTask("task-b").size)

            // Seed 115 completed terminal rows to exercise 100-row retention bound.
            for (i in 1..115) {
                taskDao.insertTask(
                    TaskExecutionEntity(
                        requestId = "hist-$i",
                        userMessageId = "chat-keep-1",
                        route = "TOOL_EXECUTION",
                        status = ExecutionTaskStatus.COMPLETED.name,
                        sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT.name,
                        toolIdsCsv = "device_info",
                        stepCount = 1,
                        completedStepCount = 1,
                        errorCode = null,
                        errorSummary = null,
                        recoveryDismissed = false,
                        createdAt = i.toLong(),
                        updatedAt = i.toLong(),
                    )
                )
            }
            taskDao.insertTask(
                TaskExecutionEntity(
                    requestId = "task-c-confirm",
                    userMessageId = "chat-keep-1",
                    route = "TOOL_EXECUTION",
                    status = ExecutionTaskStatus.AWAITING_CONFIRMATION.name,
                    sideEffectClass = ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT.name,
                    toolIdsCsv = "clipboard_write",
                    stepCount = 1,
                    completedStepCount = 0,
                    errorCode = null,
                    errorSummary = null,
                    recoveryDismissed = false,
                    createdAt = 700L,
                    updatedAt = 700L,
                )
            )

            // Fresh repository + coordinator simulates a new app process after termination.
            val restartedRepo = TaskExecutionRepositoryImpl(db)
            val recovery = StartupRecoveryCoordinator(restartedRepo, nowProvider = { 10_000L })
            val firstReconcile = recovery.reconcileOnStartup()
            val secondReconcile = recovery.reconcileOnStartup()

            assertEquals(3, firstReconcile.size)
            assertTrue(secondReconcile.isEmpty())

            assertEquals(ExecutionTaskStatus.INTERRUPTED, restartedRepo.getTask("task-a")?.status)
            assertEquals(ExecutionTaskStatus.UNCERTAIN_OUTCOME, restartedRepo.getTask("task-b")?.status)
            assertEquals(ExecutionTaskStatus.CANCELLED, restartedRepo.getTask("task-c-confirm")?.status)

            val recoverable = restartedRepo.observeRecoveryTasks().first()
            assertEquals(setOf("task-a", "task-b"), recoverable.map { it.requestId }.toSet())

            // Undismissed INTERRUPTED + UNCERTAIN_OUTCOME must be preserved even alongside 100 retained terminal rows.
            val allAfterPrune = taskDao.getAllTasks()
            assertEquals(102, allAfterPrune.size)
            assertNotNull(restartedRepo.getTask("task-a"))
            assertNotNull(restartedRepo.getTask("task-b"))
            assertEquals(1, chatDao.observeMessages().first().size)

            restartedRepo.dismissRecoveryNotice("task-a", 11_000L)
            assertEquals(listOf("task-b"), restartedRepo.observeRecoveryTasks().first().map { it.requestId })
        } finally {
            db.close()
        }
    }

    @Test
    fun migrate2To3_preservesChatTasksAndSteps_andValidatesPendingOutboxSchema() = runBlocking {
        val dbName = "helios-migration-2-3.db"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase(dbName)

        migrationHelper.createDatabase(dbName, 2).apply {
            execSQL(
                "INSERT INTO `chat_messages` (`id`, `text`, `role`, `created_at`) " +
                    "VALUES ('u-v2', 'Open settings', 'USER', 1000)"
            )
            execSQL(
                "INSERT INTO `task_executions` (`request_id`, `user_message_id`, `route`, `status`, `side_effect_class`, `tool_ids_csv`, `step_count`, `completed_step_count`, `error_code`, `error_summary`, `recovery_dismissed`, `created_at`, `updated_at`) " +
                    "VALUES ('req-v2', 'u-v2', 'TOOL_EXECUTION', 'COMPLETED', 'READ_ONLY_IDEMPOTENT', 'device_info', 1, 1, NULL, NULL, 0, 1500, 1600)"
            )
            execSQL(
                "INSERT INTO `step_executions` (`step_id`, `request_id`, `step_index`, `tool_id`, `side_effect_class`, `status`, `sanitized_summary`, `error_code`, `updated_at`) " +
                    "VALUES ('step-1', 'req-v2', 0, 'device_info', 'READ_ONLY_IDEMPOTENT', 'COMPLETED', 'device_info completed', NULL, 1600)"
            )
            close()
        }

        val migrated = migrationHelper.runMigrationsAndValidate(
            dbName,
            3,
            true,
            HeliosDatabaseMigrations.MIGRATION_2_3,
        )
        migrated.close()

        val roomDb = Room.databaseBuilder(context, HeliosDatabase::class.java, dbName)
            .addMigrations(
                HeliosDatabaseMigrations.MIGRATION_1_2,
                HeliosDatabaseMigrations.MIGRATION_2_3,
            )
            .allowMainThreadQueries()
            .build()
        try {
            val msgs = roomDb.chatMessageDao().observeMessages().first()
            assertEquals(1, msgs.size)
            assertEquals("u-v2", msgs.single().id)
            assertEquals("COMPLETED", roomDb.taskExecutionDao().getTask("req-v2")?.status)
            assertEquals(1, roomDb.taskExecutionDao().getStepsForTask("req-v2").size)

            val outboxDao = roomDb.pendingAssistantResponseDao()
            assertEquals(0, outboxDao.countAll())
        } finally {
            roomDb.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun migrate1To3_preservesExistingMessages_andCreatesAllLedgerAndOutboxTables() = runBlocking {
        val dbName = "helios-migration-1-3.db"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase(dbName)

        migrationHelper.createDatabase(dbName, 1).apply {
            execSQL(
                "INSERT INTO `chat_messages` (`id`, `text`, `role`, `created_at`) " +
                    "VALUES ('v1-keep', 'Hello from v1', 'USER', 500)"
            )
            close()
        }

        val migrated = migrationHelper.runMigrationsAndValidate(
            dbName,
            3,
            true,
            HeliosDatabaseMigrations.MIGRATION_1_2,
            HeliosDatabaseMigrations.MIGRATION_2_3,
        )
        migrated.close()

        val roomDb = Room.databaseBuilder(context, HeliosDatabase::class.java, dbName)
            .addMigrations(
                HeliosDatabaseMigrations.MIGRATION_1_2,
                HeliosDatabaseMigrations.MIGRATION_2_3,
            )
            .allowMainThreadQueries()
            .build()
        try {
            val msgs = roomDb.chatMessageDao().observeMessages().first()
            assertEquals(1, msgs.size)
            assertEquals("v1-keep", msgs.single().id)
            assertEquals(0, roomDb.taskExecutionDao().countTasks())
            assertEquals(0, roomDb.pendingAssistantResponseDao().countAll())
        } finally {
            roomDb.close()
            context.deleteDatabase(dbName)
        }
    }
}
