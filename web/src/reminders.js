// SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka
// Programme reminders: the reminder key and a change notification (guide → notification in Home).
export const reminderKey = (channelId, start) => channelId + '|' + new Date(start).toISOString()
export const remindersChanged = () => window.dispatchEvent(new Event('lf-reminders'))
