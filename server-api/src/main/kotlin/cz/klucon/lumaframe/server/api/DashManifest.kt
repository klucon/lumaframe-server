/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.io.StringWriter
import java.net.URI
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/**
 * Rewriting a DASH manifest for passing through the server: the client never gets the provider's addresses (with tokens).
 * Each `BaseURL` level (MPD, Period, AdaptationSet, Representation) is resolved to an absolute provider address,
 * registered ([register] returns its ID) and replaced in the manifest by the server path `prefix + ID + "/"`.
 * Segment templates stay relative, so the player composes them with the server path. `Location` (manifest refresh
 * from another address) is removed – the manifest is refreshed through the server.
 */
object DashManifest {
    private val LEVELS = listOf("Period", "AdaptationSet", "Representation")
    private val URL_ATTRIBUTES = listOf("media", "initialization", "sourceURL", "index")

    fun rewrite(
        xml: String,
        manifestUrl: URI,
        prefix: String,
        register: (String) -> String,
    ): String {
        val document = parser().parse(InputSource(StringReader(xml)))
        val mpd = document.documentElement
        require(mpd.localName == "MPD") { "Not a DASH manifest" }
        children(mpd, "Location").forEach { mpd.removeChild(it) }
        children(mpd, "PatchLocation").forEach { mpd.removeChild(it) }
        val root = base(mpd, manifestUrl.resolve("."), prefix, register, insert = true)
        rewriteLevel(mpd, root, 0, prefix, register)
        val out = StringWriter()
        TransformerFactory
            .newInstance()
            .apply {
                setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
                setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "")
            }.newTransformer()
            .apply { setOutputProperty(OutputKeys.ENCODING, "UTF-8") }
            .transform(DOMSource(document), StreamResult(out))
        return out.toString()
    }

    private fun rewriteLevel(
        parent: Element,
        parentBase: URI,
        depth: Int,
        prefix: String,
        register: (String) -> String,
    ) {
        absoluteTemplates(parent, prefix, register)
        val name = LEVELS.getOrNull(depth) ?: return
        children(parent, name).forEach { child ->
            val base = base(child, parentBase, prefix, register, insert = false)
            rewriteLevel(child, base, depth + 1, prefix, register)
        }
    }

    /** The effective level address; its own `BaseURL` (only the first, backup CDNs are dropped) is replaced by a server path. */
    private fun base(
        element: Element,
        parentBase: URI,
        prefix: String,
        register: (String) -> String,
        insert: Boolean,
    ): URI {
        val bases = children(element, "BaseURL")
        bases.drop(1).forEach { element.removeChild(it) }
        val own = bases.firstOrNull()
        val absolute = own?.textContent?.trim()?.let { parentBase.resolve(it) } ?: parentBase
        if (own != null || insert) {
            val target =
                own ?: element.ownerDocument.createElementNS(element.namespaceURI, "BaseURL").also {
                    element.insertBefore(it, element.firstChild)
                }
            target.textContent = prefix + register(absolute.toString()) + "/"
        }
        return absolute
    }

    /** Templates with an absolute provider address: the directory goes to the registry, the file (with placeholders) stays. */
    private fun absoluteTemplates(
        element: Element,
        prefix: String,
        register: (String) -> String,
    ) {
        val nodes =
            listOf(element) + children(element, "SegmentTemplate") +
                children(element, "SegmentList").flatMap {
                    listOf(it) + children(it, "SegmentURL") + children(it, "Initialization")
                } + children(element, "SegmentBase").flatMap { children(it, "Initialization") }
        nodes.forEach { node ->
            URL_ATTRIBUTES.forEach { attribute ->
                val value = node.getAttribute(attribute)
                val slash = value.substringBefore('$').lastIndexOf('/')
                if ((value.startsWith("https://") || value.startsWith("http://")) && slash > 0) {
                    node.setAttribute(attribute, prefix + register(value.substring(0, slash + 1)) + "/" + value.substring(slash + 1))
                }
            }
        }
    }

    private fun children(
        element: Element,
        name: String,
    ): List<Element> =
        (0 until element.childNodes.length)
            .map { element.childNodes.item(it) }
            .filterIsInstance<Element>()
            .filter { (it.localName ?: it.nodeName) == name }

    private fun parser() =
        DocumentBuilderFactory
            .newInstance()
            .apply {
                isNamespaceAware = true
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                isExpandEntityReferences = false
            }.newDocumentBuilder()
}
