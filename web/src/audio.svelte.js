// SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka
// The audio player: keeps playing while browsing the web.
// Spoken word (mode 'book'): chapters = the title files one after another, the position over the whole title is stored with the title.
// Music (mode 'music'): a track queue (album, artist, library), shuffle, repeat; a finished track
// counts as played.
import { api } from './api.js'

export const audio = $state({
  mode: 'book',
  item: null, // context: a spoken word title or an album / artist / library
  chapters: [], // book: chapters; music: queue tracks
  index: 0,
  current: null, // music: { title, creator, image, albumId }
  positionMs: 0, // book: in the whole title; music: in the track
  totalMs: 0,
  playing: false,
  rate: 1,
  shuffle: false,
  repeat: 'off', // off | all | one
  sleepUntil: 0,
  sleepChapter: false,
  error: '',
})

let el = null
let pendingOffset = null
let lastSaved = 0
let sleepTimer = null
let loadToken = 0

/** The <audio> element from the bar (AudioBar); the only one on the page. */
export function attachAudio(element) {
  el = element
}

/** Spoken word: from a chapter, from the start, otherwise from the stored position. */
export async function playAudiobook(id, { chapter = null, fromStart = false } = {}) {
  const d = await api.item(id)
  let start = 0
  const chapters = d.files.map((f) => {
    const c = { fileId: f.id, title: f.mediaInfo?.tags?.title || f.name.replace(/\.[^.]+$/, ''), startMs: start, durationMs: f.mediaInfo?.durationMs ?? 0 }
    start += c.durationMs
    return c
  })
  if (!chapters.length) return false
  saveNow()
  audio.mode = 'book'
  audio.item = { id: d.item.id, title: d.item.title, image: d.images.poster ?? null, author: d.people.filter((p) => p.kind === 'author').map((p) => p.name).join(', ') }
  audio.current = null
  audio.chapters = chapters
  audio.totalMs = start
  audio.error = ''
  const saved = d.userData && !d.userData.played ? d.userData.positionMs : 0
  seek(chapter !== null ? chapters[chapter].startMs : fromStart ? 0 : saved, true)
  return true
}

/**
 * Music: a track queue of an album / artist ({ item }) or a library ({ library }); [start] = the track to play
 * from (the rest of the album plays on and the previous tracks are in the queue before it).
 */
export async function playMusic(params, { start = null, shuffle = false, title = '', image = null } = {}) {
  const page = await api.queue({ ...params, shuffle: shuffle ? 'true' : '', start: shuffle && start ? start : '' })
  const tracks = page.items.filter((t) => t.kind === 'track')
  if (!tracks.length) return false
  saveNow()
  audio.mode = 'music'
  audio.item = { id: params.item ?? null, title, image, author: '' }
  audio.shuffle = shuffle
  audio.chapters = tracks.map((t, order) => ({ itemId: t.id, title: t.title, creator: t.creator, durationMs: t.durationMs ?? 0, order }))
  audio.error = ''
  const index = start ? Math.max(0, audio.chapters.findIndex((c) => c.itemId === start)) : 0
  await loadTrack(index, true)
  return true
}

/** Seeking to a position (ms): a book in the whole title, music in the track. */
export function seek(ms, autoplay = audio.playing) {
  if (!el || !audio.chapters.length) return
  if (audio.mode === 'music') {
    el.currentTime = Math.max(0, ms) / 1000
    return
  }
  const target = Math.max(0, Math.min(ms, Math.max(0, audio.totalMs - 500)))
  let index = audio.chapters.findIndex((c) => target < c.startMs + c.durationMs)
  if (index < 0) index = audio.chapters.length - 1
  loadChapter(index, target - audio.chapters[index].startMs, autoplay)
}

function setSource(fileId, offsetMs, autoplay) {
  const src = `/api/v1/files/${fileId}/stream`
  if (el.getAttribute('src') !== src) {
    pendingOffset = offsetMs
    el.src = src
  } else {
    el.currentTime = offsetMs / 1000
  }
  el.playbackRate = audio.rate
  if (autoplay) el.play().catch((e) => (audio.error = String(e?.message ?? e)))
}

function loadChapter(index, offsetMs, autoplay) {
  const c = audio.chapters[index]
  audio.index = index
  audio.positionMs = c.startMs + offsetMs
  setSource(c.fileId, offsetMs, autoplay)
  mediaSession()
}

/** Skladba fronty: soubor a obal alba z detailu skladby. */
async function loadTrack(index, autoplay) {
  const token = ++loadToken
  const t = audio.chapters[index]
  audio.index = index
  audio.positionMs = 0
  audio.totalMs = t.durationMs
  audio.current = { title: t.title, creator: t.creator, image: null, albumId: null }
  t.counted = false
  try {
    const d = await api.item(t.itemId)
    if (token !== loadToken) return
    const file = d.files[0]
    if (!file) throw new Error('no file')
    t.fileId = file.id
    audio.current = { title: t.title, creator: t.creator, image: d.parentId ? `/api/v1/items/${d.parentId}/images/poster` : null, albumId: d.parentId }
    setSource(file.id, 0, autoplay)
    mediaSession()
  } catch (e) {
    audio.error = String(e?.message ?? e)
  }
}

export const toggleAudio = () => (el?.paused ? el.play().catch(() => {}) : el?.pause())
export const skip = (seconds) => seek(audio.positionMs + seconds * 1000)

/** The previous / next chapter or track; previous first returns to the start when more than 3 s passed. */
export function chapterStep(delta) {
  if (audio.mode === 'music') {
    if (delta < 0 && audio.positionMs > 3000) return seek(0)
    const next = nextIndex(delta, true)
    if (next !== null) loadTrack(next, true)
    return
  }
  const c = audio.chapters[audio.index]
  if (delta < 0 && c && audio.positionMs - c.startMs > 3000) return seek(c.startMs)
  const i = audio.index + delta
  if (i >= 0 && i < audio.chapters.length) seek(audio.chapters[i].startMs)
}

/** The index of the next track by repeat; null = the end of the queue. */
function nextIndex(delta, manual) {
  const n = audio.chapters.length
  const i = audio.index + delta
  if (i >= 0 && i < n) return i
  if (audio.repeat === 'all' || manual) return (i + n) % n
  return null
}

/** Shuffle: the rest of the queue is shuffled (the playing track stays), turning it off restores the album order. */
export function toggleShuffle() {
  if (audio.mode !== 'music' || !audio.chapters.length) return
  audio.shuffle = !audio.shuffle
  const current = audio.chapters[audio.index]
  const rest = audio.chapters.filter((_, i) => i !== audio.index)
  if (audio.shuffle) {
    for (let i = rest.length - 1; i > 0; i--) {
      const j = Math.floor(Math.random() * (i + 1))
      ;[rest[i], rest[j]] = [rest[j], rest[i]]
    }
    audio.chapters = [current, ...rest]
    audio.index = 0
  } else {
    const ordered = [...audio.chapters].sort((a, b) => (a.order ?? 0) - (b.order ?? 0))
    audio.chapters = ordered
    audio.index = ordered.indexOf(current)
  }
}

export function cycleRepeat() {
  audio.repeat = audio.repeat === 'off' ? 'all' : audio.repeat === 'all' ? 'one' : 'off'
}

export function setRate(rate) {
  audio.rate = rate
  if (el) el.playbackRate = rate
}

/** Sleep timer: minutes, "chapter" = after the end of the chapter / track, null = off. */
export function setSleep(value) {
  clearTimeout(sleepTimer)
  audio.sleepUntil = 0
  audio.sleepChapter = value === 'chapter'
  if (typeof value === 'number') {
    audio.sleepUntil = Date.now() + value * 60000
    sleepTimer = setTimeout(() => {
      el?.pause()
      audio.sleepUntil = 0
    }, value * 60000)
  }
}

/** Stops and closes the bar (the spoken word position is saved). */
export function stopAudio() {
  saveNow()
  loadToken++
  el?.pause()
  el?.removeAttribute('src')
  setSleep(null)
  audio.item = null
  audio.current = null
  audio.chapters = []
  audio.playing = false
}

/** Pauses (e.g. when a video starts). */
export const pauseAudio = () => el?.pause()

function saveNow() {
  if (audio.mode !== 'book' || !audio.item || !audio.positionMs) return
  lastSaved = Date.now()
  api.progress(audio.item.id, Math.round(audio.positionMs), Math.round(audio.totalMs) || null).catch(() => {})
}

/** Music: a started track (after 10 s) and a finished track – the play count and last played. */
function countTrack(finished) {
  const t = audio.chapters[audio.index]
  if (!t || audio.mode !== 'music') return
  const duration = Math.round(audio.totalMs) || null
  if (finished) api.progress(t.itemId, duration ?? 0, duration).catch(() => {})
  else if (!t.counted) {
    t.counted = true
    api.progress(t.itemId, Math.round(audio.positionMs), duration).catch(() => {})
  }
}

// Events of the <audio> element (called by AudioBar).
export const audioEvents = {
  loadedmetadata() {
    if (pendingOffset !== null) {
      el.currentTime = pendingOffset / 1000
      pendingOffset = null
    }
    if (audio.mode === 'music') {
      if (Number.isFinite(el.duration)) audio.totalMs = Math.round(el.duration * 1000)
      return
    }
    // The duration is missing when the file has not been analysed yet – it is filled in from the browser.
    const c = audio.chapters[audio.index]
    if (c && !c.durationMs && Number.isFinite(el.duration)) {
      c.durationMs = Math.round(el.duration * 1000)
      let start = 0
      for (const ch of audio.chapters) {
        ch.startMs = start
        start += ch.durationMs
      }
      audio.totalMs = start
    }
  },
  timeupdate() {
    if (pendingOffset !== null) return
    if (audio.mode === 'music') {
      audio.positionMs = el.currentTime * 1000
      if (audio.positionMs > 10000) countTrack(false)
      return
    }
    const c = audio.chapters[audio.index]
    if (!c) return
    audio.positionMs = c.startMs + el.currentTime * 1000
    if (Date.now() - lastSaved > 10000 && !el.paused) saveNow()
  },
  play: () => (audio.playing = true),
  pause() {
    audio.playing = false
    saveNow()
  },
  ended() {
    if (audio.mode === 'music') return musicEnded()
    if (audio.sleepChapter) {
      audio.sleepChapter = false
      audio.playing = false
      saveNow()
      if (audio.index + 1 < audio.chapters.length) loadChapter(audio.index + 1, 0, false)
      return
    }
    if (audio.index + 1 < audio.chapters.length) {
      loadChapter(audio.index + 1, 0, true)
    } else {
      audio.positionMs = audio.totalMs
      saveNow() // the end of the title → the server marks it as finished
      audio.playing = false
    }
  },
  error() {
    audio.error = el?.error?.message || 'error'
  },
}

function musicEnded() {
  countTrack(true)
  const stop = audio.sleepChapter
  audio.sleepChapter = false
  if (audio.repeat === 'one' && !stop) {
    el.currentTime = 0
    el.play().catch(() => {})
    return
  }
  const next = nextIndex(1, false)
  if (next === null) {
    audio.playing = false
    return
  }
  loadTrack(next, !stop)
}

// Control from the lock screen / headphones (Media Session API).
function mediaSession() {
  if (!('mediaSession' in navigator) || !audio.item) return
  const music = audio.mode === 'music'
  const c = audio.chapters[audio.index]
  const image = music ? audio.current?.image : audio.item.image
  navigator.mediaSession.metadata = new MediaMetadata({
    title: c?.title ?? audio.item.title,
    artist: music ? (c?.creator ?? '') : audio.item.author,
    album: audio.item.title,
    artwork: image ? [{ src: `${image}?width=512`, sizes: '512x512' }] : [],
  })
  const handlers = {
    play: () => el.play(),
    pause: () => el.pause(),
    seekbackward: music ? null : () => skip(-30),
    seekforward: music ? null : () => skip(30),
    previoustrack: () => chapterStep(-1),
    nexttrack: () => chapterStep(1),
  }
  for (const [action, fn] of Object.entries(handlers)) {
    try {
      navigator.mediaSession.setActionHandler(action, fn)
    } catch {
      // the browser does not support the action
    }
  }
}
