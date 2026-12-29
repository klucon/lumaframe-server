// SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka
import { plural } from './i18n.js'

/** The notification heading and text in the UI language; an unknown kind (a newer server) = no heading, it is skipped. */
export function describe(tx, n) {
  const t = tx.notifications
  const title = (text) => text.replace('{subject}', () => n.subject)
  switch (n.kind) {
    case 'new-episode':
      return { title: n.subject, text: n.amount > 1 ? plural(t.episodes, n.amount) : t.episode + (n.detail ? ': ' + n.detail : '') }
    case 'downloaded':
      return { title: title(t.downloaded), text: plural(t.files, n.amount) }
    case 'download-failed':
      return { title: title(t.downloadFailed), text: n.detail }
    case 'disk-low':
      return { title: t.diskLow, text: t.diskFree.replace('{free}', () => n.detail ?? '').replace('{disk}', () => n.subject) }
    case 'folder-missing':
      return { title: title(t.folderMissing), text: n.detail }
    case 'task-failed':
      return { title: t.taskFailed.replace('{subject}', () => tx.admin.tasks.names[n.subject]?.[0] ?? n.subject), text: n.detail }
    case 'live-outage':
      return { title: title(t.liveOutage), text: t.liveOutageText }
    case 'recorded':
      return { title: n.subject, text: tx.recordings.recordedText.replace('{channel}', () => n.detail ?? '') }
    case 'recording-failed':
      return { title: tx.recordings.problem.replace('{subject}', () => n.subject), text: tx.recordings.errors[n.detail] ?? tx.recordings.errors.failed }
    case 'request-new':
      return { title: title(t.requestNew), text: n.detail }
    case 'request-answered':
      return { title: title(t.requestAnswered), text: tx.requests.statuses[n.detail] ?? n.detail }
    default:
      return { title: null, text: null }
  }
}
