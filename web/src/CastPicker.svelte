<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Play on…: choosing a device of the same account (the Lumaframe app on a TV) to send the title to. -->
<script>
  import Icon from './Icon.svelte'
  import { api, ApiError } from './api.js'

  /** [itemId] a title or episode; [position] () => ms to resume from (null = the profile's stored position on the device). */
  let { tx, itemId, position = () => null, onsent = () => {}, onclose } = $props()
  let targets = $state(null)
  let error = $state('')
  let sending = $state(null)

  async function load() {
    error = ''
    targets = null
    try {
      targets = await api.remoteTargets()
    } catch (e) {
      targets = []
      error = e instanceof ApiError ? e.message : String(e)
    }
  }
  async function pick(target) {
    sending = target.id
    error = ''
    try {
      const at = position()
      await api.remoteCommand(target.id, { type: 'play', itemId, positionMs: at === null ? null : Math.max(0, Math.round(at)) })
      onsent(target)
      location.hash = `#/remote/${target.id}`
    } catch (e) {
      error = e instanceof ApiError ? e.message : String(e)
      sending = null
    }
  }
  if (document.fullscreenElement) document.exitFullscreen().catch(() => {})
  load()
</script>

<!-- Esc closes only the device picker: catch it before the player keys, which would end it -->
<svelte:window onkeydowncapture={(e) => { if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); onclose() } }} />
<div class="drawer-shade" onclick={onclose} role="presentation"></div>
<aside class="drawer cast-picker" aria-label={tx.cast.title}>
  <header>
    <h2>{tx.cast.title}</h2>
    <button class="link" onclick={onclose} aria-label={tx.cast.close}><Icon name="close" /></button>
  </header>
  {#if error}<p class="error banner" role="alert">{error}</p>{/if}
  {#if targets === null}
    <p class="muted">{tx.cast.loading}</p>
  {:else if !targets.length}
    <p>{tx.cast.none}</p>
    <p class="muted">{tx.cast.noneHint}</p>
  {:else}
    <ul class="plain cast-list">
      {#each targets as t (t.id)}
        <li>
          <button class="cast-target" disabled={sending !== null} onclick={() => pick(t)}>
            <Icon name="tv" size={28} />
            <span>
              <strong>{t.name}</strong>
              <span class="muted small">{[t.profile, t.item ? tx.cast.playing.replace('{title}', t.item.title) : tx.cast.idle].filter(Boolean).join(' · ')}</span>
            </span>
            {#if sending === t.id}<span class="muted small">{tx.cast.sent.replace('{name}', t.name)}</span>{/if}
          </button>
        </li>
      {/each}
    </ul>
  {/if}
  <button class="glass" onclick={load} disabled={targets === null}><Icon name="transcoding" size={16} /> {tx.cast.refresh}</button>
</aside>

<style>
  .cast-list { display: grid; gap: 10px; margin: 0 0 18px; }
  .cast-target { display: flex; align-items: center; gap: 14px; width: 100%; padding: 14px 16px; text-align: left; border-radius: 12px; }
  .cast-target > span:first-of-type { display: grid; gap: 2px; flex: 1; }
</style>
