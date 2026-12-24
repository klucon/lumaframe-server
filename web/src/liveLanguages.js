// SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka
// The audio language of channel sources: the choice in the admin, the Audio menu in the player and the remembered choice.
import { langName } from './shakaTracks.js'

const KEY = 'lumaframe.live.languages'
const CODES = ['bg', 'cs', 'da', 'de', 'el', 'en', 'es', 'et', 'fi', 'fr', 'hr', 'hu', 'it', 'lt', 'lv', 'nl', 'no', 'pl', 'pt', 'ro', 'ru', 'sk', 'sl', 'sr', 'sv', 'tr', 'uk']

const byName = (codes, locale) =>
  codes.map((code) => ({ code, name: langName(code, locale) || code })).sort((a, b) => a.name.localeCompare(b.name, locale ?? 'cs'))

/** Languages for the choice in the admin; [current] stays in the menu even if it is not in the list. */
export const languageChoices = (locale, current) => byName([...new Set([...CODES, current].filter(Boolean))], locale)

function stored() {
  try {
    return JSON.parse(localStorage.getItem(KEY) ?? '{}')
  } catch {
    return {}
  }
}
/** The language the viewer last chose for the channel (in this browser). */
export const savedLanguage = (station) => stored()[station] ?? null
export function saveLanguage(station, language) {
  try {
    localStorage.setItem(KEY, JSON.stringify({ ...stored(), [station]: language }))
  } catch {
    /* storage is not available – the choice applies until closing */
  }
}

/**
 * The Audio menu: languages of the other channel sources together with the tracks of the currently playing source.
 * An item with `language` switches the source, with `track` only the track.
 */
export function audioMenu(session, tracks, locale) {
  const languages = session?.languages ?? []
  const current = session?.language ?? null
  const name = current ? langName(current, locale) : ''
  const own = tracks.map((t) => ({
    ...t,
    track: t.index,
    label: !name ? t.label : tracks.length < 2 ? name : t.unknown ? `${name} · ${t.index + 1}` : t.label.toLocaleLowerCase(locale).includes(name.toLocaleLowerCase(locale)) ? t.label : `${name} · ${t.label}`,
  }))
  if (name && !own.length) own.push({ track: 0, label: name })
  for (const o of own) if (o.detail) o.label += ` · ${o.detail}`
  const others = byName(languages.filter((l) => l !== current), locale).map((l) => ({ language: l.code, label: l.name }))
  return [...own, ...others].map((o, index) => ({ ...o, index }))
}
