/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.app

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.LoggingEvent
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LoggingTest {
    @Test
    fun logMessageDoesNotContainPassword() {
        val context = LoggerContext()
        val event =
            LoggingEvent(
                "test",
                context.getLogger("test"),
                Level.INFO,
                "connection {} token={}",
                null,
                arrayOf("postgresql://lumaframe:heslo123@db:5432/x", "abc"),
            )
        val out = RedactingMessageConverter().convert(event)
        assertFalse("heslo123" in out, out)
        assertFalse("token=abc" in out, out)
        assertTrue("postgresql://lumaframe:***@db" in out, out)
    }
}
