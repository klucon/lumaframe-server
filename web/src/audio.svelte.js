// SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka
// The audio player: keeps playing while browsing the web.
// Spoken word (mode 'book'): chapters = the title files one after another, the position over the whole title is stored with the title.
// Music (mode 'music'): a track queue (album, artist, library), shuffle, repeat; a finished track
// counts as played.
// Internet radio (mode 'radio', big test 28. 12.): a station of the Radio library as a live stream, previous / next = stations.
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
  // radio: what the station plays ({ title, history, codec, bitrate, sampleRate }), the playing source and its format
  radio: { now: null, source: 0, codec: null, bitrate: null, direct: true },
})

const QUALITY_KEY = 'lumaframe.radioQuality'
/** Radio quality: best (lossless / the highest bitrate) or saver (the lowest bitrate). */
export const radioQuality = $state({ value: localStorage.getItem(QUALITY_KEY) === 'saver' ? 'saver' : 'best' })
export function setRadioQuality(value) {
  radioQuality.value = value
  localStorage.setItem(QUALITY_KEY, value)
}

// The source by the quality setting: lossless first, otherwise by bitrate; unknown bitrate counts as average.
export function pickSource(sources, quality = radioQuality.value) {
  if (!sources?.length) return 0
  const score = (a) => (a?.codec === 'flac' ? 100000 : (a?.bitrate ?? 128))
  const order = sources.map((a, i) => [score(a), i]).sort((x, y) => (quality === 'saver' ? x[0] - y[0] : y[0] - x[0]))
  return order[0][1]
}

let el = null
let pendingOffset = null
let lastSaved = 0
let sleepTimer = null
let loadToken = 0
let hls = null
let radioSession = null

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
  closeRadio()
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
  closeRadio()
  audio.mode = 'music'
  audio.item = { id: params.item ?? null, title, image, author: '' }
  audio.shuffle = shuffle
  audio.chapters = tracks.map((t, order) => ({ itemId: t.id, title: t.title, creator: t.creator, durationMs: t.durationMs ?? 0, order }))
  audio.error = ''
  const index = start ? Math.max(0, audio.chapters.findIndex((c) => c.itemId === start)) : 0
  await loadTrack(index, true)
  return true
}

/** Internet radio: [station] plays live in the bar; [stations] = the list for previous / next, [library] = the Radio library. */
export async function playRadio(station, stations = [station], library = null) {
  saveNow()
  audio.mode = 'radio'
  audio.item = { id: null, title: library?.name ?? '', image: null, author: '', libraryId: library?.id ?? null }
  audio.chapters = stations.map((s) => ({ stationId: s.id, title: s.name, logo: s.logo, sources: s.audio ?? [] }))
  audio.positionMs = 0
  audio.totalMs = 0
  audio.shuffle = false
  await tuneRadio(Math.max(0, stations.findIndex((s) => s.id === station.id)))
}

// The station in its original quality relayed by the server (FLAC stays FLAC); [transcode] / an HLS source go through a live
// session. [source] = the chosen quality, otherwise by the setting.
async function tuneRadio(index, transcode = false, source = null) {
  if (!el) return
  const token = ++loadToken
  closeRadio()
  const s = audio.chapters[index]
  if (audio.index !== index) audio.radio.now = null
  audio.index = index
  audio.current = { title: s.title, creator: '', image: s.logo, albumId: null }
  audio.error = ''
  const wanted = source ?? pickSource(s.sources)
  try {
    if (!transcode) {
      const play = await api.radio.play(s.stationId, wanted)
      if (token !== loadToken) return
      audio.radio = { ...audio.radio, source: play.source, codec: play.codec, bitrate: play.bitrate, direct: play.direct }
      if (play.direct) {
        radioSession = { session: null, transcode: false, index, source: play.source }
        el.src = play.url
        el.playbackRate = 1
        el.play().catch((e) => (audio.error = String(e?.message ?? e)))
        mediaSession()
        pollRadio()
        return
      }
    }
    const session = await api.live.play(s.stationId, transcode, wanted, {})
    if (token !== loadToken) return void api.live.stop(session.session).catch(() => {})
    radioSession = { session: session.session, transcode, index, source: wanted }
    audio.radio = { ...audio.radio, direct: false }
    const { default: Hls } = await import('hls.js')
    if (token !== loadToken) return
    if (Hls.isSupported()) {
      hls = new Hls({ liveSyncDurationCount: 3, maxBufferLength: 20 })
      hls.on(Hls.Events.ERROR, (_, data) => {
        if (data.fatal) radioFailed()
      })
      hls.loadSource(session.playlist)
      hls.attachMedia(el)
    } else {
      el.src = session.playlist
    }
    el.playbackRate = 1
    el.play().catch((e) => (audio.error = String(e?.message ?? e)))
    mediaSession()
  } catch (e) {
    if (token === loadToken) audio.error = String(e?.message ?? e)
  }
}

// A stream the browser cannot play: once more transcoded, then an error.
function radioFailed() {
  if (radioSession && !radioSession.transcode) tuneRadio(radioSession.index, true, radioSession.source)
  else audio.error = 'error'
}

/** Another quality of the playing station. */
export function setRadioSource(source) {
  if (audio.mode === 'radio') tuneRadio(audio.index, false, source)
}

// What plays: the server reads it from the stream while relaying it; checked every 10 s.
let radioPoll = null
function pollRadio() {
  clearInterval(radioPoll)
  const check = async () => {
    const s = audio.chapters[audio.index]
    if (audio.mode !== 'radio' || !s) return clearInterval(radioPoll)
    try {
      const now = await api.radio.now(s.stationId)
      if (audio.mode !== 'radio' || audio.chapters[audio.index] !== s) return
      const changed = now.title !== audio.radio.now?.title
      audio.radio.now = now
      if (changed) mediaSession()
    } catch {
      // without an answer the player keeps the last song
    }
  }
  setTimeout(check, 2000)
  radioPoll = setInterval(check, 10000)
}

function closeRadio() {
  hls?.destroy()
  hls = null
  clearInterval(radioPoll)
  if (radioSession?.session) api.live.stop(radioSession.session).catch(() => {})
  radioSession = null
}

// Live radio does not resume from an old buffer: a pause closes the session, play tunes the station again.
function pauseRadio() {
  loadToken++
  closeRadio()
  el?.pause()
  el?.removeAttribute('src')
  audio.playing = false
}

/** Seeking to a position (ms): a book in the whole title, music in the track. */
export function seek(ms, autoplay = audio.playing) {
  if (!el || !audio.chapters.length || audio.mode === 'radio') return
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

export function toggleAudio() {
  if (audio.mode === 'radio') return audio.playing ? pauseRadio() : tuneRadio(audio.index)
  if (el?.paused) el.play().catch(() => {})
  else el?.pause()
}
export const skip = (seconds) => seek(audio.positionMs + seconds * 1000)

/** The previous / next chapter or track; previous first returns to the start when more than 3 s passed. */
export function chapterStep(delta) {
  if (audio.mode === 'radio') {
    const n = audio.chapters.length
    if (n) tuneRadio((audio.index + delta + n) % n)
    return
  }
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
  closeRadio()
  el?.pause()
  el?.removeAttribute('src')
  setSleep(null)
  audio.item = null
  audio.current = null
  audio.chapters = []
  audio.playing = false
}

/** Pauses (e.g. when a video starts). */
export const pauseAudio = () => (audio.mode === 'radio' && audio.playing ? pauseRadio() : el?.pause())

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
    if (audio.mode === 'radio') return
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
    if (pendingOffset !== null || audio.mode === 'radio') return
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
    if (audio.mode === 'radio') return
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
    // radio: hls.js reports its own errors; without it (native HLS) the transcoded stream is tried
    if (audio.mode === 'radio') return void (!hls && el?.getAttribute('src') && radioFailed())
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
  const music = audio.mode === 'music' || audio.mode === 'radio'
  const radio = audio.mode === 'radio'
  const c = audio.chapters[audio.index]
  const image = music ? audio.current?.image : audio.item.image
  navigator.mediaSession.metadata = new MediaMetadata({
    title: (radio && audio.radio.now?.title) || (c?.title ?? audio.item.title),
    artist: radio ? (audio.radio.now?.title ? c?.title : audio.item.title) : music ? (c?.creator ?? '') : audio.item.author,
    album: audio.item.title,
    artwork: image ? [{ src: radio ? image : `${image}?width=512`, sizes: '512x512' }] : [],
  })
  const handlers = {
    play: () => (radio ? toggleAudio() : el.play()),
    pause: () => (radio ? pauseRadio() : el.pause()),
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
