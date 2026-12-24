// SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka
// Audio and subtitles from a stream played through shaka (add-on VOD, live TV over DASH).

import { t } from './i18n.js'

/** The language name in the UI language; an unknown code = the code itself. Browsers cannot translate `mul` (multiple languages). */
export function langName(code, locale) {
  if (code === 'mul') return t(locale).player.multipleLanguages
  try {
    return code && code !== 'und' ? new Intl.DisplayNames([locale ?? 'cs'], { type: 'language' }).of(code) : ''
  } catch {
    return code ?? ''
  }
}

/** A track for which the source does not state the language. */
export const unknownTrack = (tx, index, count) =>
  count > 1 ? `${tx.player.trackNumber.replace('{n}', index + 1)} · ${tx.player.unknownLanguage.toLocaleLowerCase(tx.code)}` : tx.player.unknownLanguage

/**
 * Audio tracks (shaka 5: `getAudioTracks`). Audio description is recognised by the `description` role / the
 * `visually_impaired` purpose from the manifest (DASH Accessibility / HLS CHARACTERISTICS) and is named just "audio description" – providers
 * often do not fill in its language code in a standard way.
 */
export function audioOptions(player, tx) {
  const seen = new Map()
  for (const t of player.getAudioTracks()) {
    const role = t.roles?.includes('description') || t.accessibilityPurpose === 'visually impaired' ? 'description' : ''
    const key = `${t.language}|${role}|${t.label ?? ''}`
    if (!seen.has(key)) seen.set(key, { language: t.language, role, label: t.label, active: t.active, track: t })
    else if (t.active) Object.assign(seen.get(key), { active: true, track: t })
  }
  return [...seen.values()].map((a, index) => ({
    ...a,
    index,
    label: a.role ? a.label || tx.player.audioDescriptionTrack : a.label || langName(a.language, tx.code) || unknownTrack(tx, index, seen.size),
  }))
}

/** Subtitles (language, forced); `active` = currently shown (shaka 5 has no separate visibility). */
export function textOptions(player, tx) {
  return player.getTextTracks().map((t, index) => ({
    index,
    language: t.language,
    label: [t.label || langName(t.language, tx.code) || `#${index + 1}`, t.forced ? tx.player.forced : ''].filter(Boolean).join(' · '),
    active: t.active,
  }))
}

/**
 * Shaka 5 does not report whether subtitles are shown (`active` = only downloaded; after start a track is often downloaded but hidden),
 * so we remember the visibility by our own choice.
 */
const shown = new WeakMap()

/** The index of the shown subtitles, -1 = off. */
export const activeText = (player, options) => (shown.get(player) ? options.findIndex((t) => t.active) : -1)

export function selectAudio(player, option) {
  if (option?.track) player.selectAudioTrack(option.track)
}

/** Subtitles by order; -1 = off. */
export function selectText(player, index) {
  const track = player.getTextTracks()[index] ?? null
  // shaka 5 ignores selecting a track that is already downloaded ("already selected") and leaves it hidden – so turn it off first.
  player.selectTextTrack(null)
  if (track) player.selectTextTrack(track)
  shown.set(player, !!track)
}
