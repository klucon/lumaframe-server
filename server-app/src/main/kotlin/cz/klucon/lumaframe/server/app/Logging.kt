/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.app

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.pattern.MessageConverter
import ch.qos.logback.classic.pattern.ThrowableProxyConverter
import ch.qos.logback.classic.spi.ILoggingEvent
import cz.klucon.lumaframe.server.platform.Redaction
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/** Log message with masked secrets (`%redactedMsg` in logback.xml). */
class RedactingMessageConverter : MessageConverter() {
    override fun convert(event: ILoggingEvent): String = Redaction.redact(super.convert(event))
}

/** Exception trace with masked secrets (`%redactedEx` in logback.xml). */
class RedactingThrowableConverter : ThrowableProxyConverter() {
    override fun convert(event: ILoggingEvent): String = Redaction.redact(super.convert(event))
}

object Logging {
    /** Sets the log level at run time (from the configuration at startup, later from the administration). */
    fun setLevel(level: String) {
        val context = LoggerFactory.getILoggerFactory() as? LoggerContext ?: return
        context.getLogger(Logger.ROOT_LOGGER_NAME).level = Level.toLevel(level, Level.INFO)
    }
}
