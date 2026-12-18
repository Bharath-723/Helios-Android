package com.helios.mobile.domain.agent.routing

/**
 * Result of separating a leading unquoted explicit offline execution directive from the
 * underlying prompt payload.
 */
data class ParsedExecutionDirective(
    val explicitOfflineOnly: Boolean,
    val effectivePrompt: String,
    val matchedDirectivePrefix: String? = null,
)

/**
 * Deterministic recognizer for explicit local-only / offline execution instructions.
 *
 * Separation rule:
 * - Only recognizes unquoted directives positioned at the start of the request and delimited by
 *   `:` / `-` / `—` (or an explicit `use [the] local/on-device model to <task>` prefix).
 * - Strips only the directive prefix for planning/routing/model inference (`effectivePrompt`)
 *   while leaving the original user text untouched in Room conversation history.
 * - Never matches explanatory prose ("Explain offline learning"), cloud topic questions
 *   ("What is cloud computing?"), or quoted examples (`"Answer offline: ..."`).
 */
object OfflineDirectiveParser {

    private val LEADING_QUOTES = setOf('"', '\'', '`', '\u201C', '\u2018')

    private val COLON_OR_DASH_DIRECTIVE_REGEX = Regex(
        pattern = "^(" +
            "answer\\s+offline|" +
            "reply\\s+offline|" +
            "respond\\s+offline|" +
            "offline\\s+only|" +
            "local\\s+only|" +
            "run\\s+locally|" +
            "execute\\s+locally|" +
            "answer\\s+locally|" +
            "use\\s+(?:the\\s+)?local\\s+model|" +
            "use\\s+(?:the\\s+)?on[- ]device\\s+model|" +
            "on[- ]device\\s+only|" +
            "answer\\s+without\\s+(?:using\\s+)?cloud(?:\\s+ai)?|" +
            "without\\s+(?:using\\s+)?cloud(?:\\s+ai)?|" +
            "do\\s+not\\s+use\\s+cloud(?:\\s+ai)?|" +
            "no\\s+cloud" +
            ")\\s*(?::|\\s[-\\u2014]\\s*)\\s*(.*)$",
        options = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    private val INFINITIVE_DIRECTIVE_REGEX = Regex(
        pattern = "^(use\\s+(?:the\\s+)?(?:local|on[- ]device)\\s+model)\\s+to\\s+(.+)$",
        options = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    fun parse(rawText: String): ParsedExecutionDirective {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty() || trimmed.first() in LEADING_QUOTES) {
            return ParsedExecutionDirective(
                explicitOfflineOnly = false,
                effectivePrompt = trimmed,
            )
        }

        COLON_OR_DASH_DIRECTIVE_REGEX.matchEntire(trimmed)?.let { match ->
            return ParsedExecutionDirective(
                explicitOfflineOnly = true,
                effectivePrompt = match.groupValues[2].trim(),
                matchedDirectivePrefix = match.groupValues[1].trim(),
            )
        }

        INFINITIVE_DIRECTIVE_REGEX.matchEntire(trimmed)?.let { match ->
            val payload = match.groupValues[2].trim()
            return ParsedExecutionDirective(
                explicitOfflineOnly = true,
                effectivePrompt = payload,
                matchedDirectivePrefix = match.groupValues[1].trim(),
            )
        }

        return ParsedExecutionDirective(
            explicitOfflineOnly = false,
            effectivePrompt = trimmed,
        )
    }
}
