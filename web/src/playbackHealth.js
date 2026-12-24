// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Ondřej Klučka
// Playback progress for the Info menu: how long and how smoothly it plays, when the picture stopped and what most likely caused it.
// It belongs to the player, not the control bar: it measures even with the menu closed and survives switching the source of the same channel.

export const WINDOW_MS = 120_000
/** The viewer does not notice a shorter wait. */
const STALL_MIN_MS = 250
/** How old problems still decide what is "now". */
const RECENT_MS = 60_000
const RATE_MS = 6000
const KEEP_EVENTS = 50
const DROPPED_LIMIT = 0.02
const DROPPED_MIN_FRAMES = 300
/** The connection must download segments at least this much faster than they play; otherwise the bottleneck is between the device and the server. */
const LINK_MARGIN = 1.3

export class PlaybackHealth {
  /** [clock] = elapsed time in ms, [wall] = real time for display. */
  constructor(clock = () => performance.now(), wall = () => Date.now()) {
    this.clock = clock
    this.wall = wall
    /** Filled in by the player when it knows: the required bitrate (b/s) and whether the server transcodes the video. */
    this.bitrate = null
    this.converting = null
    this.reset()
  }

  /** A new title or channel: everything from zero, the time to the first frame runs from now. */
  reset() {
    this.loadAt = this.clock()
    this.startupMs = null
    this.started = false
    this.settling = false
    this.paused = false
    this.playedMs = 0
    this.sampleAt = null
    this.stall = null
    this.stalls = 0
    this.stallMs = 0
    this.events = []
    this.samples = []
    this.pieces = []
    this.bytes = 0
    this.dropped = 0
    this.frames = 0
    this.lastFrames = null
    this.linkTroubleAt = null
  }

  playing() {
    if (!this.started) {
      this.started = true
      this.startupMs = Math.round(this.clock() - this.loadAt)
    }
    this.settling = false
    this.paused = false
    this.#closeStall()
  }

  /** The picture waits for data. Waiting after seeking and after the viewer switches a track or source is not an outage. */
  waiting() {
    if (!this.started || this.settling || this.paused || this.stall) return
    this.stall = { at: this.wall(), from: this.clock() }
  }

  /** The player moved elsewhere by itself because the source failed: the outage lasts until the next frame. */
  interrupted() {
    this.settling = false
    this.waiting()
  }

  /** Seeking or a new stream; a running outage continues. */
  settle() {
    if (!this.stall) this.settling = true
  }

  pause() {
    this.paused = true
    this.#closeStall()
  }

  /** A downloaded video segment: the size and the download time (ms) when known. */
  received(bytes, loadMs = null) {
    this.bytes += bytes
    this.pieces.push({ t: this.clock(), bytes, loadMs })
    const from = this.clock() - RECENT_MS
    while (this.pieces.length && this.pieces[0].t < from) this.pieces.shift()
  }

  /** The server does not respond at all (timeout, dropped connection). */
  linkTrouble() {
    this.linkTroubleAt = this.clock()
  }

  sample({ buffer, dropped = 0, frames = 0, hidden = false, moved = false }) {
    const t = this.clock()
    const elapsed = this.sampleAt === null ? 0 : t - this.sampleAt
    this.sampleAt = t
    if (!this.started) return
    if (moved && !this.paused) {
      this.settling = false
      this.#closeStall()
    }
    if (!this.paused && !this.stall && !this.settling) this.playedMs += elapsed
    // A new stream counts frames from zero again; the total goes on.
    const last = this.lastFrames && frames >= this.lastFrames.frames ? this.lastFrames : { dropped: 0, frames: 0 }
    const newDropped = Math.max(0, dropped - last.dropped)
    const newFrames = frames - last.frames
    this.lastFrames = { dropped, frames }
    this.dropped += newDropped
    this.frames += newFrames
    this.samples.push({ t, buffer, rate: this.rate(), dropped: newDropped, frames: newFrames, hidden, stalled: !!this.stall })
    while (this.samples.length && this.samples[0].t < t - WINDOW_MS) this.samples.shift()
  }

  /** How much data is arriving now (b/s); null = the player cannot tell. */
  rate() {
    if (!this.bytes) return null
    const t = this.clock()
    const span = Math.min(RATE_MS, Math.max(1000, t - this.loadAt))
    return (this.pieces.reduce((sum, p) => (p.t > t - span ? sum + p.bytes : sum), 0) * 8000) / span
  }

  /** Is the connection between the device and the server insufficient? true / false, null = cannot tell. [bitrate] = the required rate in b/s. */
  #linkSlow(bitrate) {
    if (this.linkTroubleAt !== null && this.clock() - this.linkTroubleAt < RECENT_MS) return true
    const timed = this.pieces.filter((p) => p.loadMs > 0)
    if (!timed.length || !(bitrate > 0)) return null
    const speed = (timed.reduce((sum, p) => sum + p.bytes, 0) * 8000) / timed.reduce((sum, p) => sum + p.loadMs, 0)
    return speed < bitrate * LINK_MARGIN
  }

  /** In one sentence: 'start' | 'paused' | 'network' | 'source' | 'slow' | 'device' | 'recovered' | 'ok'. */
  verdict() {
    if (!this.started) return 'start'
    if (this.paused) return 'paused'
    const t = this.clock()
    const stalledNow = this.stall && t - this.stall.from > STALL_MIN_MS
    const last = this.events.at(-1)
    if (stalledNow || (last && t - last.end < RECENT_MS)) {
      const link = this.#linkSlow(this.bitrate?.() ?? 0)
      return link === null ? 'slow' : link ? 'network' : 'source'
    }
    // A hidden tab does not draw frames, it does not belong in the device assessment.
    const seen = this.samples.filter((s) => !s.hidden && s.t > t - RECENT_MS)
    const frames = seen.reduce((sum, s) => sum + s.frames, 0)
    if (frames >= DROPPED_MIN_FRAMES && seen.reduce((sum, s) => sum + s.dropped, 0) / frames > DROPPED_LIMIT) return 'device'
    return this.stalls ? 'recovered' : 'ok'
  }

  /** Outages from the newest: { at, ms, now }. */
  outages() {
    const open = this.stall ? this.clock() - this.stall.from : 0
    const list = this.events.map(({ at, ms }) => ({ at, ms, now: false }))
    if (open > STALL_MIN_MS) list.push({ at: this.stall.at, ms: open, now: true })
    return list.reverse()
  }

  /** Everything for the menu at once. */
  read() {
    const outages = this.outages()
    const { startupMs, playedMs, dropped, frames } = this
    const open = outages.find((o) => o.now)
    return {
      verdict: this.verdict(),
      startupMs,
      playedMs,
      dropped,
      frames,
      stalls: this.stalls + (open ? 1 : 0),
      stallMs: this.stallMs + (open?.ms ?? 0),
      outages,
      samples: [...this.samples],
      t: this.clock(),
      wall: this.wall(),
    }
  }

  #closeStall() {
    if (!this.stall) return
    const { at, from } = this.stall
    const end = this.clock()
    this.stall = null
    if (end - from <= STALL_MIN_MS) return
    this.stalls += 1
    this.stallMs += end - from
    this.events = [...this.events, { at, ms: end - from, end }].slice(-KEEP_EVENTS)
  }

  /** Watches the video element until the returned function is called. [total] = the total downloaded bytes when the player knows them. */
  attach(video, { total = null } = {}) {
    let position = video.currentTime
    let known = 0
    if (this.started) this.settle()
    if (!video.paused && video.readyState >= 3) this.playing()
    const read = () => {
      const all = total?.() ?? 0
      if (all > known) this.received(all - known)
      known = all
      const q = video.getVideoPlaybackQuality?.()
      // The picture runs again: since the stop (or the last check) it moved a bit, not just a tiny nudge by the player.
      const step = video.currentTime - position
      const moved = !video.seeking && video.readyState >= 3 && step > 0.4 && step < 5
      position = video.currentTime
      this.sample({ buffer: bufferAhead(video), dropped: q?.droppedVideoFrames, frames: q?.totalVideoFrames, hidden: globalThis.document?.hidden, moved })
    }
    const from = (action) => () => {
      position = video.currentTime
      action()
    }
    const on = {
      playing: () => this.playing(),
      waiting: from(() => !video.paused && !video.seeking && this.waiting()),
      pause: () => this.pause(),
      play: () => (this.paused = false),
      seeking: from(() => this.settle()),
      emptied: from(() => this.settle()),
      ended: () => this.pause(),
    }
    for (const [name, listener] of Object.entries(on)) video.addEventListener(name, listener)
    const timer = setInterval(read, 1000)
    return () => {
      clearInterval(timer)
      for (const [name, listener] of Object.entries(on)) video.removeEventListener(name, listener)
    }
  }
}

export function bufferAhead(video) {
  for (let i = 0; i < video.buffered.length; i++) {
    if (video.buffered.start(i) <= video.currentTime + 0.1 && video.buffered.end(i) > video.currentTime) return video.buffered.end(i) - video.currentTime
  }
  return 0
}
