<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- "Who is watching?": choosing a profile after sign-in or when switching. The server checks the PIN rules. -->
<script>
  import { pinType } from './pin.js'
  import { api, ApiError } from './api.js'

  let { tx, data, onpicked, oncancel = null } = $props()
  let asking = $state(null)
  let askingIndex = $state(0)
  let pin = $state('')
  let error = $state('')
  let busy = $state(false)

  // The main profile (id null) as the first tile next to the other profiles.
  const entries = $derived([{ id: null, name: data.owner.name, hasPin: data.owner.hasPin, main: true }, ...data.profiles])

  // A PIN is always needed when the target has one – for a profile except the one the session is already in; the main profile always (the server checks).
  const needsPin = (p) => p.hasPin && (p.id !== data.currentProfileId || p.id === null)

  async function pick(p, withPin = null, index = 0) {
    if (withPin === null && needsPin(p)) {
      asking = p
      askingIndex = index
      pin = ''
      error = ''
      return
    }
    busy = true
    try {
      await api.switchProfile(p.id, withPin)
      onpicked()
    } catch (e) {
      error = e instanceof ApiError ? (e.status === 403 ? tx.profiles.wrongPin : e.message) : String(e)
      pin = ''
    } finally {
      busy = false
    }
  }

  const initials = (name) => name.split(/\s+/).map((x) => x[0]).join('').slice(0, 2).toUpperCase()
  const hues = ['#7c5cff', '#2f6fd0', '#c9822b', '#3b9a4f', '#c0397a', '#2b9a8a', '#c94f3b', '#8a4fc7', '#9a6b3b', '#b03fb0', '#5b8a2b']
</script>

<main class="picker">
  <div class="logo">Lumaframe <span>Server</span></div>
  {#if asking}
    <form class="pin-box card narrow" onsubmit={(e) => { e.preventDefault(); pick(asking, pin) }}>
      <span class="profile-avatar big" style="--hue: {hues[askingIndex % hues.length]}">{initials(asking.name)}</span>
      <h2>{tx.profiles.enterPin.replace('{name}', asking.name)}</h2>
      {#if error}<p class="error" role="alert">{error}</p>{/if}
      <!-- svelte-ignore a11y_autofocus -->
      <input class="pin-mask pin-input" type={pinType} data-1p-ignore data-lpignore="true" data-form-type="other" inputmode="numeric" pattern="[0-9]*" maxlength="8" autocomplete="off" autofocus bind:value={pin} aria-label={tx.profiles.pin} />
      <div class="row center">
        <button type="button" onclick={() => (asking = null)}>{tx.profiles.cancel}</button>
        <button class="primary" disabled={busy || pin.length < 4}>{tx.profiles.open}</button>
      </div>
    </form>
  {:else}
    <h1>{tx.profiles.who}</h1>
    {#if error}<p class="error" role="alert">{error}</p>{/if}
    <div class="profile-grid">
      {#each entries as p, i}
        <button class="profile-tile" class:main={p.main} class:current={p.id === data.currentProfileId} disabled={busy} onclick={() => pick(p, null, i)}>
          <span class="profile-avatar" style="--hue: {hues[i % hues.length]}">{initials(p.name)}{#if p.hasPin}<span class="lock" aria-label={tx.profiles.hasPin}>🔒</span>{/if}</span>
          <span class="profile-name">{p.name}</span>
          {#if p.main}<span class="muted small">{tx.profiles.main}</span>{/if}
        </button>
      {/each}
    </div>
    {#if oncancel}<div class="row center"><button onclick={oncancel}>{tx.profiles.cancel}</button></div>{/if}
  {/if}
</main>
