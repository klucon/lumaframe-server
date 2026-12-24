/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * The text of an event, an add-on log entry or a task result. Clients show it in the user's language: [code] selects
 * their template and [params] fill its `{placeholders}`. [message] is the English text for clients without the template
 * and for free text (for example an error reported by an add-on), which has no code.
 */
data class EventText(
    val code: String?,
    val params: Map<String, String>,
    val message: String,
) {
    /** The same text with an error appended (`…: {error}`), for a failed operation. */
    fun failed(error: String): EventText = EventText(code, params + ("error" to error), "$message: $error")

    companion object {
        /** Free text without a template. */
        fun plain(message: String) = EventText(null, emptyMap(), message)

        /** A text with the code [code]; [template] is the English template, `{name}` is replaced by the parameter. */
        fun of(
            code: String,
            template: String,
            vararg params: Pair<String, Any?>,
        ): EventText {
            val values = params.associate { (key, value) -> key to value.toString() }
            return EventText(code, values, PLACEHOLDER.replace(template) { values[it.groupValues[1]] ?: it.value })
        }

        private val PLACEHOLDER = Regex("""\{(\w+)\}""")
        private val PARAMS = MapSerializer(String.serializer(), String.serializer())

        internal fun encode(params: Map<String, String>): String = Json.encodeToString(PARAMS, params)

        internal fun decode(json: String?): Map<String, String> =
            json?.let { runCatching { Json.decodeFromString(PARAMS, it) }.getOrNull() }.orEmpty()
    }
}
