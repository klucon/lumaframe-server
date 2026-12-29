<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Watch together: start a room for the playing title or join one by code; the code and link for others. -->
<script>
  import Icon from './Icon.svelte'
  import { together, startTogether, joinTogether, leaveTogether, inviteLink, normalizeCode } from './together.svelte.js'

  let { tx, itemId, position, onclose } = $props()
  let code = $state('')
  let busy = $state(false)
  let error = $state('')
  let copied = $state(false)

  async function run(action) {
    busy = true
    error = ''
    try {
      await action()
    } catch (e) {
      error = e?.status === 403 ? tx.together.notVisible : e?.status === 404 ? tx.together.noRoom : (e?.message ?? tx.together.failed)
    } finally {
      busy = false
    }
  }
  async function copy() {
    try {
      await navigator.clipboard.writeText(inviteLink(together.code))
      copied = true
    } catch {
      copied = false
    }
  }
</script>

<svelte:window onkeydowncapture={(e) => { if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); onclose() } }} />
<div class="drawer-shade" onclick={onclose} role="presentation"></div>
<aside class="drawer together" aria-label={tx.together.title}>
    <header>
      <h2>{tx.together.title}</h2>
      <button class="link" onclick={onclose} aria-label={tx.cast.close}><Icon name="close" /></button>
    </header>
    {#if together.code}
      <p class="muted">{tx.together.share}</p>
      <p class="together-code">{together.code}</p>
      <p class="row"><code class="small">{inviteLink(together.code)}</code> <button class="small-btn glass" onclick={copy}><Icon name="copy" size={14} /> {copied ? tx.together.copied : tx.together.copy}</button></p>
      <p><strong>{tx.together.members}</strong> {together.room?.members.join(', ')}</p>
      <button class="danger" onclick={() => { leaveTogether(); onclose() }}>{tx.together.leave}</button>
    {:else}
      <p class="muted">{tx.together.hint}</p>
      <button class="primary" disabled={busy} onclick={() => run(() => startTogether(itemId, position()))}>{tx.together.start}</button>
      <form class="row" onsubmit={(e) => { e.preventDefault(); if (code.length === 6) run(() => joinTogether(code)) }}>
        <input aria-label={tx.together.code} placeholder={tx.together.code} value={code} oninput={(e) => (code = normalizeCode(e.currentTarget.value))} maxlength="6" autocomplete="off" />
        <button disabled={busy || code.length !== 6}>{tx.together.join}</button>
      </form>
    {/if}
    {#if error}<p class="error" role="alert">{error}</p>{/if}
</aside>
