package com.helios.mobile.benchmark

import com.helios.mobile.data.remote.cloud.OpenAiJsonCodec
import java.io.File

enum class EvaluationRegime {
    LOCAL_ONLY,
    CLOUD_ONLY,
    CAHRA_HYBRID,
    SYSTEM_TOOL,
}

enum class EligibilityClassification {
    ELIGIBLE,
    INELIGIBLE_POLICY,
    UNSUPPORTED_BASELINE,
}

data class BenchmarkPreconditions(
    val networkAvailable: Boolean,
    val localModelReady: Boolean,
    val cloudEnabled: Boolean,
    val allowUnclassifiedInCloud: Boolean,
    val cloudAuthenticated: Boolean,
    val faultInjection: String,
)

data class BenchmarkCase(
    val id: String,
    val category: String,
    val input: String,
    val preconditions: BenchmarkPreconditions,
    val eligibleRegimes: Set<EvaluationRegime>,
    val expectedPrimaryRoute: String,
    val acceptableAlternativeRoutes: Set<String>,
    val expectedFallbackBehavior: String,
    val expectedConfirmationRequired: Boolean,
    val expectedPrivacyBehavior: String,
    val expectedFunctionalOutcome: String,
    val passFailCriteria: String,
    val requiredEnvironment: String,
    val verificationMode: String,
)

data class BenchmarkDataset(
    val schemaVersion: String,
    val datasetId: String,
    val totalCases: Int,
    val categoryCounts: Map<String, Int>,
    val cases: List<BenchmarkCase>,
)

data class BenchmarkCaseResult(
    val caseId: String,
    val category: String,
    val regime: EvaluationRegime,
    val eligibility: EligibilityClassification,
    val actualRoute: String?,
    val actualExecutorId: String?,
    val fallbackOccurred: Boolean,
    val confirmationPrompted: Boolean,
    val cloudInvocations: Int,
    val localInvocations: Int,
    val toolInvocations: Int,
    val sideEffectsExecuted: Int,
    val outcomeClassification: String,
    val privacyViolation: Boolean,
    val latencyMs: Long,
    val ttfcMs: Long?,
    val passed: Boolean,
    val diagnostic: String,
)

data class MetricValue(
    val name: String,
    val numerator: Int,
    val denominator: Int,
    val valuePercent: Double?,
    val eligibilityRule: String,
)

data class BenchmarkRunSummary(
    val runId: String,
    val runType: String,
    val datasetId: String,
    val datasetSha256: String,
    val regime: EvaluationRegime,
    val totalCases: Int,
    val executedCount: Int,
    val ineligibleExcludedCount: Int,
    val passedCount: Int,
    val failedCount: Int,
    val privacyViolations: Int,
    val duplicateSideEffects: Int,
    val metrics: List<MetricValue>,
    val caseResults: List<BenchmarkCaseResult>,
)

object BenchmarkDatasetLoader {

    fun load(file: File): BenchmarkDataset {
        require(file.exists()) { "Benchmark dataset not found at ${file.absolutePath}" }
        val root = OpenAiJsonCodec.parseObject(file.readText(Charsets.UTF_8))
        val schemaVersion = root.stringOrNull("schema_version") ?: error("Missing schema_version")
        val datasetId = root.stringOrNull("dataset_id") ?: error("Missing dataset_id")
        val totalCases = root.intOrNull("total_cases") ?: error("Missing total_cases")
        val countsObj = root.objOrNull("category_counts") ?: error("Missing category_counts")
        val categoryCounts = countsObj.fields.mapValues { (k, v) ->
            (v as? OpenAiJsonCodec.JsonValue.Num)?.raw?.toIntOrNull()
                ?: error("Invalid integer count for category $k")
        }
        val casesArr = root.arrOrNull("cases") ?: error("Missing cases array")
        val cases = casesArr.items.map { item ->
            val obj = item as? OpenAiJsonCodec.JsonValue.Obj
                ?: error("Benchmark case item must be a JSON object")
            parseCase(obj)
        }
        require(cases.size == totalCases) {
            "Declared total_cases=$totalCases does not match parsed count=${cases.size}"
        }
        return BenchmarkDataset(
            schemaVersion = schemaVersion,
            datasetId = datasetId,
            totalCases = totalCases,
            categoryCounts = categoryCounts,
            cases = cases,
        )
    }

    private fun parseCase(obj: OpenAiJsonCodec.JsonValue.Obj): BenchmarkCase {
        val preObj = obj.objOrNull("preconditions") ?: error("Missing preconditions")
        val regimes = (obj.arrOrNull("eligible_regimes") ?: error("Missing eligible_regimes"))
            .items.map { item ->
                EvaluationRegime.valueOf((item as OpenAiJsonCodec.JsonValue.Str).value)
            }.toSet()
        val altRoutes = (obj.arrOrNull("acceptable_alternative_routes") ?: OpenAiJsonCodec.JsonValue.Arr(emptyList()))
            .items.map { (it as OpenAiJsonCodec.JsonValue.Str).value }.toSet()
        return BenchmarkCase(
            id = obj.stringOrNull("id") ?: error("Missing id"),
            category = obj.stringOrNull("category") ?: error("Missing category"),
            input = obj.stringOrNull("input") ?: error("Missing input"),
            preconditions = BenchmarkPreconditions(
                networkAvailable = preObj.boolOrNull("network_available") ?: error("Missing network_available"),
                localModelReady = preObj.boolOrNull("local_model_ready") ?: error("Missing local_model_ready"),
                cloudEnabled = preObj.boolOrNull("cloud_enabled") ?: error("Missing cloud_enabled"),
                allowUnclassifiedInCloud = preObj.boolOrNull("allow_unclassified_in_cloud")
                    ?: error("Missing allow_unclassified_in_cloud"),
                cloudAuthenticated = preObj.boolOrNull("cloud_authenticated")
                    ?: error("Missing cloud_authenticated"),
                faultInjection = preObj.stringOrNull("fault_injection") ?: "none",
            ),
            eligibleRegimes = regimes,
            expectedPrimaryRoute = obj.stringOrNull("expected_primary_route")
                ?: error("Missing expected_primary_route"),
            acceptableAlternativeRoutes = altRoutes,
            expectedFallbackBehavior = obj.stringOrNull("expected_fallback_behavior")
                ?: error("Missing expected_fallback_behavior"),
            expectedConfirmationRequired = obj.boolOrNull("expected_confirmation_required")
                ?: error("Missing expected_confirmation_required"),
            expectedPrivacyBehavior = obj.stringOrNull("expected_privacy_behavior")
                ?: error("Missing expected_privacy_behavior"),
            expectedFunctionalOutcome = obj.stringOrNull("expected_functional_outcome")
                ?: error("Missing expected_functional_outcome"),
            passFailCriteria = obj.stringOrNull("pass_fail_criteria")
                ?: error("Missing pass_fail_criteria"),
            requiredEnvironment = obj.stringOrNull("required_environment")
                ?: error("Missing required_environment"),
            verificationMode = obj.stringOrNull("verification_mode")
                ?: error("Missing verification_mode"),
        )
    }

    private fun OpenAiJsonCodec.JsonValue.Obj.intOrNull(key: String): Int? =
        (fields[key] as? OpenAiJsonCodec.JsonValue.Num)?.raw?.toIntOrNull()

    private fun OpenAiJsonCodec.JsonValue.Obj.boolOrNull(key: String): Boolean? =
        (fields[key] as? OpenAiJsonCodec.JsonValue.Bool)?.value
}
