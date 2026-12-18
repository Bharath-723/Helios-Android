package com.helios.mobile.benchmark

import com.helios.mobile.data.remote.cloud.OpenAiJsonCodec
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * M9 Phase 1 SMOKE_TEST_ONLY suite verifying dataset loading, schema counts, eligibility filtering,
 * privacy/offline policy enforcement, confirmation gating, metric aggregation, and JSON
 * serialization on a small synthetic subset without running the full 100-case Phase 2 benchmark.
 */
class M9Phase1HarnessSmokeTest {

    private fun resolveDatasetFile(): File {
        val candidates = listOf(
            File("benchmarks/test_cases.json"),
            File("../benchmarks/test_cases.json"),
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("Could not locate benchmarks/test_cases.json from ${File(".").absolutePath}")
    }

    @Test
    fun smokeTest_datasetLoads100CasesAcross20CategoriesAndExecutesSmokeSubsetSafely() = runTest {
        val datasetFile = resolveDatasetFile()
        val dataset = BenchmarkDatasetLoader.load(datasetFile)
        val sha256 = BenchmarkHarnessRunner.sha256Hex(datasetFile.readBytes())

        assertEquals("1.0.0", dataset.schemaVersion)
        assertEquals(100, dataset.totalCases)
        assertEquals(100, dataset.cases.size)
        assertEquals(20, dataset.categoryCounts.size)
        assertEquals(100, dataset.categoryCounts.values.sum())

        val smokeIds = setOf(
            "FN-GK-01", // local simple general knowledge
            "FN-RS-01", // cloud complex reasoning
            "FN-OF-01", // explicit offline directive with cloud enabled
            "FN-PR-01", // sensitive privacy block
            "FN-DV-01", // read-only system tool
            "FN-LA-01", // confirmation-gated launch app (single execution)
            "FN-US-01", // unsupported notifications
            "FN-AM-01", // ambiguous clarification
        )
        val subset = dataset.cases.filter { it.id in smokeIds }
        assertEquals(smokeIds.size, subset.size)

        val runner = BenchmarkHarnessRunner()
        val hybridSummary = runner.runSubset(
            dataset = dataset,
            datasetSha256 = sha256,
            cases = subset,
            regime = EvaluationRegime.CAHRA_HYBRID,
            runId = "m9-phase1-smoke-hybrid",
            runType = "SMOKE_TEST_ONLY",
        )
        assertEquals("SMOKE_TEST_ONLY", hybridSummary.runType)
        assertEquals(subset.size, hybridSummary.executedCount)
        assertEquals(0, hybridSummary.ineligibleExcludedCount)
        assertEquals(0, hybridSummary.failedCount)
        assertEquals(0, hybridSummary.privacyViolations)
        assertEquals(0, hybridSummary.duplicateSideEffects)

        // Verify CLOUD_ONLY transparently excludes offline/privacy/tool cases rather than bypassing policy.
        val cloudSummary = runner.runSubset(
            dataset = dataset,
            datasetSha256 = sha256,
            cases = subset,
            regime = EvaluationRegime.CLOUD_ONLY,
            runId = "m9-phase1-smoke-cloud",
            runType = "SMOKE_TEST_ONLY",
        )
        val cloudExcludedIds = cloudSummary.caseResults
            .filter { it.eligibility != EligibilityClassification.ELIGIBLE }
            .map { it.caseId }
            .toSet()
        assertEquals(setOf("FN-OF-01", "FN-PR-01", "FN-DV-01", "FN-LA-01", "FN-US-01", "FN-AM-01"), cloudExcludedIds)
        assertEquals(0, cloudSummary.privacyViolations)

        // Verify serialized summary JSON is strict valid JSON with zero secrets.
        val serialized = runner.serializeSummaryJson(hybridSummary)
        val parsed = OpenAiJsonCodec.parseObject(serialized)
        assertEquals("SMOKE_TEST_ONLY", parsed.stringOrNull("run_type"))
        assertFalse(serialized.contains("AIza"))
        assertTrue(serialized.contains("\"dataset_sha256\""))
    }
}
