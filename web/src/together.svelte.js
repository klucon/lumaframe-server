// SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka
// Watch together: one room on the server, every member's player follows its state.
import { api } from './api.js'
import { localPlayer } from './remote.svelte.js'

/** The open room on this page (null code = not watching together). */
export const together = $state({ code: null, room: null, error: '' })

/** A position difference above this is corrected by seeking (smaller ones are network noise). */
export const DRIFT_MS = 2000
const WAIT_S = 25
const RETRY_MS = 5000
// After applying a change from the room the player's own pause/seek events are not sent back.
const ECHO_MS = 1500

/** What the local player has to do to match the room: pause, resume and/or seek (pure – tested). */
export function syncSteps(room, local) {
  if (!room || !local || local.itemId !== room.itemId) return []
  const steps = []
  if (Math.abs(local.positionMs - room.positionMs) > DRIFT_MS) steps.push({ type: 'seek', positionMs: room.positionMs })
  if (room.paused && !local.paused) steps.push({ type: 'pause' })
  if (!room.paused && local.paused) steps.push({ type: 'resume' })
  return steps
}

/** A room code typed by a person: letters and digits only, upper case. */
export const normalizeCode = (text) => (text ?? '').toUpperCase().replace(/[^A-Z0-9]/g, '').slice(0, 6)

/** The invitation link for the room. */
export const inviteLink = (code, origin = location.origin + location.pathname) => `${origin}#/together/${code}`

let controller = null
let applyingUntil = 0

function apply(room) {
  together.room = room
  if (location.hash.split('?')[0] !== `#/play/${room.itemId}`) {
    // another title in the room (for example the next episode) – the player opens it at the room position
    location.hash = `#/play/${room.itemId}?t=${room.positionMs}`
    return
  }
  const steps = syncSteps(room, localPlayer.state?.())
  if (steps.length) applyingUntil = Date.now() + ECHO_MS
  for (const s of steps) {
    if (s.type === 'seek') localPlayer.seek?.(s.positionMs)
    else if (s.type === 'pause') localPlayer.pause?.()
    else localPlayer.resume?.()
  }
}

async function loop(code) {
  while (together.code === code) {
    controller = new AbortController()
    try {
      const room = await api.togetherWait(code, together.room?.version ?? 0, WAIT_S, controller.signal)
      if (together.code !== code) return
      together.error = ''
      apply(room)
    } catch (e) {
      if (together.code !== code) return
      if (e?.status === 404) return void leaveTogether(false)
      await new Promise((r) => setTimeout(r, RETRY_MS))
    }
  }
}

function enter(room) {
  together.code = room.code
  together.room = room
  together.error = ''
  apply(room)
  loop(room.code)
}

/** Starts a room for the playing title; everybody who joins continues from here. */
export async function startTogether(itemId, positionMs) {
  enter(await api.togetherCreate(itemId, Math.max(0, Math.round(positionMs))))
}

export async function joinTogether(code) {
  enter(await api.togetherJoin(normalizeCode(code)))
}

export function leaveTogether(tell = true) {
  const code = together.code
  together.code = null
  together.room = null
  controller?.abort()
  if (tell && code) api.togetherLeave(code).catch(() => {})
}

/** The local viewer paused, resumed or seeked: the change goes to the room (except echoes of a room change). */
export function reportLocal(action) {
  if (!together.code || Date.now() < applyingUntil) return
  const s = localPlayer.state?.()
  if (!s || s.itemId !== together.room?.itemId) return
  api
    .togetherChange(together.code, { action, positionMs: Math.round(s.positionMs) })
    .then((room) => (together.room = room))
    .catch(() => {})
}

/** The player is ready: instead of autoplay it takes the room state (a paused room stays paused). */
export function togetherReady() {
  if (together.room) apply(together.room)
}

/** The player plays the room's title (then it follows the room instead of autoplay). */
export const inRoom = (itemId) => !!together.code && together.room?.itemId === itemId
