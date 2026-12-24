// SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka
// Live TV recording: the programme state in the guide and splitting recordings into lists.
import { reminderKey } from './reminders.js'

export const recordingsChanged = () => window.dispatchEvent(new Event('lf-recordings'))
const OPEN = ['scheduled', 'recording']

/** An overview for the guide: on which channels recording is possible, what is recording and what is recorded as a series. */
export function recordingIndex(data) {
  const channels = new Set(data?.allowed ? data.channels : [])
  const open = new Set((data?.recordings ?? []).filter((r) => OPEN.includes(r.status) && r.channelId != null).map((r) => reminderKey(r.channelId, r.start)))
  const rules = new Set((data?.rules ?? []).map((r) => r.channelId + '|' + r.title))
  return {
    can: (channelId) => channels.has(channelId),
    recorded: (channelId, p) => open.has(reminderKey(channelId, p.start)),
    repeated: (channelId, p) => rules.has(channelId + '|' + p.title),
  }
}

/** Lists on the Recordings tab: recording now, scheduled (nearest first) and finished (newest first). */
export function groupRecordings(list) {
  const at = (r) => Date.parse(r.start)
  return {
    running: list.filter((r) => r.status === 'recording').sort((a, b) => at(a) - at(b)),
    planned: list.filter((r) => r.status === 'scheduled').sort((a, b) => at(a) - at(b)),
    finished: list.filter((r) => !OPEN.includes(r.status)).sort((a, b) => at(b) - at(a)),
  }
}

export const fileSize = (bytes, locale) => (bytes < 1e9 ? Math.max(1, Math.round(bytes / 1e6)) + ' MB' : (bytes / 1e9).toLocaleString(locale, { maximumFractionDigits: 1 }) + ' GB')
