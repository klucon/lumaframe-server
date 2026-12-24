// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Ondřej Klučka
import { mock, test } from 'node:test'
import assert from 'node:assert/strict'
import { PlaybackHealth, WINDOW_MS } from '../src/playbackHealth.js'
import { t } from '../src/i18n.js'

function setup() {
  let now = 1000
  const health = new PlaybackHealth(() => now, () => 1_800_000_000_000 + now)
  const wait = (ms) => (now += ms)
  let frames = 0
  let dropped = 0
  /** Seconds of normal playback. */
  const play = (seconds, { drop = 0, hidden = false } = {}) => {
    for (let i = 0; i < seconds; i++) {
      wait(1000)
      frames += 50
      dropped += drop
      health.sample({ buffer: 5, dropped, frames, hidden, moved: true })
    }
  }
  const restartFrames = () => (frames = dropped = 0)
  return { health, wait, play, restartFrames }
}

test('start, running time and a calm stream', () => {
  const { health, wait, play } = setup()
  health.waiting() // loading before the first frame is not an outage
  assert.equal(health.verdict(), 'start')
  wait(1200)
  health.playing()
  health.sample({ buffer: 5 })
  play(60)
  const view = health.read()
  assert.equal(view.verdict, 'ok')
  assert.equal(view.startupMs, 1200)
  assert.equal(view.playedMs, 60_000)
  assert.deepEqual(view.outages, [])
})

test('an interruption is dated, explained and later only remembered', () => {
  const { health, wait, play } = setup()
  health.bitrate = () => 2e6
  health.playing()
  play(10)
  health.received(500_000, 50) // 80 Mb/s: the connection to the server is enough
  health.waiting()
  wait(4000)
  assert.equal(health.verdict(), 'source')
  assert.equal(health.read().stalls, 1)
  assert.equal(health.outages()[0].now, true)
  health.playing()
  const [outage] = health.outages()
  assert.equal(outage.ms, 4000)
  assert.equal(outage.now, false)
  assert.equal(outage.at, 1_800_000_000_000 + 11_000)
  assert.equal(health.verdict(), 'source')
  play(61)
  assert.equal(health.verdict(), 'recovered')
})

test('a slow or lost link to the server is told apart from the provider', () => {
  for (const trouble of [(h) => h.received(500_000, 3000), (h) => h.linkTrouble()]) {
    const { health, wait, play } = setup()
    health.bitrate = () => 2e6
    health.playing()
    play(5)
    trouble(health)
    health.waiting()
    wait(1000)
    assert.equal(health.verdict(), 'network')
  }
})

test('without download times the cause stays open', () => {
  const { health, wait, play } = setup()
  health.playing()
  play(5)
  health.received(500_000)
  health.waiting()
  wait(1000)
  assert.equal(health.verdict(), 'slow')
})

test('seeking, switching a track, pausing and tiny waits are not interruptions', () => {
  const { health, wait, play } = setup()
  health.playing()
  play(5)
  health.settle()
  health.waiting()
  wait(3000)
  health.playing()
  health.pause()
  health.waiting()
  wait(60_000)
  assert.equal(health.verdict(), 'paused')
  health.playing()
  health.waiting()
  wait(200)
  health.playing()
  assert.equal(health.read().stalls, 0)
})

test('a failed source counts as one interruption until the next picture', () => {
  const { health, wait, play } = setup()
  health.playing()
  play(5)
  health.waiting()
  wait(10_000)
  health.interrupted() // the player moved to the next source
  health.settle()
  wait(2000)
  health.playing()
  assert.deepEqual(health.outages().map((o) => o.ms), [12_000])
})

test('dropped frames blame the device, but not in a hidden tab, and survive a new stream', () => {
  const visible = setup()
  visible.health.playing()
  visible.play(10, { drop: 5 })
  assert.equal(visible.health.verdict(), 'device')
  visible.restartFrames()
  visible.play(10)
  assert.equal(visible.health.read().dropped, 50)
  assert.equal(visible.health.read().frames, 1000)

  const hidden = setup()
  hidden.health.playing()
  hidden.play(10, { drop: 40, hidden: true })
  assert.equal(hidden.health.verdict(), 'ok')
})

test('history covers two minutes and a new station starts from zero', () => {
  const { health, play } = setup()
  health.playing()
  play(400)
  const { samples, t: now } = health.read()
  assert.ok(samples.length >= 120 && samples.length <= 121)
  assert.ok(now - samples[0].t <= WINDOW_MS)
  health.reset()
  assert.deepEqual([health.read().samples.length, health.read().playedMs, health.verdict()], [0, 0, 'start'])
})

test('every verdict has a sentence in both languages', () => {
  for (const language of ['cs', 'en']) {
    const { verdicts } = t(language).player.health
    for (const key of ['start', 'paused', 'network', 'source', 'conversion', 'slow', 'device', 'recovered', 'ok']) assert.equal(typeof verdicts[key], 'string', `${language} ${key}`)
  }
})

test('the picture moving just before it stopped does not end the interruption', () => {
  mock.timers.enable({ apis: ['setInterval'] })
  try {
    let now = 0
    const video = Object.assign(new EventTarget(), {
      currentTime: 0, paused: false, seeking: false, readyState: 4, buffered: { length: 0 },
      getVideoPlaybackQuality: () => ({ droppedVideoFrames: 0, totalVideoFrames: 0 }),
    })
    const health = new PlaybackHealth(() => now, () => now)
    const second = (moves) => {
      now += 1000
      video.currentTime += moves
      mock.timers.tick(1000)
    }
    const detach = health.attach(video)
    second(1)
    now += 600
    video.currentTime += 0.6
    video.readyState = 2
    video.dispatchEvent(new Event('waiting'))
    now -= 600
    second(0)
    second(0.1) // hls.js tries to nudge the picture
    second(0)
    assert.equal(health.read().stalls, 1)
    assert.equal(health.outages()[0].now, true)
    video.readyState = 4
    second(1)
    assert.deepEqual(health.outages().map((o) => [o.ms, o.now]), [[3400, false]])
    detach()
  } finally {
    mock.timers.reset()
  }
})
