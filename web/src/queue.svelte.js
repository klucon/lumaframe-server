// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Ondřej Klučka
// The play queue: a list of items played one after another. It is kept in sessionStorage, so it survives
// a page reload in the player, but not closing the tab.
import { api } from './api.js'

const KEY = 'lumaframe.queue'

function restore() {
  try {
    const saved = JSON.parse(sessionStorage.getItem(KEY) ?? 'null')
    if (saved && Array.isArray(saved.items)) return saved
  } catch {
    /* no stored queue */
  }
  return { items: [], index: -1, shuffle: false }
}

export const queue = $state(restore())

function persist() {
  try {
    sessionStorage.setItem(KEY, JSON.stringify({ items: queue.items, index: queue.index, shuffle: queue.shuffle }))
  } catch {
    /* the queue applies at least until a page reload */
  }
}

/** Loads the queue from the server and starts the first item. [params]: { item } | { library, path? }, plus start. */
export async function playQueue(params, shuffle = false) {
  const { items } = await api.queue({ ...params, shuffle: shuffle ? 'true' : '' })
  if (!items.length) return false
  queue.items = items.map((i) => ({ id: i.id, title: i.title, season: i.season, episode: i.episode, image: i.image }))
  queue.index = 0
  queue.shuffle = shuffle
  persist()
  location.hash = `#/play/${items[0].id}`
  return true
}

/** The player announces what is playing: when it is in the queue, it moves to that position; otherwise the queue is dropped. */
export function syncQueue(id) {
  const index = queue.items.findIndex((i) => i.id === id)
  if (index < 0) clearQueue()
  else if (index !== queue.index) {
    queue.index = index
    persist()
  }
}

/** An episode played directly (without a queue): further series episodes are added by themselves, so the next one follows after the end. */
export async function queueEpisodes(seriesId, id) {
  if (queue.index >= 0) return
  const { items } = await api.queue({ item: seriesId, start: id })
  if (queue.index >= 0 || items[0]?.id !== id) return
  setQueue(items, 0)
}

/** A queue from a ready list of items; the one at position [index] plays. */
export function setQueue(items, index) {
  queue.items = items.map((i) => ({ id: i.id, title: i.title, season: i.season, episode: i.episode, image: i.image }))
  queue.index = index
  queue.shuffle = false
  persist()
}

export function clearQueue() {
  queue.items = []
  queue.index = -1
  persist()
}

export const nextItem = () => (queue.index >= 0 ? (queue.items[queue.index + 1] ?? null) : null)
export const previousItem = () => (queue.index > 0 ? queue.items[queue.index - 1] : null)

/** Moving to a queue item without a new history entry (Back leads out of the player). */
export function goTo(item) {
  if (item) location.replace(`#/play/${item.id}`)
}
