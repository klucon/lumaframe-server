<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- The playback remote for another device: what is playing on the TV, seeking, pause, stop, next episode, returning to the browser. -->
<script>
  import Icon from './Icon.svelte'
  import { api, ApiError } from './api.js'
  import { onDestroy } from 'svelte'
  import { clock } from './i18n.js'

  let { tx, target } = $props()
  let device = $state(null)
  let gone = $state(false)
  // The device name stays even after it disappears (the message "… disconnected")
  let lastName = $state('')
  // Dragging the slider: requests do not overwrite the position until the user releases it
  let dragging = $state(null)
  let error = $state('')
  let polledAt = 0
  let now = $state(Date.now())
  const openedAt = Date.now()
  const STARTING_MS = 20000

  async function poll() {
    try {
      const all = await api.remoteTargets()
      device = all.find((t) => t.id === target) ?? null
      if (device) lastName = device.name
      gone = device === null
      polledAt = Date.now()
    } catch (e) {
      error = e instanceof ApiError ? e.message : String(e)
    }
  }
  // The position between requests computed from the elapsed time (the TV reports the state every few seconds).
  const position = $derived.by(() => {
    if (!device?.item) return 0
    const extra = device.paused ? 0 : Math.max(0, now - polledAt)
    return Math.min(device.positionMs + extra, device.durationMs ?? Infinity)
  })
  const starting = $derived(!device?.item && now - openedAt < STARTING_MS)

  async function send(type, positionMs = null) {
    error = ''
    try {
      device = await api.remoteCommand(target, { type, positionMs })
      if (device) lastName = device.name
      polledAt = Date.now()
      setTimeout(poll, 800)
    } catch (e) {
      error = e instanceof ApiError ? e.message : String(e)
      if (e instanceof ApiError && e.status === 404) gone = true
    }
  }
  const seekBy = (ms) => send('seek', Math.max(0, Math.round(position + ms)))
  async function toBrowser() {
    const item = device?.item
    const at = Math.round(position)
    await send('stop')
    if (item) location.hash = `#/play/${item.id}?t=${at}`
  }

  const timer = setInterval(poll, 1500)
  const tick = setInterval(() => (now = Date.now()), 500)
  onDestroy(() => {
    clearInterval(timer)
    clearInterval(tick)
  })
  poll()
</script>

<section class="remote">
  <header class="player-head">
    <button class="link" onclick={() => history.back()}>← {tx.play.back}</button>
    <strong>{tx.cast.control}{#if device} · {device.name}{/if}</strong>
  </header>
  {#if error}<p class="error banner" role="alert">{error}</p>{/if}
  {#if gone}
    <p class="muted">{tx.cast.gone.replace('{name}', device?.name ?? lastName)}</p>
  {:else if device?.item}
    <div class="remote-card">
      {#if device.item.image}<img src="{device.item.image}?width=480" alt="" />{/if}
      <div class="remote-body">
        <h2>{device.item.title}</h2>
        {#if device.profile}<p class="muted small">{device.profile}</p>{/if}
        <input
          type="range"
          min="0"
          max={device.durationMs ?? 0}
          step="1000"
          value={dragging ?? position}
          disabled={!device.durationMs}
          aria-label={tx.cast.seek}
          oninput={(e) => (dragging = Number(e.currentTarget.value))}
          onchange={(e) => {
            dragging = null
            send('seek', Number(e.currentTarget.value))
          }}
        />
        <div class="remote-times muted small"><span>{clock(dragging ?? position)}</span><span>{device.durationMs ? clock(device.durationMs) : ''}</span></div>
        <div class="remote-buttons">
          <button class="glass" onclick={() => seekBy(-15000)} aria-label={tx.cast.back15} title={tx.cast.back15}><Icon name="back-10" size={26} /></button>
          {#if device.paused}
            <button class="primary" onclick={() => send('resume')} aria-label={tx.cast.resume} title={tx.cast.resume}><Icon name="play" size={30} /></button>
          {:else}
            <button class="primary" onclick={() => send('pause')} aria-label={tx.cast.pause} title={tx.cast.pause}><Icon name="pause" size={30} /></button>
          {/if}
          <button class="glass" onclick={() => seekBy(15000)} aria-label={tx.cast.forward15} title={tx.cast.forward15}><Icon name="forward-10" size={26} /></button>
          <button class="glass" onclick={() => send('next')} aria-label={tx.cast.next} title={tx.cast.next}><Icon name="skip-next" size={26} /></button>
          <button class="glass" onclick={() => send('stop')} aria-label={tx.cast.stop} title={tx.cast.stop}><Icon name="stop" size={26} /></button>
        </div>
        <button class="glass" onclick={toBrowser}><Icon name="play" size={16} /> {tx.cast.toBrowser}</button>
      </div>
    </div>
  {:else if starting || device === null}
    <p class="muted">{tx.cast.sent.replace('{name}', device?.name ?? '')}</p>
  {:else}
    <p class="muted">{tx.cast.nothing}</p>
  {/if}
</section>

<style>
  .remote { max-width: 760px; margin: 0 auto; padding: 16px; }
  .remote-card { display: grid; grid-template-columns: minmax(0, 220px) 1fr; gap: 24px; align-items: start; margin-top: 18px; }
  .remote-card img { width: 100%; border-radius: 12px; }
  .remote-body { display: grid; gap: 12px; }
  .remote-body h2 { margin: 0; }
  .remote-body input[type='range'] { width: 100%; }
  .remote-times { display: flex; justify-content: space-between; }
  .remote-buttons { display: flex; gap: 10px; flex-wrap: wrap; }
  .remote-buttons button { min-width: 52px; min-height: 52px; display: grid; place-items: center; border-radius: 50%; padding: 0; }
  @media (max-width: 600px) {
    .remote-card { grid-template-columns: 1fr; }
    .remote-card img { max-width: 260px; }
  }
</style>
