/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.platform

/** Masking secrets in texts meant for logs (passwords in URLs, tokens, API keys, the Authorization header). */
object Redaction {
    private const val MASK = "***"

    private val rules: List<Pair<Regex, (MatchResult) -> String>> =
        listOf(
            // user:password@ in addresses (postgresql://, https://)
            Regex("""(\b[a-z][a-z0-9+.-]*://[^\s:/@]+:)[^\s@/]+@""", RegexOption.IGNORE_CASE) to { m -> "${m.groupValues[1]}$MASK@" },
            // Authorization: Bearer xyz / Basic xyz
            Regex("""(authorization\s*[:=]\s*)(bearer|basic|token)?\s*\S+""", RegexOption.IGNORE_CASE) to
                { m -> "${m.groupValues[1]}${m.groupValues[2].let { if (it.isEmpty()) "" else "$it " }}$MASK" },
            // key=value or "key": "value" for sensitive names
            Regex(
                """((?:password|passwd|pwd|secret|token|api[_-]?key|access[_-]?key|x-api-key|x-emby-token)"?\s*[:=]\s*"?)[^\s"&,;]+""",
                RegexOption.IGNORE_CASE,
            ) to { m -> "${m.groupValues[1]}$MASK" },
        )

    fun redact(text: String): String = rules.fold(text) { acc, (regex, replace) -> regex.replace(acc, replace) }
}
