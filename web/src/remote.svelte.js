// SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka
// Play on… and watch handoff: the open web is a receiver just like the TV app.
import { api } from './api.js'

/** The player on this page: Player.svelte sets the functions while it plays a title from the server. */
export const localPlayer = { state: null, pause: null, resume: null, seek: null, next: null }

/** The name of this device for the list on other devices, e.g. "Chrome · Android". */
export function deviceName(ua = navigator.userAgent) {
  const browser = /Edg\//.test(ua) ? 'Edge' : /Firefox\//.test(ua) ? 'Firefox' : /OPR\//.test(ua) ? 'Opera' : /Chrome\//.test(ua) ? 'Chrome' : /Safari\//.test(ua) ? 'Safari' : 'Web'
  const system = /Android/.test(ua) ? 'Android' : /iPhone/.test(ua) ? 'iPhone' : /iPad/.test(ua) ? 'iPad' : /Windows/.test(ua) ? 'Windows' : /Mac OS X/.test(ua) ? 'macOS' : /Linux/.test(ua) ? 'Linux' : ''
  return system ? `${browser} · ${system}` : browser
}

/** The player address for the play command (position null = the profile's stored position). */
export const playHash = (c) => `#/play/${c.itemId}` + (c.positionMs !== null && c.positionMs !== undefined ? `?t=${c.positionMs}` : '')

const WAIT_S = 25
const STATE_MS = 5000
const RETRY_MS = 10000

/**
 * Waits for commands while the page is visible and reports what is playing here. [onCommand] gets the play and stop commands.
 * Returns a function that ends the receiving and signs the receiver off.
 */
export function startReceiver(onCommand) {
  // An automated browser (post-deployment tests) is not offered as a device.
  if (navigator.webdriver) return () => {}
  const name = deviceName()
  let running = true
  let idleSent = false
  let controller = null
  const visible = () => document.visibilityState === 'visible'
  async function loop() {
    while (running) {
      if (!visible()) {
        await new Promise((r) => setTimeout(r, 1000))
        continue
      }
      controller = new AbortController()
      try {
        const commands = await api.remoteCommands(name, WAIT_S, controller.signal)
        for (const c of commands ?? []) handle(c)
      } catch (e) {
        if (!running) return
        if (e?.status === 404) return // an older server
        // An interruption by hiding the page is not an error – after returning it waits right away, not after 10 s
        if (controller.signal.aborted) continue
        await new Promise((r) => setTimeout(r, RETRY_MS))
      }
    }
  }
  function handle(c) {
    if (c.type === 'pause') localPlayer.pause?.()
    else if (c.type === 'resume') localPlayer.resume?.()
    else if (c.type === 'seek' && c.positionMs !== null) localPlayer.seek?.(c.positionMs)
    // "Next" from the remote: the next episode / queue item
    else if (c.type === 'next' && localPlayer.next) localPlayer.next()
    else onCommand(c)
  }
  const stateTimer = setInterval(() => {
    if (!visible()) return
    const s = localPlayer.state?.()
    if (!s && idleSent) return
    api.remoteState(name, s ?? { itemId: null }).then(() => (idleSent = !s), () => {})
  }, STATE_MS)
  const onHide = () => {
    if (!visible()) controller?.abort()
  }
  document.addEventListener('visibilitychange', onHide)
  loop()
  return () => {
    running = false
    clearInterval(stateTimer)
    document.removeEventListener('visibilitychange', onHide)
    controller?.abort()
    api.remoteLeave().catch(() => {})
  }
}
