/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.extensions.wikipedia

import cz.klucon.lumaframe.server.extensions.ExtensionContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder
import java.util.Optional

/** Wikipedia article text and link (the CC BY-SA licence requires attribution). */
internal data class WikiExtract(
    val text: String,
    val url: String,
)

/**
 * A person on Wikidata and Wikipedia – for people without data in the metadata language on TMDB: biography
 * (the introduction and further paragraphs of the article up to sections with lists and links) and birthplace in the given language.
 */
internal class Wikipedia(
    private val context: ExtensionContext,
    wikidataId: String,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val id = wikidataId.takeIf { it.matches(QID) }

    /** Biography from the article in [language]; null = the article does not exist. */
    fun biography(language: String): WikiExtract? {
        val title =
            id
                ?.let { api("action=wbgetentities&ids=$it&props=sitelinks&sitefilter=${language}wiki") }
                ?.get("entities")
                ?.jsonObject
                ?.get(id)
                ?.jsonObject
                ?.get("sitelinks")
                ?.jsonObject
                ?.get("${language}wiki")
                ?.jsonObject
                ?.get("title")
                ?.jsonPrimitive
                ?.contentOrNull
        return title?.let { article(it, language) }
    }

    /** Birthplace (Wikidata P19) in [language]; place names are remembered for all people. */
    fun birthplace(language: String): String? {
        val place =
            id
                ?.let { api("action=wbgetclaims&entity=$it&property=P19") }
                ?.get("claims")
                ?.jsonObject
                ?.get("P19")
                ?.jsonArray
                ?.firstOrNull()
                ?.jsonObject
                ?.get("mainsnak")
                ?.jsonObject
                ?.get("datavalue")
                ?.jsonObject
                ?.get("value")
                ?.jsonObject
                ?.get("id")
                ?.jsonPrimitive
                ?.contentOrNull
        return place?.let { q -> PLACES.getOrPut("$language:$q") { Optional.ofNullable(label(q, language)) }.orElse(null) }
    }

    private fun label(
        qid: String,
        language: String,
    ): String? =
        api("action=wbgetentities&ids=$qid&props=labels&languages=$language")
            ?.get("entities")
            ?.jsonObject
            ?.get(qid)
            ?.jsonObject
            ?.get("labels")
            ?.jsonObject
            ?.get(language)
            ?.jsonObject
            ?.get("value")
            ?.jsonPrimitive
            ?.contentOrNull

    /** A small targeted query to the Wikidata API (whole records are tens to hundreds of kB). */
    private fun api(query: String): JsonObject? {
        val r = context.http.get("https://www.wikidata.org/w/api.php?$query&format=json")
        return if (r.status == OK) obj(r.text) else null
    }

    private fun article(
        title: String,
        language: String,
    ): WikiExtract? {
        val r =
            context.http.get(
                "https://$language.wikipedia.org/w/api.php?action=query&prop=extracts&explaintext=1&redirects=1&format=json&titles=${encode(
                    title,
                )}",
            )
        val pages = if (r.status == OK) obj(r.text)["query"]?.jsonObject?.get("pages")?.jsonObject else null
        val raw =
            pages
                ?.values
                ?.firstOrNull()
                ?.jsonObject
                ?.get("extract")
                ?.jsonPrimitive
                ?.contentOrNull
        val text = raw?.let(::lead)
        return text?.takeIf { it.isNotEmpty() }?.let {
            WikiExtract(
                it,
                "https://$language.wikipedia.org/wiki/${encode(title.replace(' ', '_'))}",
            )
        }
    }

    private fun obj(text: String): JsonObject = json.parseToJsonElement(text).jsonObject

    private fun encode(text: String) = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")

    companion object {
        private const val OK = 200
        private const val MAX_CHARS = 3000
        private val QID = Regex("Q\\d+")
        private val PLACES = java.util.concurrent.ConcurrentHashMap<String, Optional<String>>()
        private val HEADING = Regex("^=+\\s*(.*?)\\s*=+$")

        /** Sections that end the biography (lists of works, links, references). */
        private val STOP =
            setOf(
                "filmografie",
                "divadelní role",
                "divadlo",
                "televize",
                "rozhlas",
                "dílo",
                "díla",
                "diskografie",
                "odkazy",
                "reference",
                "poznámky",
                "literatura",
                "externí odkazy",
                "související články",
                "filmography",
                "works",
                "references",
                "notes",
                "external links",
                "further reading",
                "see also",
                "bibliography",
                "discography",
                "einzelnachweise",
                "weblinks",
                "werke",
            )

        /** The article's introduction and further paragraphs (no headings) up to the first [STOP] section or [MAX_CHARS] characters. */
        fun lead(text: String): String {
            val lines = text.lines().map(String::trim)
            val end =
                lines
                    .indexOfFirst {
                        HEADING
                            .find(it)
                            ?.groupValues
                            ?.get(1)
                            ?.lowercase() in STOP
                    }.takeIf { it >= 0 } ?: lines.size
            val out = StringBuilder()
            lines.take(end).filter { it.isNotEmpty() && !HEADING.matches(it) }.takeWhile { out.length < MAX_CHARS }.forEach {
                if (out.isNotEmpty()) out.append("\n\n")
                out.append(it)
            }
            return out.toString()
        }
    }
}
