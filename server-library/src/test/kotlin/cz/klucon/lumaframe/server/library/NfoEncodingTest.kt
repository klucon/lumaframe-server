/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.library

import java.nio.charset.Charset
import kotlin.test.Test
import kotlin.test.assertEquals

class NfoEncodingTest {
    @Test
    fun encodingFromXmlHeader() {
        // an NFO in an encoding other than UTF-8 is not discarded – the declaration in the header applies
        val text = "<?xml version=\"1.0\" encoding=\"ISO-8859-2\"?><movie><title>Žluťoučký kůň</title></movie>"
        val decoded = NfoText.decode(text.toByteArray(Charset.forName("ISO-8859-2")))
        assertEquals("Žluťoučký kůň", Nfo.parse(decoded)?.title)
    }

    @Test
    fun utf8StaysDefault() {
        val text = "<movie><title>Žluťoučký kůň</title></movie>"
        assertEquals("Žluťoučký kůň", Nfo.parse(NfoText.decode(text.toByteArray(Charsets.UTF_8)))?.title)
    }
}
