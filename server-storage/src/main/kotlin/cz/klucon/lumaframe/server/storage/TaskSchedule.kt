/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.storage

import java.time.Duration
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/**
 * A scheduled task's schedule: `every:<minutes>` (interval), `daily:HH:MM` (daily at a time) or `cron:<5 fields>`
 * (minute hour day-of-month month day-of-week; `*`, numbers, ranges `a-b`, lists `a,b`
 * and steps – an asterisk, a slash and a number, for example every 15 minutes).
 */
sealed class TaskSchedule {
    abstract val text: String

    /** The first run time after [after]. */
    abstract fun next(after: ZonedDateTime): ZonedDateTime

    data class Every(
        val minutes: Long,
    ) : TaskSchedule() {
        override val text get() = "every:$minutes"

        override fun next(after: ZonedDateTime): ZonedDateTime = after.plusMinutes(minutes)
    }

    data class Daily(
        val time: LocalTime,
    ) : TaskSchedule() {
        override val text get() = "daily:%02d:%02d".format(time.hour, time.minute)

        override fun next(after: ZonedDateTime): ZonedDateTime {
            val today = after.with(time).truncatedTo(ChronoUnit.MINUTES)
            return if (today.isAfter(after)) today else today.plusDays(1)
        }
    }

    class Cron(
        val expression: String,
    ) : TaskSchedule() {
        private val fields = expression.trim().split(Regex("\\s+"))
        private val minutes = field(fields[0], 0, LAST_MINUTE)
        private val hours = field(fields[1], 0, LAST_HOUR)
        private val days = field(fields[2], 1, LAST_DAY)
        private val months = field(fields[MONTH_FIELD], 1, LAST_MONTH)
        private val weekdays = field(fields[WEEKDAY_FIELD], 0, LAST_WEEKDAY).map { it % DAYS_IN_WEEK }.toSet()

        override val text get() = "cron:" + fields.joinToString(" ")

        override fun next(after: ZonedDateTime): ZonedDateTime {
            var t = after.truncatedTo(ChronoUnit.MINUTES).plusMinutes(1)
            val limit = after.plusYears(1)
            while (t.isBefore(limit)) {
                when {
                    t.monthValue !in months -> t = t.withDayOfMonth(1).truncatedTo(ChronoUnit.DAYS).plusMonths(1)
                    t.dayOfMonth !in days || t.dayOfWeek.value % DAYS_IN_WEEK !in weekdays -> t = t.truncatedTo(ChronoUnit.DAYS).plusDays(1)
                    t.hour !in hours -> t = t.truncatedTo(ChronoUnit.HOURS).plusHours(1)
                    t.minute !in minutes -> t = t.plusMinutes(1)
                    else -> return t
                }
            }
            return limit
        }

        override fun equals(other: Any?) = other is Cron && other.text == text

        override fun hashCode() = text.hashCode()

        override fun toString() = text
    }

    companion object {
        private const val LAST_MINUTE = 59
        private const val LAST_HOUR = 23
        private const val LAST_DAY = 31
        private const val LAST_MONTH = 12
        private const val LAST_WEEKDAY = 7
        private const val DAYS_IN_WEEK = 7
        private const val MONTH_FIELD = 3
        private const val WEEKDAY_FIELD = 4
        private const val CRON_FIELDS = 5
        private val MAX_INTERVAL = Duration.ofDays(31).toMinutes()

        /** A schedule from text; null = invalid (interval 1 min to 31 days, time HH:MM, cron with 5 fields). */
        fun parse(text: String): TaskSchedule? =
            runCatching {
                val (kind, value) = text.trim().split(":", limit = 2)
                when (kind) {
                    "every" -> value.toLong().takeIf { it in 1..MAX_INTERVAL }?.let(::Every)
                    "daily" -> Daily(LocalTime.parse(value.padStart(5, '0')))
                    "cron" -> value.trim().takeIf { it.split(Regex("\\s+")).size == CRON_FIELDS }?.let(::Cron)
                    else -> null
                }
            }.getOrNull()

        private fun field(
            text: String,
            min: Int,
            max: Int,
        ): Set<Int> =
            text
                .split(",")
                .flatMap { part ->
                    val (range, step) = part.split("/", limit = 2).let { it[0] to (it.getOrNull(1)?.toInt() ?: 1) }
                    require(step >= 1)
                    val (from, to) =
                        when {
                            range == "*" -> min to max
                            "-" in range -> range.split("-").let { it[0].toInt() to it[1].toInt() }
                            else -> range.toInt().let { it to if (step > 1) max else it }
                        }
                    require(from in min..max && to in from..max)
                    (from..to step step).toList()
                }.toSet()
    }
}
