// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Ondřej Klučka
import { api } from './api.js'

const remembered = new Map()

export const sourceKey = (source) => source.addon.id + ':' + source.id
export const sourceRef = (source) => sourceKey(source) + (source.providerId ? ':' + source.providerId : '')
export const sourceRequest = (source) => ({ id: source.id, ...(source.providerId && { providerId: source.providerId }) })

export function vodHref(source, action = 'title', otherSources = []) {
  const query = new URLSearchParams()
  if (source.providerId) query.set('providerId', source.providerId)
  for (const other of otherSources) query.append('vod', sourceRef(other))
  return '#/vod/' + action + '/' + encodeURIComponent(source.addon.id) + '/' + encodeURIComponent(source.id) +
    (query.size ? '?' + query : '')
}

export function rememberVod(source) {
  const key = sourceKey(source)
  remembered.delete(key)
  remembered.set(key, source)
  if (remembered.size > 500) remembered.delete(remembered.keys().next().value)
  return source
}

export function vodSource(key, addons) {
  const [addonId, id, providerId, ...extra] = key.split(':')
  const addon = addons.find((item) => item.id === addonId)
  if (!addon || !id || extra.length) return null
  return remembered.get(addonId + ':' + id) ?? { id, addon, providerId }
}

export function imageSrc(image, width) {
  if (!image) return null
  if (image.startsWith('https://')) return image
  return image + (image.includes('?') ? '&' : '?') + 'width=' + width
}

/**
 * Platform badges for title sources: each platform once; locked when the account tier does not unlock it
 * for any of its sources – with the tier that unlocks it.
 */
export function providerMarks(sources) {
  const byAddon = new Map()
  for (const source of sources) {
    const mark = byAddon.get(source.addon.id)
    if (!mark) byAddon.set(source.addon.id, { ...source.addon, locked: !!source.locked, plan: source.requiredPlan ?? null })
    else if (!source.locked) mark.locked = false
  }
  return [...byAddon.values()]
}

export async function vodDetail(source) {
  const detail = await api.vod.action(source.addon.id, 'detail', sourceRequest(source))
  return rememberVod({ ...source, ...detail })
}

/** Sources without repeats by key: the provider occasionally returns the same title twice and a duplicate key breaks rendering. */
export function uniqueSources(sources) {
  const seen = new Set()
  return sources.filter((source) => !seen.has(sourceKey(source)) && seen.add(sourceKey(source)))
}

/**
 * Merged titles from the server (`/api/v1/vod/search`) for the grid: library titles (`local`, the first is the main one)
 * and platform sources (`sources`, each with the add-on in `addon`) → a poster with a link to the detail.
 */
export function vodGroups(titles) {
  return titles.map(({ kind, local, sources }) => {
    sources.forEach(rememberVod)
    const item = local[0] ?? sources[0]
    const query = new URLSearchParams()
    if (local.length) {
      for (const source of sources) query.append('vod', sourceRef(source))
      for (const copy of local.slice(1)) query.append('copy', copy.id)
    }
    return {
      ...item,
      kind,
      key: local.length ? 'local:' + item.id : sourceKey(item),
      image: item.image ?? sources.find((source) => source.image)?.image,
      year: item.year ?? sources.find((source) => source.year)?.year,
      sources,
      local,
      href: local.length ? '#/item/' + item.id + (query.size ? '?' + query : '') : vodHref(item, 'title', sources.slice(1)),
    }
  })
}
